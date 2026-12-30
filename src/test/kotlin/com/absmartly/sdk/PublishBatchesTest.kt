package com.absmartly.sdk

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PublishBatchesTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val mapper = ObjectMapper()
    private val requests = CopyOnWriteArrayList<List<String>>()
    private val delivered = CopyOnWriteArrayList<List<String>>()
    private val fields = CopyOnWriteArrayList<Set<String>>()
    private val sizes = CopyOnWriteArrayList<Int>()
    @Volatile private var respond: (Int) -> Int = { 200 }
    private val sdk = ABsmartly.builder()
        .eventLogger(object : ContextEventLogger {
            override fun handleEvent(context: Context, type: ContextEventLogger.EventType, data: Any?) {
                if (type == ContextEventLogger.EventType.Publish && data is PublishEvent) {
                    delivered.add(data.exposures.orEmpty().map { it.name } + data.goals.orEmpty().map { it.name })
                }
            }
        })
        .endpoint("http://127.0.0.1:${server.address.port}")
        .apiKey("test").application("app").environment("test").build()
    private val context = sdk.createContextWith(
        ContextConfig.create().setPublishDelay(-1).setUnit("user", "1").setUnit("session", "2"),
        ContextData()
    )

    init {
        server.createContext("/context") { exchange ->
            val bytes = exchange.requestBody.readBytes()
            val json = mapper.readTree(bytes)
            sizes.add(bytes.size)
            fields.add(json.fieldNames().asSequence().toSet())
            requests.add(listOf("exposures", "goals").flatMap { key -> json.path(key).map { it["name"].asText() } })
            val status = if (bytes.size > 10 * 1024 * 1024) 413 else respond(requests.size)
            val body = if (status == 413) "<html>too large</html>" else "{}"
            exchange.sendResponseHeaders(status, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.stop(0)
        sdk.close()
    }

    @Test
    fun drainsRetainedUtf8GoalsAfterOutage() {
        respond = { if (it <= 2) 401 else 200 }
        val payload = mapOf("text" to "界".repeat(1_200_000))
        for (i in 1..2) {
            context.track("g$i", payload)
            assertFailsWith<CompletionException> { context.publish().join() }
            assertEquals(i, context.pendingCount)
        }
        context.track("g3", payload)
        context.track("g4", payload)
        context.publish().join()
        assertEquals(listOf(listOf("g1", "g2"), listOf("g3", "g4")), requests.drop(2))
        assertEquals(requests.drop(2), delivered.toList())
        assertTrue(fields.all { it == setOf("hashed", "publishedAt", "units", "goals") })
        assertTrue(sizes.all { it <= 9 * 1024 * 1024 })
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun usesActualCustomSerializerBytesForBatching() {
        val serializer = object : ContextEventSerializer {
            override fun serialize(event: PublishEvent): ByteArray {
                val json = mapper.writeValueAsBytes(event)
                return if (event.goals.orEmpty().size == 1) json else json + ByteArray(9 * 1024 * 1024) { 32 }
            }
        }
        val config = ClientConfig.create().setEndpoint("http://127.0.0.1:${server.address.port}")
            .setAPIKey("test").setApplication("app").setEnvironment("test").setContextEventSerializer(serializer)
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config))).use { custom ->
            val ctx = custom.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            ctx.track("a", null)
            ctx.track("b", null)
            ctx.publish().join()
            assertEquals(listOf(listOf("a"), listOf("b")), requests.toList())
        }
    }

    private fun withPublisher(send: (PublishEvent) -> CompletableFuture<Void>): Context {
        val publisher = object : ContextPublisher {
            override fun publish(context: Context, event: PublishEvent) = send(event)
        }
        return Context.create(
            config = ContextConfig.create().setUnit("user", "1").setPublishDelay(-1),
            dataFuture = CompletableFuture.completedFuture(ContextData()),
            dataProvider = null,
            eventHandler = publisher,
            eventLogger = null,
            scheduler = null
        )
    }

    @Test
    fun synchronousPublisherFailureRestoresTheSnapshot() {
        var calls = 0
        val ctx = withPublisher {
            if (++calls == 1) throw IllegalStateException("offline")
            CompletableFuture.completedFuture(null)
        }
        ctx.track("goal", null)
        val error = assertFailsWith<CompletionException> { ctx.publish().join() }
        assertEquals("offline", error.cause?.message)
        assertEquals(1, ctx.pendingCount)
        ctx.close()
        assertEquals(2, calls)
    }

    @Test
    fun closeCanRetryFromFailedPublishContinuation() {
        val sent = CompletableFuture<Void>()
        var calls = 0
        val ctx = withPublisher { if (++calls == 1) sent else CompletableFuture.completedFuture(null) }
        ctx.track("goal", null)
        val closed = ctx.publish().handle { _, _ -> ctx.close() }
        sent.completeExceptionally(IllegalStateException("offline"))
        closed.join()
        assertTrue(ctx.isClosed)
        assertEquals(2, calls)
        assertEquals(0, ctx.pendingCount)
    }

    @Test
    fun closeReportsEarlierFailureWhenEventsRemainPending() {
        val sent = CompletableFuture<Void>()
        var calls = 0
        val ctx = withPublisher {
            if (++calls == 1) sent else {
                sent.completeExceptionally(IllegalStateException("offline"))
                CompletableFuture.completedFuture(null)
            }
        }
        ctx.track("first", null)
        ctx.publish()
        ctx.track("new", null)
        assertFailsWith<IllegalStateException> { ctx.close() }
        assertEquals(1, ctx.pendingCount)
        ctx.close()
        assertTrue(ctx.isClosed)
    }

    @Test
    fun cancellationPreservesFailedCustomPublisherSnapshot() {
        val sent = CompletableFuture<Void>()
        val counts = mutableListOf<Int>()
        val ctx = withPublisher {
            counts.add(it.goals.orEmpty().size)
            if (counts.size == 1) sent else CompletableFuture.completedFuture(null)
        }
        repeat(9001) { ctx.track("goal", null) }
        assertTrue(ctx.publish().cancel(false))
        ctx.track("fresh", null)
        sent.completeExceptionally(IllegalStateException("offline"))
        assertEquals(9002, ctx.pendingCount)
        ctx.close()
        assertEquals(listOf(9001, 9002), counts)
    }

    @Test
    fun countsUnitFanoutAndExposures() {
        context.getTreatment("exposure")
        repeat(4500) { context.track("g$it", null) }
        context.publish().join()
        assertEquals(listOf(4500, 1), requests.map { it.size })
        assertEquals("exposure", requests.first().first())
        assertEquals(listOf("g4499"), requests.last())
        assertEquals(setOf("hashed", "publishedAt", "units", "goals"), fields.last())
    }

    @Test
    fun splitsOn413AndRestoresOnlyUnconfirmedBeforeConcurrentTracking() {
        respond = {
            when (it) {
                1 -> 413
                3 -> {
                    context.track("new", null)
                    401
                }
                else -> 200
            }
        }
        context.getTreatment("exposure")
        listOf("a", "b", "c").forEach { context.track(it, null) }
        val failure = assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(failure.cause!!.message!!.contains("401"))
        assertEquals(listOf(listOf("exposure", "a")), delivered.toList())
        assertEquals(3, context.pendingCount)
        context.publish().join()
        assertEquals(listOf(listOf("exposure", "a", "b", "c"), listOf("exposure", "a"), listOf("b", "c"), listOf("b", "c", "new")), requests.toList())
        assertEquals(listOf(requests[1], requests[3]), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun retainsRejectedSingletonAndStillDeliversValidEvents() {
        respond = { if (it <= 2) 413 else 200 }
        context.track("bad", null)
        context.track("ok", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.publish().join()
        assertEquals(listOf(listOf("bad", "ok"), listOf("bad"), listOf("ok"), listOf("bad")), requests.toList())
    }

    @Test
    fun stopsAfterTwoConsecutiveRemoteSingletonRejections() {
        respond = { 413 }
        repeat(8) { context.track("g$it", null) }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf(8, 4, 2, 1, 1), requests.map { it.size })
        assertEquals(8, context.pendingCount)
    }

    @Test
    fun skipsLocalOversizeAndAllowsSingleEventBetweenNineAndTenMiB() {
        context.track("bad", mapOf("text" to "x".repeat(10 * 1024 * 1024)))
        context.track("large", mapOf("text" to "x".repeat(9 * 1024 * 1024)))
        context.track("ok", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf(listOf("large"), listOf("ok")), requests.toList())
        assertTrue(sizes.first() in 9 * 1024 * 1024 + 1..10 * 1024 * 1024)
        assertEquals(1, context.pendingCount)
    }

    @Test
    fun conservesEventsAcrossSeededFailures() {
        val random = java.util.Random(20261230)
        val accepted = CopyOnWriteArrayList<String>()
        respond = {
            val status = listOf(413, 401, 200)[random.nextInt(3)]
            if (status == 200) accepted.addAll(requests.last())
            status
        }
        for (i in 1..12) {
            context.track("event-$i", null)
            try {
                context.publish().join()
            } catch (error: CompletionException) {
                assertTrue(error.cause!!.message!!.startsWith("HTTP 401") || error.cause!!.message!!.startsWith("HTTP 413"))
            }
            assertEquals(i, accepted.size + context.pendingCount)
        }
        respond = {
            accepted.addAll(requests.last())
            200
        }
        context.publish().join()
        assertEquals((1..12).map { "event-$it" }.sorted(), accepted.sorted())
    }

    @Test
    fun acceptsExactWireLimitsIncludingEscapedAttributes() {
        context.setAttribute("quote", "界\"")
        fun send(padding: Int, pair: Boolean) {
            context.track("x", mapOf("text" to "z".repeat(padding)))
            if (pair) context.track("y", null)
            context.publish().join()
        }
        for (pair in listOf(true, false)) {
            val limit = (if (pair) 9 else 10) * 1024 * 1024
            send(0, pair)
            val padding = limit - sizes.last()
            send(padding, pair)
            assertEquals(limit, sizes.last())
            if (pair) {
                send(padding + 1, pair)
                assertEquals(listOf(listOf("x"), listOf("y")), requests.takeLast(2))
            }
        }
    }

    @Test
    fun retriesRejectedEventsAfterUnsentAndNewEvents() {
        respond = { if (requests.last().any { it.startsWith("bad") }) 413 else 200 }
        context.getTreatment("bad exposure")
        context.track("bad goal", null)
        context.track("good", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        val attempts = requests.size
        context.track("new", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf("good", "new"), requests[attempts])
        assertEquals(2, context.pendingCount)
        respond = { 200 }
        context.close()
        assertEquals(listOf("bad exposure", "bad goal"), requests.last())
    }

    @Test
    fun retriesRecoveredGoalsUnderContinuousRejection() {
        respond = { 413 }
        context.track("recovering", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        respond = { if (requests.last().any { it.startsWith("bad") }) 413 else 200 }
        repeat(4) {
            context.track("valid$it", null)
            context.track("bad-a$it", null)
            context.track("bad-b$it", null)
            val attempts = requests.size
            assertFailsWith<CompletionException> { context.publish().join() }
            assertTrue(requests.size - attempts <= 33)
        }
        assertEquals(listOf("recovering", "valid0", "valid1", "valid2", "valid3"), delivered.flatten().sorted())
        assertEquals(8, context.pendingCount)
        respond = { 200 }
        context.publish().join()
        assertEquals(13, delivered.flatten().toSet().size)
        assertEquals(13, delivered.flatten().size)
    }

    @Test
    fun retriesOlderGoalsEvenWhenNewRejectionsLeaveAnUnsentTail() {
        respond = { 413 }
        context.track("recovering", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        respond = { if (requests.last().any { it.startsWith("bad") }) 413 else 200 }
        listOf("bad1", "bad2", "tail").forEach { context.track(it, null) }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf("recovering"), delivered.flatten())
        assertEquals(3, context.pendingCount)
        respond = { 200 }
        context.publish().join()
        assertEquals(listOf("recovering", "tail", "bad1", "bad2"), delivered.flatten())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun retriesRecoveredGoalsBehindRejectedExposures() {
        respond = { 413 }
        context.track("recovering", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        context.getTreatment("blocked1")
        context.getTreatment("blocked2")
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(3, context.pendingCount)
        respond = { if (requests.last() == listOf("recovering")) 200 else 413 }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(2, context.pendingCount)
        assertEquals(listOf(listOf("recovering")), delivered.toList())
    }

    @Test
    fun keepsUnattemptedRetriesBehindFreshEvents() {
        respond = { if (requests.last().any { it.startsWith("bad") }) 413 else 200 }
        repeat(4) {
            context.track("bad$it", null)
            context.track("ok$it", null)
        }
        repeat(2) {
            assertFailsWith<CompletionException> { context.publish().join() }
            assertEquals(4, context.pendingCount)
        }
        val attempts = requests.size
        context.track("fresh", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf("fresh"), requests[attempts])
        assertEquals(4, context.pendingCount)
        respond = { 200 }
        context.publish().join()
        assertEquals((0..3).map { "bad$it" }, requests.last().sorted())
    }

    @Test
    fun deliversNewGoalsBetweenRejectedExposures() {
        respond = { if (requests.last().any { it.startsWith("bad") }) 413 else 200 }
        context.getTreatment("bad1")
        context.getTreatment("bad2")
        context.track("valid", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf("valid"), delivered.flatten())
        assertEquals(2, context.pendingCount)
    }

    @Test
    fun reachesIndividualRetriesWhenSplittingNearlyExhaustsTheBudget() {
        respond = { 413 }
        repeat(4) {
            context.track("old-a$it", null)
            context.track("old-b$it", null)
            assertFailsWith<CompletionException> { context.publish().join() }
        }
        val start = requests.size
        respond = {
            val batch = requests.last()
            if (batch.any { it.startsWith("bad") } || (batch.size > 1 && batch.first().startsWith("old"))) 413 else 200
        }
        repeat(32) {
            val name = if (it in setOf(3, 7, 12, 24)) "bad$it" else "valid$it"
            context.track(name, null)
        }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.size - start <= 33)
        assertTrue(delivered.flatten().any { it.startsWith("old") })
        assertEquals(40, delivered.flatten().size + context.pendingCount)
    }

    @Test
    fun reservesRecoveryAttemptsBeforeTheBudgetRunsOut() {
        respond = { 413 }
        context.track("recovering", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        val start = requests.size
        respond = { if (requests.last().size > 1) 413 else 200 }
        repeat(64) { context.track("g$it", null) }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.size - start <= 33)
        assertEquals(listOf("recovering"), delivered.last())
        assertEquals(65, delivered.flatten().size + context.pendingCount)
        respond = { 200 }
        context.publish().join()
        assertEquals(65, delivered.flatten().toSet().size)
        assertEquals(65, delivered.flatten().size)
    }

    @Test
    fun boundsRequestsWhenOnlySingletonsSucceed() {
        respond = { if (requests.last().size > 1) 413 else 200 }
        val names = (1..64).map { "g$it" }
        names.forEach { context.track(it, null) }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(33, requests.size)
        val accepted = requests.filter { it.size == 1 }.flatten()
        assertEquals(names.size - accepted.size, context.pendingCount)
        respond = { 200 }
        context.publish().join()
        assertEquals(names, accepted + requests.last())
    }
}
