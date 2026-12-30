package com.absmartly.sdk

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException

internal class PublishSizeLimit : Exception("Publish request exceeds the collector body limit")
internal class PublishRejected(message: String) : Exception(message)

internal class DeferredEvents(
    val exposures: List<Exposure> = emptyList(),
    val goals: List<GoalAchievement> = emptyList()
) {
    val size = exposures.size + goals.size
}

internal class PublishBatches(
    private val snapshot: PublishEvent,
    private val deferred: DeferredEvents,
    private val publisher: DefaultContextPublisher,
    private val delivered: (PublishEvent) -> kotlin.Unit
) {
    private var exposures = snapshot.exposures.orEmpty()
    private var goals = snapshot.goals.orEmpty()
    private val total get() = exposures.size + goals.size
    private val maxCount = (9000 / snapshot.units.orEmpty().size.coerceAtLeast(1)).coerceAtLeast(1)
    private var remoteLimit = maxCount
    private var offset = 0
    private var retrying = false
    private var consecutiveRejections = 0
    private var firstFailure: Throwable? = null
    private var remoteFailure: Throwable? = null
    private var attemptsLeft = 32
    private val rejectedExposures = mutableListOf<Exposure>()
    private val rejectedGoals = mutableListOf<GoalAchievement>()
    private val result = CompletableFuture<Void>()

    private fun remainingExposures() = exposures.drop(offset)
    private fun remainingGoals() = goals.drop((offset - exposures.size).coerceAtLeast(0))
    fun pendingExposures() = if (retrying) emptyList() else remainingExposures()
    fun pendingGoals() = if (retrying) emptyList() else remainingGoals()

    fun retry(): DeferredEvents {
        val remaining = if (retrying) DeferredEvents(remainingExposures(), remainingGoals()) else deferred
        return DeferredEvents(remaining.exposures + rejectedExposures, remaining.goals + rejectedGoals)
    }

    fun publish(): CompletableFuture<Void> {
        next(maxCount)
        return result
    }

    private fun next(requested: Int) {
        if (offset == total && !retrying && deferred.size != 0) {
            exposures = deferred.exposures
            goals = deferred.goals
            offset = 0
            retrying = true
        }
        if (offset == total) {
            val failure = firstFailure
            if (failure == null) result.complete(null) else result.completeExceptionally(failure)
            return
        }
        remoteFailure?.let {
            if (attemptsLeft-- == 0) {
                result.completeExceptionally(it)
                return
            }
        }
        val width = minOf(requested, remoteLimit, total - offset)
        val end = offset + width
        val batch = PublishEvent(
            hashed = snapshot.hashed,
            publishedAt = snapshot.publishedAt,
            units = snapshot.units,
            attributes = snapshot.attributes,
            exposures = if (offset < exposures.size) exposures.subList(offset, minOf(end, exposures.size)).toList() else null,
            goals = if (end > exposures.size) goals.subList(maxOf(0, offset - exposures.size), end - exposures.size).toList() else null
        )
        try {
            publisher.publishBatch(batch, width == 1).handleAsync { _, error ->
                if (error == null) {
                    offset = end
                    delivered(batch)
                    if (consecutiveRejections > 0) remoteLimit = maxCount
                    consecutiveRejections = 0
                    next(width * 2)
                } else {
                    failed(width, if (error is CompletionException) error.cause ?: error else error)
                }
            }.exceptionally {
                result.completeExceptionally(it)
                kotlin.Unit
            }
        } catch (error: Exception) {
            result.completeExceptionally(error)
        }
    }

    private fun failed(width: Int, error: Throwable) {
        val remote = error is PublishRejected
        if (remote) remoteFailure = error
        if (!remote && error !is PublishSizeLimit) {
            result.completeExceptionally(error)
        } else if (width > 1) {
            if (remote) remoteLimit = width / 2
            next(width / 2)
        } else {
            if (firstFailure == null) firstFailure = error
            if (offset < exposures.size) rejectedExposures.add(exposures[offset])
            else rejectedGoals.add(goals[offset - exposures.size])
            offset++
            if (remote && ++consecutiveRejections >= 2) result.completeExceptionally(firstFailure!!)
            else next(1)
        }
    }
}
