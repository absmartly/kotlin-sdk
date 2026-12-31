package com.absmartly.sdk

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal const val MAX_PUBLISH_BYTES = 10 * 1024 * 1024

internal class PublishSizeLimit : Exception("Publish request exceeds the collector body limit")
internal class PublishRejected(message: String) : Exception(message)

internal class DeferredEvents(
    val exposures: List<Exposure> = emptyList(),
    val goals: List<GoalAchievement> = emptyList()
) {
    val size = exposures.size + goals.size
}

internal class PublishExecutor(private val executor: Executor, private val closing: AtomicBoolean) : Executor {
    private val waiting = ConcurrentHashMap.newKeySet<Runnable>()

    override fun execute(command: Runnable) {
        waiting.add(command)
        if (closing.get()) {
            runPending(command)
            return
        }
        try {
            executor.execute { runPending(command) }
        } catch (error: Exception) {
            if (waiting.remove(command)) throw error
        }
    }

    private fun runPending(command: Runnable) {
        if (waiting.remove(command)) command.run()
    }

    fun drain() = waiting.forEach { runPending(it) }
}

internal class PublishBatches(
    private val snapshot: PublishEvent,
    private val deferred: DeferredEvents,
    private val publisher: DefaultContextPublisher,
    private val executor: Executor,
    private val notify: Boolean,
    private val delivered: (PublishEvent, PublishEvent) -> kotlin.Unit
) {
    private var exposures = snapshot.exposures.orEmpty()
    private var goals = snapshot.goals.orEmpty()
    private val remaining get() = exposures.size - exposureOffset + goals.size - goalOffset
    private val maxCount = (9000 / snapshot.units.orEmpty().size.coerceAtLeast(1)).coerceAtLeast(1)
    private var remoteLimit = maxCount
    private var exposureOffset = 0
    private var goalOffset = 0
    private var postponed: DeferredEvents? = null
    private var consecutiveRejections = 0
    private var firstFailure: Throwable? = null
    private var remoteFailure: Throwable? = null
    private var attemptsLeft = 32
    private val rejectedExposures = mutableListOf<Exposure>()
    private val rejectedGoals = mutableListOf<GoalAchievement>()
    private val result = CompletableFuture<Void>()

    private val callbacks = ConcurrentLinkedQueue<Runnable>()
    private val scheduled = AtomicInteger()
    private val continuation = Executor { command ->
        callbacks.add(command)
        if (scheduled.getAndIncrement() == 0) {
            val drain = Runnable {
                do {
                    callbacks.remove().run()
                } while (scheduled.decrementAndGet() != 0)
            }
            try {
                executor.execute(drain)
            } catch (_: RejectedExecutionException) {
                drain.run()
            }
        }
    }

    private fun remainingEvents() = DeferredEvents(exposures.drop(exposureOffset), goals.drop(goalOffset))
    fun pending() = postponed ?: remainingEvents()

    fun retry(): DeferredEvents {
        val remaining = if (postponed == null) deferred else remainingEvents()
        return DeferredEvents(remaining.exposures + rejectedExposures, remaining.goals + rejectedGoals)
    }

    fun publish(): CompletableFuture<Void> {
        next(maxCount, checkEnvelope = true)
        return result
    }

    private fun next(requested: Int, checkEnvelope: Boolean = false) {
        val switch = remaining == 0 || consecutiveRejections >= 2 || attemptsLeft == 2
        if (postponed == null && deferred.size != 0 && switch) {
            postponed = remainingEvents()
            if (remaining != 0 && firstFailure == null) firstFailure = remoteFailure
            consecutiveRejections = 0
            exposures = deferred.exposures
            goals = deferred.goals
            exposureOffset = 0
            goalOffset = 0
        }
        if (remaining == 0 || consecutiveRejections >= 2) {
            val failure = firstFailure
            if (failure == null) result.complete(null) else result.completeExceptionally(failure)
            return
        }
        if (postponed != null && attemptsLeft <= 2) remoteLimit = 1
        remoteFailure?.let {
            if (attemptsLeft-- == 0) {
                result.completeExceptionally(it)
                return
            }
        }
        val width = minOf(requested, remoteLimit, remaining)
        val tryGoal = consecutiveRejections != 0 && goalOffset != goals.size
        val exposureCount = if (tryGoal) 0 else minOf(width, exposures.size - exposureOffset)
        val goalCount = width - exposureCount
        val batch = PublishEvent(
            hashed = snapshot.hashed,
            publishedAt = snapshot.publishedAt,
            units = snapshot.units,
            attributes = snapshot.attributes,
            exposures = if (exposureCount > 0) exposures.subList(exposureOffset, exposureOffset + exposureCount).toList() else null,
            goals = if (goalCount > 0) goals.subList(goalOffset, goalOffset + goalCount).toList() else null
        )
        try {
            val request = publisher.publishBatch(batch, width == 1, checkEnvelope, executor, notify)
            request.handleAsync({ notification, error ->
                if (error == null) {
                    exposureOffset += exposureCount
                    goalOffset += goalCount
                    delivered(batch, notification)
                    if (consecutiveRejections > 0) remoteLimit = maxCount
                    consecutiveRejections = 0
                    next(width * 2)
                } else {
                    failed(width, exposureCount, if (error is CompletionException) error.cause ?: error else error)
                }
            }, continuation).exceptionally {
                result.completeExceptionally(it)
                kotlin.Unit
            }
        } catch (error: Exception) {
            result.completeExceptionally(error)
        }
    }

    private fun failed(width: Int, exposureCount: Int, error: Throwable) {
        val remote = error is PublishRejected
        if (remote) remoteFailure = error
        if (!remote && error !is PublishSizeLimit) {
            result.completeExceptionally(error)
        } else if (width > 1) {
            if (remote) remoteLimit = width / 2
            next(width / 2)
        } else {
            if (firstFailure == null) firstFailure = error
            if (exposureCount == 1) rejectedExposures.add(exposures[exposureOffset++])
            else rejectedGoals.add(goals[goalOffset++])
            if (remote) consecutiveRejections++
            next(1)
        }
    }
}
