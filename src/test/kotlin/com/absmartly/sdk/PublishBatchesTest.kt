package com.absmartly.sdk

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.annotation.JsonSerialize
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.math.BigDecimal
import java.net.InetSocketAddress
import java.time.Instant
import java.util.Date
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
    @Volatile private var inspect: (JsonNode) -> kotlin.Unit = {}
    @Volatile private var onPublish: (PublishEvent) -> kotlin.Unit = {}
    @Volatile private var respond: (Int) -> Int = { 200 }
    private val sdk = ABsmartly.builder()
        .eventLogger(object : ContextEventLogger {
            override fun handleEvent(context: Context, type: ContextEventLogger.EventType, data: Any?) {
                if (type == ContextEventLogger.EventType.Publish && data is PublishEvent) {
                    onPublish(data)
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
            inspect(json)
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

    private fun clientConfig() = ClientConfig.create().setEndpoint("http://127.0.0.1:${server.address.port}")
        .setAPIKey("test").setApplication("app").setEnvironment("test")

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
    @ResourceLock(Resources.SYSTEM_ERR)
    fun replaysOneShotPropertiesAfterLocalSplit() {
        val values = CopyOnWriteArrayList<String>()
        inspect = { json -> values.add(json.at("/goals/0/properties/items").toString()) }
        val diagnostic = captureErrors { ctx ->
            ctx.track("first", mapOf("items" to listOf(1, 2).iterator()))
            ctx.track("large", mapOf("text" to "z".repeat(9 * 1024 * 1024)))
            ctx.publish().join()
        }
        assertEquals(listOf(listOf("first"), listOf("large")), requests.toList())
        assertEquals("[1,2]", values.first())
        assertEquals("", diagnostic)
    }

    @Test
    fun replaysNestedIteratorsAfterRemoteSplitAndRetry() {
        val values = CopyOnWriteArrayList<String>()
        inspect = { json -> values.add(json.at("/goals/0/properties/nested/items").toString()) }
        respond = { if (it == 1) 413 else if (it == 2) 401 else 200 }
        context.track("first", mapOf("nested" to mapOf("items" to listOf(1, 2).iterator())))
        context.track("next", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(2, context.pendingCount)
        context.publish().join()
        assertEquals(List(3) { "[1,2]" }, values.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun publishLoggerCannotRedactLaterRequestsOrContextAttributes() {
        val identities = CopyOnWriteArrayList<String>()
        val labels = CopyOnWriteArrayList<String>()
        val redactions = AtomicInteger()
        val label = mutableMapOf("name" to "original")
        context.setAttribute("user", mapOf("nested" to label))
        inspect = { json ->
            identities.add(json.at("/units/0/uid").asText())
            labels.add(json.at("/attributes/0/value/nested/name").asText())
        }
        onPublish = { event ->
            event.units!!.first().uid = "redacted"
            val attributes = event.attributes!!.first().value as Map<*, *>
            val nested = attributes["nested"] as MutableMap<*, *>
            nested.clear()
            redactions.incrementAndGet()
        }
        repeat(4501) { context.track("g$it", null) }
        context.publish().join()
        assertEquals(2, redactions.get())
        assertEquals(1, identities.toSet().size)
        assertEquals(listOf("original", "original"), labels.toList())
        assertEquals("original", label["name"])
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    private class Payment(val amount: Int)

    @Test
    fun replayPreservesPolymorphicWireValues() {
        val payment = Payment(5)
        val properties = mapOf("card" to payment)
        val original = PublishEvent(
            attributes = listOf(Attribute("card", payment)),
            goals = listOf(GoalAchievement("purchase", properties = properties))
        )
        val expected = mapper.readTree(DefaultContextEventSerializer().serialize(original))
        val received = CopyOnWriteArrayList<JsonNode>()
        inspect = { received.add(it) }
        context.setAttribute("card", payment)
        context.track("purchase", properties)
        context.publish().join()
        for (path in listOf("/attributes/0/value", "/goals/0/properties/card")) {
            assertEquals(expected.at(path), received.single().at(path))
        }
    }

    @Test
    fun concreteCollectionArraysStayIsolatedFromPublishLogger() {
        val original = java.util.LinkedList(listOf("original"))
        val items = arrayOf(original)
        val seen = CopyOnWriteArrayList<String>()
        val redactions = AtomicInteger()
        inspect = { json -> seen.add(json.at("/goals/0/properties/items").toString()) }
        onPublish = { event ->
            val array = event.goals!!.single().properties!!["items"] as Array<*>
            (array.single() as MutableList<*>).clear()
            redactions.incrementAndGet()
        }
        respond = { if (it == 1) 413 else if (it == 3) 500 else 200 }
        context.track("first", mapOf("items" to items))
        context.track("second", mapOf("items" to items))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.publish().join()
        assertEquals(listOf(listOf("first", "second"), listOf("first"), listOf("second"), listOf("second")), requests.toList())
        assertEquals(2, redactions.get())
        assertEquals(List(4) { """[["original"]]""" }, seen.toList())
        assertEquals(listOf("original"), original.toList())
    }

    @Test
    fun loggerCanRedactNestedArraysOfConcreteMapsWithoutChangingInput() {
        val original = java.util.TreeMap(mapOf("key" to "original"))
        val nested = arrayOf(arrayOf(null, original))
        val redactions = AtomicInteger()
        onPublish = { event ->
            val array = event.goals!!.single().properties!!["items"] as Array<*>
            val row = array.single() as Array<*>
            (row[1] as MutableMap<*, *>).clear()
            redactions.incrementAndGet()
        }
        context.track("first", mapOf("items" to nested))
        context.publish().join()
        assertEquals(1, redactions.get())
        assertEquals("original", original["key"])
    }

    private class ChangingValue(private val reads: AtomicInteger) {
        val next: Int get() = reads.incrementAndGet()
    }

    @Test
    fun firstMeasuredGoalSurvivesLocalSplitAndRetry() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { json -> seen.add(json.at("/goals/0/properties/bean").toString()) }
        respond = { if (it == 1) 500 else 200 }
        context.track("first", mapOf("bean" to ChangingValue(reads)))
        context.track("second", mapOf("large" to "界".repeat(3 * 1024 * 1024)))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(listOf(listOf("first"), listOf("first"), listOf("second")), requests.toList())
        assertEquals(listOf("""{"next":1}""", """{"next":1}""", ""), seen.toList())
        assertEquals(1, reads.get())
    }

    @Test
    fun firstMeasuredGoalSurvivesRemoteSplitAndRetry() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        val details = mutableMapOf<String, Any>("bean" to ChangingValue(reads), "label" to "original")
        val confirmed = CopyOnWriteArrayList<String>()
        onPublish = { event ->
            event.goals!!.filter { it.name == "second" }.forEach {
                confirmed.add(mapper.writeValueAsString(it.properties!!["details"]))
            }
        }
        inspect = { json ->
            json["goals"].filter { it["name"].asText() == "second" }.forEach {
                seen.add(it.at("/properties/details").toString())
            }
        }
        respond = {
            details["label"] = "changed"
            when (it) {
                1 -> 413
                3 -> 500
                else -> 200
            }
        }
        context.track("first", null)
        context.track("second", mapOf("details" to details))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.publish().join()
        assertEquals(listOf(listOf("first", "second"), listOf("first"), listOf("second"), listOf("second")), requests.toList())
        assertEquals(List(3) { """{"bean":{"next":1},"label":"original"}""" }, seen.toList())
        assertEquals(listOf(seen.last()), confirmed.toList())
        assertEquals(1, reads.get())
    }

    @Test
    fun firstMeasuredGoalKeepsGetterWhenLimitInterruptsASiblingField() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<Int>()
        inspect = { json ->
            val field = json.at("/goals/0/properties/data/bean/next")
            if (!field.isMissingNode) seen.add(field.intValue())
        }
        context.track("first", mapOf("text" to "x".repeat(8 * 1024 * 1024)))
        context.track("second", mapOf("data" to linkedMapOf("bean" to ChangingValue(reads), "text" to "z".repeat(2 * 1024 * 1024))))
        context.publish().join()
        assertEquals(listOf(listOf("first"), listOf("second")), requests.toList())
        assertEquals(listOf(1), seen.toList())
        assertEquals(1, reads.get())
    }

    @Test
    fun notificationPreservesValueTypesAndCopiesNestedArrays() {
        val amount = BigDecimal("12345678901234567.89")
        val numbers = longArrayOf(1, 2)
        val observed = CopyOnWriteArrayList<Any?>()
        onPublish = { event ->
            observed.add(event.goals!!.single().properties!!["amount"])
            val attributes = event.attributes!!.single().value as List<*>
            val nested = attributes.single() as Array<*>
            (nested.single() as LongArray)[0] = 3
            observed.add(nested.single())
        }
        context.setAttribute("values", listOf(arrayOf(numbers)))
        context.track("purchase", mapOf("amount" to amount))
        context.publish().join()
        assertEquals(amount, observed.first())
        assertEquals(3L, (observed.last() as LongArray)[0])
        assertEquals(1L, numbers[0])
    }

    @Test
    fun customSerializationAllowsNonJacksonValuesInNotifications() {
        val observed = CopyOnWriteArrayList<Any?>()
        val logger = object : ContextEventLogger {
            override fun handleEvent(context: Context, type: ContextEventLogger.EventType, data: Any?) {
                if (type == ContextEventLogger.EventType.Publish && data is PublishEvent) {
                    observed.add(data.goals!!.single().properties!!["timestamp"])
                }
            }
        }
        val serializer = object : ContextEventSerializer {
            override fun serialize(event: PublishEvent): ByteArray {
                val goal = event.goals!!.single()
                val timestamp = goal.properties!!["timestamp"] as Instant
                return mapper.writeValueAsBytes(mapOf("goals" to listOf(GoalAchievement(goal.name, goal.achievedAt,
                    mapOf("timestamp" to timestamp.toEpochMilli())))))
            }
        }
        val config = clientConfig().setContextEventSerializer(serializer)
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config)).setContextEventLogger(logger)).use { sdk ->
            val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            ctx.track("g", mapOf("timestamp" to Instant.EPOCH))
            ctx.publish().join()
            assertEquals(listOf(listOf("g")), requests.toList())
            assertEquals(Instant.EPOCH, observed.single())
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun impossibleSharedEnvelopeStopsBeforeScanningGoals() {
        val reads = AtomicInteger()
        val oversized = "x".repeat(10 * 1024 * 1024)
        val metadata = object {
            val value: String get() {
                reads.incrementAndGet()
                return oversized
            }
        }
        val goalReads = AtomicInteger()
        val property = object {
            val value: Int get() = goalReads.incrementAndGet()
        }
        val diagnostic = captureErrors { ctx ->
            ctx.setAttribute("huge", metadata)
            repeat(16) { ctx.track("g$it", mapOf("obj" to property)) }
            val error = assertFailsWith<CompletionException> { ctx.publish().join() }
            assertEquals("Publish metadata exceeds the collector body limit", error.cause!!.message)
            assertEquals(16, ctx.pendingCount)
        }
        assertEquals(failureDiagnostic, diagnostic)
        assertTrue(reads.get() in 1..2, "metadata serialized ${reads.get()} times")
        assertEquals(0, goalReads.get())
        assertTrue(requests.isEmpty())
    }

    private val failureDiagnostic = "ABSmartly: Failed to serialize publish event" + System.lineSeparator()

    private fun captureErrors(automatic: Boolean = false, block: (Context) -> kotlin.Unit): String {
        val executor = Executors.newSingleThreadExecutor()
        val previous = System.err
        val output = ByteArrayOutputStream()
        val observed = CountDownLatch(1)
        val timerStopped = CountDownLatch(1)
        try {
            val worker = executor.submit<Thread> { Thread.currentThread() }.get(5, TimeUnit.SECONDS)
            val errors = object : OutputStream() {
                override fun write(b: Int) {
                    if (Thread.currentThread() === worker) {
                        output.write(b)
                        if (automatic && b == '\n'.code) {
                            observed.countDown()
                            check(timerStopped.await(5, TimeUnit.SECONDS))
                        }
                    } else previous.write(b)
                }
            }
            val config = clientConfig().setExecutor(executor)
            ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config))).use { publishing ->
                val delay = if (automatic) 25L else -1L
                val ctx = publishing.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(delay), ContextData())
                System.setErr(PrintStream(errors))
                block(ctx)
                if (automatic) assertTrue(observed.await(5, TimeUnit.SECONDS))
            }
            timerStopped.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
        } finally {
            timerStopped.countDown()
            System.setErr(previous)
            executor.shutdownNow()
        }
        return output.toString("UTF-8")
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun serializationFailureKeepsTheOriginalExceptionAndSafeDiagnostic() {
        val diagnostic = captureErrors { ctx ->
            ctx.track("private-goal", mapOf("private-key" to Any()))
            val error = assertFailsWith<CompletionException> { ctx.publish().join() }
            assertTrue(error.cause is IllegalStateException, error.cause.toString())
            assertEquals("Failed to serialize publish event", error.cause!!.message)
            assertEquals(1, ctx.pendingCount)
        }
        assertEquals(failureDiagnostic, diagnostic)
        assertTrue(requests.isEmpty())
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun diagnosticCaptureExcludesOtherContexts() {
        context.track("other", mapOf("unsupported" to Any()))
        val diagnostic = captureErrors {
            assertFailsWith<CompletionException> { context.publish().join() }
        }
        assertEquals("", diagnostic)
        assertEquals(1, context.pendingCount)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun automaticPublishingReportsSerializationFailureWithoutALogger() {
        val diagnostic = captureErrors(automatic = true) { ctx ->
            ctx.track("private-goal", mapOf("secret" to Any()))
        }
        assertEquals(failureDiagnostic, diagnostic)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun closeOnConfiguredWorkerCompletesAnOutstandingPut() {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "closing-worker").apply { isDaemon = true } }
        val config = clientConfig().setExecutor(executor)
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        respond = {
            received.countDown()
            if (release.await(5, TimeUnit.SECONDS)) 200 else 500
        }
        try {
            ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config))).use { sdk ->
                val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
                ctx.track("g", null)
                val sent = ctx.publish()
                assertTrue(received.await(5, TimeUnit.SECONDS))
                val closing = executor.submit { ctx.close() }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!ctx.isClosing && System.nanoTime() < deadline) Thread.yield()
                assertTrue(ctx.isClosing)
                release.countDown()
                closing.get(5, TimeUnit.SECONDS)
                sent.get(5, TimeUnit.SECONDS)
                assertTrue(ctx.isClosed)
                assertEquals(0, ctx.pendingCount)
                assertEquals(listOf(listOf("g")), requests.toList())
            }
        } finally {
            release.countDown()
            executor.shutdownNow().forEach { it.run() }
        }
    }

    @Test
    fun closeClaimsQueuedSerializationOnlyOnce() {
        val tasks = LinkedBlockingQueue<Runnable>()
        val config = clientConfig().setExecutor(Executor { tasks.add(it) })
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config))).use { sdk ->
            val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            repeat(9001) { ctx.track("g$it", null) }
            val sent = ctx.publish()
            assertEquals(1, tasks.size)
            val closing = CompletableFuture.runAsync { ctx.close() }
            try {
                closing.get(5, TimeUnit.SECONDS)
                sent.get(5, TimeUnit.SECONDS)
            } finally {
                tasks.remove().run()
            }
            assertTrue(ctx.isClosed)
            assertEquals(listOf(9000, 1), requests.map { it.size })
            assertTrue(tasks.isEmpty())
        }
    }

    private class ReusedRows<T>(private val read: (Int) -> T) : Iterator<T> {
        private var index = 0
        override fun hasNext() = index < 2
        override fun next() = read(++index)
    }

    @Test
    fun iteratorRowKeepsFirstReadWithoutLogger() {
        val seen = CopyOnWriteArrayList<List<Int>>()
        inspect = { json -> seen.add(json.at("/attributes/0/value").map { it["id"].intValue() }) }
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(clientConfig()))).use { publishing ->
            val ctx = publishing.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            val row = mutableMapOf<String, Int>()
            ctx.setAttribute("rows", ReusedRows { id -> row.apply { put("id", id) } })
            ctx.track("first", null)
            ctx.publish().join()
            assertEquals(listOf(listOf(1, 2)), seen.toList())
            assertEquals(0, ctx.pendingCount)
        }
    }

    @Test
    fun iteratorRowKeepsNestedValuesAcrossSplitRetryAndLoggerEdits() {
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        val cell = mutableMapOf("id" to 0)
        val numbers = intArrayOf(0)
        val rows = ReusedRows { id ->
            numbers[0] = id
            cell["id"] = id
            mapOf("cells" to listOf(cell, numbers))
        }
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        onPublish = { event ->
            val value = event.attributes!!.single().value as List<*>
            confirmed.add(mapper.writeValueAsString(value))
            val cells = (value.first() as Map<*, *>)["cells"] as List<*>
            (cells.first() as MutableMap<*, *>).clear()
        }
        respond = { if (it == 1) 413 else if (it == 3) 401 else 200 }
        context.setAttribute("rows", rows)
        context.track("first", null)
        context.track("second", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.publish().join()
        context.track("third", null)
        context.publish().join()
        val expected = """[{"cells":[{"id":1},[1]]},{"cells":[{"id":2},[2]]}]"""
        assertEquals(List(5) { expected }, seen.toList())
        assertEquals(List(3) { expected }, confirmed.toList())
        assertEquals(2, cell["id"])
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowRebuildsReferencesAlongsideMutableCells() {
        val shared = Identified("x")
        val row = mutableMapOf<String, Any>("item" to shared)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        respond = { if (it == 1) 413 else 200 }
        context.setAttribute("rows", sequence {
            for (id in 1..2) {
                row["index"] = id
                yield(row)
            }
        })
        context.track("first", mapOf("item" to shared))
        context.track("second", null)
        context.publish().join()
        val reference = """[{"item":1,"index":1},{"item":1,"index":2}]"""
        val definition = """[{"item":{"id":1,"name":"x"},"index":1},{"item":1,"index":2}]"""
        assertEquals(listOf(reference, reference, definition), seen.toList())
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    private class MutablePayment(var amount: Int)
    private class PaymentRows(val items: Iterator<MutablePayment>)

    @Test
    fun iteratorRowReadsEachTypedBeanBeforeAdvancing() {
        val item = MutablePayment(1)
        val data = PaymentRows(ReusedRows { item.apply { amount = it } })
        val expected = mapper.valueToTree<JsonNode>(PaymentRows(listOf(MutablePayment(1), MutablePayment(2)).iterator()))
        val seen = CopyOnWriteArrayList<JsonNode>()
        inspect = { seen.add(it.at("/attributes/0/value")) }
        context.setAttribute("rows", data)
        context.track("first", null)
        context.publish().join()
        assertEquals(expected, seen.single())
    }

    @Test
    fun iteratorRowStopsBeforeAdvancingPastAnOversizedValue() {
        val seen = CopyOnWriteArrayList<String>()
        val row = mutableMapOf<String, Any>()
        val reads = AtomicInteger()
        val rows = object : Iterator<Map<String, Any>> {
            override fun hasNext() = reads.get() < 3
            override fun next(): Map<String, Any> {
                val id = reads.incrementAndGet()
                row["id"] = id
                row["value"] = if (id == 2) "z".repeat(11 * 1024 * 1024) else "ok"
                return row
            }
        }
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("rows", rows)
        context.track("first", null)
        repeat(2) { assertFailsWith<CompletionException> { context.publish().join() } }
        assertEquals(2, reads.get())
        assertTrue(requests.isEmpty())
        assertEquals(1, context.pendingCount)
        row["value"] = "fixed"
        context.publish().join()
        assertEquals("""[{"id":1,"value":"ok"},{"id":2,"value":"fixed"},{"id":3,"value":"ok"}]""", seen.single())
        assertEquals(3, reads.get())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowSharesOneShotGettersWithOtherProperties() {
        val reads = AtomicInteger()
        val bean = MappedItems(reads)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("rows", listOf(listOf(bean).iterator(), bean))
        context.track("first", null)
        context.publish().join()
        assertEquals("""[[{"items":[1,2]}],{"items":[1,2]}]""", seen.single())
        assertEquals(1, reads.get())
    }

    @Test
    fun iteratorRowSharesOneShotGettersWithItsParent() {
        val reads = AtomicInteger()
        val bean = MappedItems(reads)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/rows").toString()) }
        context.track("first", mapOf("rows" to listOf(listOf(listOf(bean).iterator(), bean)).iterator()))
        context.publish().join()
        assertEquals("""[[[{"items":[1,2]}],{"items":[1,2]}]]""", seen.single())
        assertEquals(1, reads.get())
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class RowWithCell(val cell: MutableItems)

    @Test
    fun iteratorRowSeparatesReusedCellsInsideIdentities() {
        val cell = MutableItems(0)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/rows").toString()) }
        val rows = ReusedRows { id -> RowWithCell(cell.apply { index = id }) }
        respond = { if (it == 1) 401 else 200 }
        context.track("first", mapOf("rows" to rows))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        val expected = """[{"id":1,"cell":{"index":1,"items":[1]}},{"id":2,"cell":{"index":2,"items":[2]}}]"""
        assertEquals(List(2) { expected }, seen.toList())
    }

    @Test
    fun iteratorRowIgnoresLazyFieldMeasuredBeforeTheIterator() {
        val bean = MutableItems(0)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("data", listOf(bean, ReusedRows { id -> bean.apply { index = id } }))
        context.track("first", null)
        context.publish().join()
        assertEquals("""[{"index":0,"items":[0]},[{"index":1,"items":[1]},{"index":2,"items":[2]}]]""", seen.single())
    }

    @Test
    fun iteratorRowCanReopenOversizedSequenceAfterCorrection() {
        val seen = CopyOnWriteArrayList<String>()
        var items = List(3) { "x".repeat(4 shl 20) }
        val source = sequence { yieldAll(items) }
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("data", listOf(mapOf("items" to source)).iterator())
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        items = listOf("small")
        context.publish().join()
        assertEquals("""[{"items":["small"]}]""", seen.single())
        assertEquals(0, context.pendingCount)
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class RowWithSequence(val items: Sequence<Any>)

    @Test
    fun iteratorRowReopensFailedIdentitySourceAfterSplit() {
        var down = false
        val shared = RowWithSequence(sequence {
            check(!down)
            yield(1)
        })
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/rows/0/items").toString()) }
        respond = {
            down = true
            if (it == 1) 413 else 200
        }
        context.track("first", mapOf("rows" to shared))
        context.track("second", mapOf("rows" to listOf(shared).iterator()))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.track("new", null)
        down = false
        respond = { 200 }
        context.publish().join()
        assertEquals("[1]", seen.last())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowKeepsOtherDefinitionsWhenSplitReadsFailInTurn() {
        val first = RowFailure().apply { available = true }
        val second = RowFailure().apply { available = true }
        val shared = listOf(RowWithDrain(first), RowWithDrain(second))
        val cell = mutableMapOf<String, Int>()
        val rows = ReusedRows { id ->
            cell["value"] = id
            shared + RowWithDrain(cell)
        }
        val seen = CopyOnWriteArrayList<List<Int>>()
        inspect = { json ->
            val values = json.at("/goals/0/properties/rows")
            if (values.isArray) seen.add(values.map { it.last()["cell"]["value"].intValue() })
        }
        respond = {
            if (it == 2) first.available = false
            if (it == 1) 413 else 200
        }
        context.track("first", mapOf("shared" to shared))
        context.track("second", mapOf("rows" to rows))
        assertFailsWith<CompletionException> { context.publish().join() }
        first.available = true
        second.available = false
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        second.available = true
        context.publish().join()
        assertEquals(listOf(listOf(1, 2)), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowContinuesDrainingSequenceAfterElementFailure() {
        val gate = RowFailure()
        val queue = ArrayDeque(listOf(1, 2, gate, 4))
        val source = sequence { while (queue.isNotEmpty()) yield(queue.removeFirst()) }
        val seen = CopyOnWriteArrayList<List<String>>()
        inspect = { json -> seen.add(json.at("/attributes/0/value/0/items").map { it["data"]?.asText() ?: it.asText() }) }
        context.setAttribute("data", listOf(RowWithSequence(source)).iterator())
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        gate.available = true
        context.publish().join()
        assertEquals(listOf("1", "2", "42", "4"), seen.single())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowSharesTheLatestLazyGetterWithItsParent() {
        val bean = MutableItems(0)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/rows/0/1").toString()) }
        val rows = ReusedRows { id -> bean.apply { index = id } }
        context.track("first", mapOf("rows" to listOf(listOf(rows, bean)).iterator()))
        context.publish().join()
        assertEquals("""{"index":2,"items":[2]}""", seen.single())
    }

    private class SizedRow(var id: Int, var padding: String) {
        val items: Sequence<Int> get() = sequenceOf(id)
    }

    @Test
    fun iteratorRowKeepsItsOwnLazyFieldsAfterCorrection() {
        val seen = CopyOnWriteArrayList<String>()
        val row = SizedRow(0, "")
        val rows = ReusedRows { index ->
            row.id = index
            if (index == 2) row.padding = "z".repeat(11 shl 20)
            row
        }
        inspect = { seen.add(it.at("/goals/0/properties/rows").toString()) }
        context.track("first", mapOf("rows" to rows))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        row.padding = "ok"
        context.publish().join()
        assertEquals("""[{"id":1,"padding":"","items":[1]},{"id":2,"padding":"ok","items":[2]}]""", seen.single())
        assertEquals(0, context.pendingCount)
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class RowWithReferences(val parts: List<Any>)

    @Test
    fun iteratorRowKeepsMutableMapsBesideNestedReferences() {
        val cell = mutableMapOf<String, Int>()
        val shared = Identified("x")
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("data", ReusedRows { index ->
            cell["value"] = index
            RowWithReferences(listOf(shared, cell))
        })
        context.track("first", mapOf("item" to shared))
        context.track("second", null)
        respond = { if (it == 1) 413 else 200 }
        context.publish().join()
        val withGoal = """[{"id":2,"parts":[1,{"value":1}]},{"id":3,"parts":[1,{"value":2}]}]"""
        val alone = """[{"id":1,"parts":[{"id":2,"name":"x"},{"value":1}]},{"id":3,"parts":[2,{"value":2}]}]"""
        assertEquals(listOf(withGoal, withGoal, alone), seen.toList())
    }

    @Test
    fun iteratorRowRetainsNestedReferencesAndTypesInGoalRetries() {
        val shared = Identified("x")
        val row = mutableMapOf<String, Any>()
        val values = CopyOnWriteArrayList<JsonNode>()
        val item = Payment(4)
        val rows = ReusedRows { id ->
            row["id"] = id
            row["nested"] = listOf(shared, item, shared).iterator()
            row
        }
        respond = { if (it == 1) 413 else if (it == 3) 401 else 200 }
        inspect = { json -> json["goals"].last().at("/properties/rows").takeUnless { it.isMissingNode }?.let(values::add) }
        context.track("first", mapOf("other" to Identified("first")))
        context.track("second", mapOf("rows" to rows))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(3, values.size)
        for ((index, actual) in values.withIndex()) {
            val id = if (index == 0) 2 else 1
            assertEquals(listOf(1, 2), actual.map { it["id"].intValue() })
            assertEquals(id, actual.at("/0/nested/0/id").intValue())
            assertEquals(id, actual.at("/0/nested/2").intValue())
            assertEquals(id, actual.at("/1/nested/0").intValue())
            assertEquals(id, actual.at("/1/nested/2").intValue())
            assertEquals(4, actual.at("/1/nested/1/amount").intValue())
        }
        assertEquals(0, context.pendingCount)
    }

    private class SnapshotRow(private val available: Boolean) {
        val value: Int get() {
            check(available)
            return 42
        }
    }

    private class RowSource {
        var available = false
        @get:JsonValue val data: Map<String, Any> get() = mapOf("rows" to listOf(SnapshotRow(available)).iterator())
    }

    @Test
    fun iteratorRowRestoresEnclosingGetterWhenRowFails() {
        val source = RowSource()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data/rows").toString()) }
        context.track("first", mapOf("data" to source))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        source.available = true
        context.track("later", null)
        context.publish().join()
        assertEquals(listOf("""[{"value":42}]"""), seen.toList())
        assertEquals(listOf(listOf("first", "later")), requests.toList())
        assertEquals(0, context.pendingCount)
    }

    private class MutableItems(var index: Int) {
        val items: Sequence<Int> get() = sequenceOf(index)
    }

    @Test
    fun iteratorRowKeepsEachLazyFieldOnAReusedBean() {
        val row = MutableItems(0)
        val seen = CopyOnWriteArrayList<String>()
        inspect = {
            seen.add(it.at("/attributes/0/value").toString())
            seen.add(it.at("/goals/0/properties/data").toString())
        }
        fun rows() = ReusedRows { id -> row.apply { index = id } }
        context.setAttribute("data", rows())
        context.track("first", mapOf("data" to rows()))
        context.publish().join()
        assertEquals(List(2) { """[{"index":1,"items":[1]},{"index":2,"items":[2]}]""" }, seen.toList())
    }

    @Test
    fun iteratorRowReadsReusedGettersAcrossNestedIterators() {
        val row = MutableItems(0)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("data", ReusedRows { id -> listOf(row.apply { index = id }).iterator() })
        context.track("first", null)
        context.publish().join()
        assertEquals("""[[{"index":1,"items":[1]}],[{"index":2,"items":[2]}]]""", seen.single())
    }

    @Test
    fun iteratorRowReopensFailedRepeatableSource() {
        val seen = CopyOnWriteArrayList<String>()
        var available = false
        val numbers = sequence {
            yield(1)
            check(available)
            yield(2)
        }
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("data", listOf(numbers).iterator())
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        available = true
        context.publish().join()
        assertEquals("[[1,2]]", seen.single())
        assertEquals(0, context.pendingCount)
    }

    private class RowItems {
        var index = 0
        @get:JsonValue val items: Iterator<Int> get() = listOf(index).iterator()
    }

    @Test
    fun iteratorRowReopensReusedSequencesAndAnnotatedIterators() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        val value = RowItems()
        val numbers = sequence { yield(value.index) }
        val row = mapOf("items" to numbers, "value" to value)
        val rows = ReusedRows { value.index = it; row }
        val sequences = ReusedRows { value.index = it; numbers }
        context.setAttribute("data", listOf(rows, sequences))
        context.track("first", null)
        context.publish().join()
        assertEquals("""[[{"items":[1],"value":[1]},{"items":[2],"value":[2]}],[[1],[2]]]""", seen.single())
    }

    private class RowDrain {
        private val items = listOf(1, 2).iterator()
        @get:JsonValue val data: List<Int> get() = items.asSequence().toList()
    }

    private class RowFailure {
        var available = false
        val data: Int get() {
            check(available)
            return 42
        }
    }

    private class RowItem(val product: Int, val quantity: Int, val price: Int, val code: Int)

    @Test
    @ResourceLock(Resources.SYSTEM_ERR)
    fun iteratorRowRecoversManySmallFieldsAfterRepeatedFailures() {
        val gate = RowFailure()
        val items = List(120_000) { RowItem(it, 1, 25, 3) }
        val seen = CopyOnWriteArrayList<Int>()
        inspect = { json ->
            val received = json.at("/goals/0/properties/rows/0/items")
            seen.add(received.size())
            seen.add(received.last()["product"].intValue())
        }
        captureErrors { ctx ->
            ctx.track("cart", mapOf("rows" to listOf(mapOf("items" to items, "gate" to gate)).iterator()))
            repeat(3) {
                assertFailsWith<CompletionException> { ctx.publish().join() }
                assertEquals(1, ctx.pendingCount)
                assertTrue(requests.isEmpty())
            }
            gate.available = true
            ctx.publish().join()
            assertEquals(0, ctx.pendingCount)
        }
        assertEquals(listOf(listOf("cart")), requests.toList())
        assertEquals(listOf(items.size, items.lastIndex), seen.toList())
    }

    @Test
    fun iteratorRowRetainsAnInitialGetterAfterAnEarlierInsertion() {
        val later = RowFailure()
        val header = RowFailure()
        val row = mutableListOf<Any>(DrainingGetters(), later)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { json -> seen.add(json.at("/goals/0/properties/rows/0/1/items").toString()) }
        context.track("first", mapOf("rows" to listOf(row).iterator()))
        repeat(2) { assertFailsWith<CompletionException> { context.publish().join() } }
        row.add(0, header)
        later.available = true
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        assertEquals(1, context.pendingCount)
        header.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    private class RowSequences(private val gate: RowFailure) {
        val values: List<Any> get() = listOf(sequenceOf(1).map { it }, sequenceOf(2).map { it }, gate)
    }

    @Test
    fun iteratorRowRetriesMultipleSequencesInsideASplitReference() {
        val gate = RowFailure().apply { available = true }
        val shared = RowWithDrain(RowSequences(gate))
        val seen = CopyOnWriteArrayList<String>()
        inspect = { json ->
            val items = json.at("/goals/0/properties/rows/0/1/cell/values")
            if (items.isArray) seen.add(items.take(2).toString())
        }
        respond = {
            if (it == 2) gate.available = false
            if (it == 1) 413 else 200
        }
        context.track("first", mapOf("shared" to shared))
        context.track("second", mapOf("rows" to listOf(listOf(1, shared, 3)).iterator()))
        repeat(3) {
            assertFailsWith<CompletionException> { context.publish().join() }
            assertEquals(1, context.pendingCount)
        }
        assertEquals(listOf(listOf("first")), delivered.toList())
        gate.available = true
        context.publish().join()
        assertEquals(listOf("[[1], [2]]"), seen.toList())
        assertEquals(listOf(listOf("first"), listOf("second")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowKeepsLaterReadsWhenARebuiltItemFailsEarlier() {
        var earlyFailure = false
        val later = RowFailure()
        val rebuilt = object : AbstractList<RowFailure>() {
            override val size = 1
            override fun get(index: Int) = RowFailure().apply { available = !earlyFailure }
        }
        val seen = CopyOnWriteArrayList<String>()
        inspect = { json -> seen.add(json.at("/goals/0/properties/rows/0/1").toString()) }
        context.track("first", mapOf("rows" to listOf(listOf(rebuilt, RowDrain(), later)).iterator()))
        repeat(2) { assertFailsWith<CompletionException> { context.publish().join() } }
        later.available = true
        earlyFailure = true
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        assertEquals(1, context.pendingCount)
        earlyFailure = false
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowKeepsDrainingSequenceAcrossEarlierSizeRejection() {
        val oversized = "x".repeat(11 shl 20)
        val before = mutableMapOf("pad" to "")
        val after = mutableMapOf("pad" to oversized)
        val queue = ArrayDeque(listOf(1, 2))
        val draining = sequence { while (queue.isNotEmpty()) yield(queue.removeFirst()) }
        val rebuilt = object : AbstractList<Sequence<Int>>() {
            override val size = 1
            override fun get(index: Int) = sequenceOf(1)
        }
        val seen = CopyOnWriteArrayList<String>()
        inspect = { json -> seen.add(json.at("/attributes/0/value/0/2").toString()) }
        context.setAttribute("rows", listOf(listOf(rebuilt, before, draining, after)).iterator())
        context.track("first", null)
        repeat(2) { assertFailsWith<CompletionException> { context.publish().join() } }
        after["pad"] = ""
        before["pad"] = oversized
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        assertEquals(1, context.pendingCount)
        before["pad"] = ""
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun iteratorRowKeepsSuccessfulGetterWhenItsSiblingFails() {
        val seen = CopyOnWriteArrayList<String>()
        val source = RowFailure()
        inspect = { seen.add(it.at("/attributes/0/value/0/0").toString()) }
        context.setAttribute("rows", listOf(listOf(RowDrain(), source)).iterator())
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        source.available = true
        context.publish().join()
        assertEquals("[1,2]", seen.single())
        assertEquals(0, context.pendingCount)
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class RowWithDrain(val cell: Any)

    @Test
    fun iteratorRowKeepsSuccessfulIdentityGettersAcrossInterruption() {
        val seen = CopyOnWriteArrayList<String>()
        val attribute = RowFailure()
        val goal = RowFailure()
        inspect = {
            seen.add(it.at("/attributes/0/value/0/0/cell").toString())
            seen.add(it.at("/goals/0/properties/rows/0/cell/0").toString())
        }
        context.setAttribute("rows", listOf(listOf(RowWithDrain(RowDrain()), attribute)).iterator())
        context.track("first", mapOf("rows" to listOf(RowWithDrain(listOf(RowDrain(), goal))).iterator()))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        attribute.available = true
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        goal.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]", "[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    private class RowUnwrapped(val position: Int, @get:JsonUnwrapped val item: Identified)

    @Test
    fun iteratorRowReplaysUnwrappedIdentities() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("rows", ReusedRows { RowUnwrapped(it, Identified("x")) })
        context.track("first", null)
        context.publish().join()
        assertEquals("""[{"position":1,"id":1,"name":"x"},{"position":2,"id":2,"name":"x"}]""", seen.single())
    }

    private class RowTyped(
        @get:JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
        val item: Any
    )

    @Test
    fun iteratorRowWritesExternalTypesOnRetry() {
        val seen = CopyOnWriteArrayList<JsonNode>()
        inspect = { seen.add(it.at("/goals/0/properties/rows")) }
        respond = { if (it == 1) 401 else 200 }
        fun rows() = ReusedRows { RowTyped(Identified("item-$it")) }
        context.track("first", mapOf("rows" to rows()))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(List(2) { mapper.valueToTree<JsonNode>(rows()) }, seen.toList())
        assertEquals(0, context.pendingCount)
    }

    private class RowCodec : JsonSerializer<String>() {
        override fun serialize(value: String, gen: JsonGenerator, serializers: SerializerProvider) {
            gen.writeObject(mapOf("text" to value))
        }
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class EncodedItem(@get:JsonSerialize(using = RowCodec::class) val data: String)

    @Test
    fun iteratorRowReplaysWithTheOriginalCodec() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("rows", ReusedRows { EncodedItem("x$it") })
        context.track("first", null)
        context.publish().join()
        assertEquals("""[{"id":1,"data":{"text":"x1"}},{"id":2,"data":{"text":"x2"}}]""", seen.single())
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
    private class RowIdentity(var id: Int, val cell: Map<String, Int>)

    @Test
    fun iteratorRowKeepsFirstIdentityAndNestedCell() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        val cell = mutableMapOf<String, Int>()
        val item = RowIdentity(1, cell)
        context.setAttribute("rows", ReusedRows { id ->
            cell["value"] = id
            item.id = id
            listOf(item, RowIdentity(10 + id, cell))
        })
        context.track("first", null)
        context.publish().join()
        assertEquals("""[[{"id":1,"cell":{"value":1}},{"id":11,"cell":{"value":1}}],[1,{"id":12,"cell":{"value":2}}]]""", seen.single())
    }

    private class Cart(@get:JsonInclude(JsonInclude.Include.NON_EMPTY) val items: Iterator<Payment>)

    @Test
    fun iteratorReplayPreservesDeclaredElementTypesAndNonEmptyInclusion() {
        val actual = CopyOnWriteArrayList<JsonNode>()
        inspect = { actual.add(it.at("/goals/0/properties/cart")) }
        val cart = Cart(listOf(Payment(5)).iterator())
        val expected = mapper.valueToTree<JsonNode>(Cart(listOf(Payment(5)).iterator()))
        respond = { if (it == 1) 401 else 200 }
        context.track("purchase", mapOf("cart" to cart))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(listOf(expected, expected), actual.toList())
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS)
    private class Entries : Iterator<Int> by listOf(1, 2).iterator()

    private class Basket(val entries: Entries = Entries())

    @Test
    fun retryPreservesOneShotIterableContentsAndIteratorClassIds() {
        val actual = CopyOnWriteArrayList<JsonNode>()
        inspect = { actual.add(it.at("/goals/0/properties")) }
        val expected = mapper.valueToTree<JsonNode>(mapOf("items" to listOf(1, 2), "basket" to Basket()))
        val items = listOf(1, 2).iterator()
        respond = { if (it == 1) 401 else 200 }
        context.track("purchase", mapOf("items" to Iterable { items }, "basket" to Basket()))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(listOf(expected, expected), actual.toList())
    }

    @Test
    fun replaysOneShotAttributesAndGoalsThroughEnvelopeCheckAndRetry() {
        fun items(): List<Any> {
            val stream = java.util.stream.Stream.of(1, 2)
            return listOf(listOf(1, 2).iterator().asSequence(), Iterable { stream.iterator() })
        }
        val values = CopyOnWriteArrayList<String>()
        inspect = {
            values.add(it.at("/attributes/0/value").toString())
            values.add(it.at("/goals/0/properties/items").toString())
        }
        respond = { if (it == 1) 401 else 200 }
        context.setAttribute("items", items())
        context.track("purchase", mapOf("items" to items()))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(List(4) { "[[1,2],[1,2]]" }, values.toList())
    }

    @Test
    fun lazySourcesOpenOnceAcrossEnvelopeSplitsAndRetries() {
        fun items(): List<Any> {
            val source = listOf(1, 2).iterator()
            val reader = "a\nb".reader().buffered()
            return listOf(
                sequence { yieldAll(source) },
                Iterable { reader.lines().iterator() },
                listOf(1, 2).iterator().asSequence() + 3,
                sequenceOf(listOf(1, 2).iterator().asSequence()).flatten()
            )
        }
        val values = CopyOnWriteArrayList<String>()
        inspect = {
            values.add(it.at("/attributes/0/value").toString())
            if (it.at("/goals/0/name").asText() == "first") values.add(it.at("/goals/0/properties/items").toString())
        }
        respond = { if (it == 1) 401 else 200 }
        context.setAttribute("items", items())
        context.track("first", mapOf("items" to items()))
        context.track("large", mapOf("text" to "z".repeat(9 * 1024 * 1024)))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(2, context.pendingCount)
        context.publish().join()
        assertEquals(listOf(listOf("first"), listOf("first"), listOf("large")), requests.toList())
        assertEquals(List(5) { """[[1,2],["a","b"],[1,2,3],[1,2]]""" }, values.toList())
    }

    @Test
    fun independentFlushesSeeEditsThroughRepeatableSequencesAndIterables() {
        val names = mutableListOf("before")
        context.setAttribute("names", listOf(names.asSequence(), Iterable { names.iterator() }))
        val values = CopyOnWriteArrayList<String>()
        inspect = { values.add(it.at("/attributes/0/value").toString()) }
        context.track("a", null)
        context.publish().join()
        names[0] = "after"
        context.track("b", null)
        context.publish().join()
        assertEquals(listOf("""[["before"],["before"]]""", """[["after"],["after"]]"""), values.toList())
    }

    @Test
    fun closeCanReadOneShotAttributesBeforeQueuedPublish() {
        val tasks = LinkedBlockingQueue<Runnable>()
        val config = clientConfig().setExecutor(Executor { tasks.add(it) })
        val values = CopyOnWriteArrayList<String>()
        inspect = { values.add(it.at("/attributes/0/value").toString()) }
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config))).use { sdk ->
            val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            ctx.setAttribute("ids", listOf(1, 2).iterator().asSequence())
            ctx.track("first", null)
            val queued = ctx.publish()
            assertEquals(1, tasks.size)
            ctx.track("second", null)
            ctx.close()
            queued.get(5, TimeUnit.SECONDS)
            tasks.remove().run()
            assertEquals(0, ctx.pendingCount)
            assertEquals(listOf(listOf("second"), listOf("first")), requests.toList())
            assertEquals(List(2) { "[1,2]" }, values.toList())
        }
    }

    @Test
    fun retainsOneShotAttributesSkippedByAnOversizedEnvelope() {
        val names = mutableListOf("small")
        val ids = java.util.stream.Stream.of(1, 2)
        val values = CopyOnWriteArrayList<String>()
        inspect = { values.add(it.at("/attributes/1/value").toString()) }
        context.setAttribute("names", names)
        context.setAttribute("ids", Iterable { ids.iterator() })
        context.track("first", null)
        context.publish().join()
        names[0] = "z".repeat(11 * 1024 * 1024)
        context.track("second", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        names[0] = "small"
        context.publish().join()
        assertEquals(listOf(listOf("first"), listOf("second")), requests.toList())
        assertEquals(List(2) { "[1,2]" }, values.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun retainsOneShotSourceWhenNestedAttributeIsTemporarilyAbsent() {
        val ids = listOf(1, 2).iterator().asSequence()
        val user = mutableMapOf("ids" to ids)
        val values = CopyOnWriteArrayList<String>()
        inspect = { values.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("user", user)
        for (i in 1..3) {
            if (i == 2) user.clear() else user["ids"] = ids
            context.track("g$i", null)
            context.publish().join()
        }
        assertEquals(listOf("""{"ids":[1,2]}""", "{}", """{"ids":[1,2]}"""), values.toList())
    }

    @Test
    fun overlappingFlushReadsCurrentLazyAttributes() {
        val names = mutableListOf("before")
        val seen = CopyOnWriteArrayList<String>()
        val firstReceived = CountDownLatch(1)
        val secondRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        context.setAttribute("names", Iterable {
            if (names.single() == "after") secondRead.countDown()
            names.iterator()
        })
        inspect = { seen.add(it.at("/attributes/0/value/0").asText()) }
        respond = {
            if (it == 1) {
                firstReceived.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            200
        }
        context.track("first", null)
        val first = context.publish()
        val second = try {
            assertTrue(firstReceived.await(5, TimeUnit.SECONDS))
            names[0] = "after"
            context.track("second", null)
            context.publish().also { assertTrue(secondRead.await(5, TimeUnit.SECONDS)) }
        } finally {
            release.countDown()
        }
        CompletableFuture.allOf(first, second).get(5, TimeUnit.SECONDS)
        assertEquals(listOf("before", "after"), seen.toList())
    }

    @Test
    fun rejectedGoalDoesNotFreezeLazyAttributesForNewGoals() {
        val names = mutableListOf("before")
        val seen = CopyOnWriteArrayList<String>()
        context.setAttribute("names", names.asSequence())
        inspect = { seen.add(it.at("/attributes/0/value/0").asText()) }
        context.track("huge", mapOf("text" to "z".repeat(11 * 1024 * 1024)))
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        names[0] = "after"
        context.track("second", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf("before", "after"), seen.toList())
        assertEquals(1, context.pendingCount)
    }

    @Test
    fun retriesRepeatableSourcesAfterFailedReads() {
        fun transient(): Sequence<String> {
            var fail = true
            return sequence {
                yield("first")
                if (fail) {
                    fail = false
                    throw ConcurrentModificationException()
                }
                yield("second")
            }
        }
        context.setAttribute("names", transient())
        context.track("first", mapOf("names" to transient()))
        val seen = CopyOnWriteArrayList<String>()
        inspect = {
            seen.add(it.at("/attributes/0/value").toString())
            seen.add(it.at("/goals/0/properties/names").toString())
        }
        repeat(2) { assertFailsWith<CompletionException> { context.publish().join() } }
        context.track("later", null)
        context.publish().join()
        assertEquals(listOf(listOf("first", "later")), requests.toList())
        assertEquals(List(2) { """["first","second"]""" }, seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun oversizedLazyAttributeCanBeReducedBeforeRetry() {
        val input = mutableListOf("z".repeat(11 * 1024 * 1024))
        context.setAttribute("names", input.asSequence())
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        input[0] = "small"
        context.publish().join()
        assertEquals(listOf(listOf("first")), requests.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun oversizedLazyGoalCanBeReducedBeforeRetry() {
        val input = mutableListOf("z".repeat(11 * 1024 * 1024))
        val source = listOf(1, 2).iterator()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties").toString()) }
        context.track("first", mapOf("ids" to sequence { yieldAll(source) }, "items" to input.asSequence()))
        assertFailsWith<CompletionException> { context.publish().join() }
        input[0] = "small"
        context.publish().join()
        assertEquals(listOf("""{"ids":[1,2],"items":["small"]}"""), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun failedSplitRetainsPartiallyReadLazyGoal() {
        val sizes = CopyOnWriteArrayList<List<Int>>()
        inspect = { json -> sizes.add(json.at("/goals/0/properties/items").map { it.asText().length }) }
        val megabyte = 1024 * 1024
        val items = listOf("x".repeat(2 * megabyte), "tail").iterator()
        respond = { if (it == 1) 401 else 200 }
        context.track("first", mapOf("text" to "z".repeat(8 * megabyte)))
        context.track("second", mapOf("items" to sequence { yieldAll(items) }))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        assertEquals(listOf(listOf("first"), listOf("first"), listOf("second")), requests.toList())
        assertEquals(listOf(2 * megabyte, 4), sizes.last())
    }

    @Test
    fun restoresBeforeNotifyingEvenIfPublishLoggerThrowsAnError() {
        val observations = CopyOnWriteArrayList<Pair<Int, Int>>()
        onPublish = {
            observations.add(requests.size to context.pendingCount)
            throw AssertionError("logger")
        }
        respond = { if (it == 2) 500 else 200 }
        repeat(4501) { context.track("g$it", null) }
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(listOf(2 to 1), observations.toList())
        assertEquals(1, context.pendingCount)
        onPublish = {}
        context.publish().join()
        assertEquals(listOf("g4500"), requests.last())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun localSplitReplaysTheConsumedPrefixOfAnIterator() {
        val values = CopyOnWriteArrayList<List<Int>>()
        inspect = { json -> values.add(json.at("/goals/0/properties/items").map { it.asText().length }) }
        val megabyte = 1024 * 1024
        context.track("first", mapOf("text" to "z".repeat(8 * megabyte)))
        context.track("second", mapOf("items" to listOf("x".repeat(2 * megabyte), "tail").iterator()))
        context.publish().join()
        assertEquals(listOf(listOf("first"), listOf("second")), requests.toList())
        assertEquals(listOf(2 * megabyte, 4), values.last())
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class Identified(val name: String)

    @Test
    fun jacksonIdentitySpansPropertiesGoalsAndAttributes() {
        val first = Identified("first")
        val second = Identified("second")
        val distinct = mapOf("a" to first, "b" to second)
        val shared = mapOf("a" to first, "b" to first)
        val original = PublishEvent(
            goals = listOf(GoalAchievement("distinct", properties = distinct), GoalAchievement("shared", properties = shared)),
            attributes = listOf(Attribute("second", second))
        )
        val expected = mapper.readTree(DefaultContextEventSerializer().serialize(original))
        val received = CopyOnWriteArrayList<JsonNode>()
        inspect = { received.add(it) }
        context.setAttribute("second", second)
        context.track("distinct", distinct)
        context.track("shared", shared)
        context.publish().join()
        for (path in listOf("/goals/0/properties", "/goals/1/properties", "/attributes/0/value")) {
            assertEquals(expected.at(path), received.single().at(path), path)
        }
    }

    @Test
    fun splitRebuildsObjectIdsAndRetainsOtherMeasuredGoalValues() {
        val first = Identified("first")
        val second = Identified("second")
        val reads = AtomicInteger()
        val properties = mapOf("objects" to listOf(first, second, first), "payment" to Payment(5))
        val seen = CopyOnWriteArrayList<JsonNode>()
        inspect = { seen.add(it) }
        respond = { if (it == 1) 413 else 200 }
        context.track("first", mapOf("shared" to second))
        context.track("second", properties + ("computed" to ChangingValue(reads)))
        context.publish().join()
        val expected = mapper.readTree(DefaultContextEventSerializer().serialize(PublishEvent(
            goals = listOf(GoalAchievement("second", properties = properties))
        )))
        assertEquals(3, seen.size)
        for (name in properties.keys) {
            val path = "/goals/0/properties/$name"
            assertEquals(expected.at(path), seen.last().at(path))
        }
        assertEquals(1, seen.last().at("/goals/0/properties/computed/next").intValue())
        assertEquals(1, reads.get())
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "id")
    private class IdentifiedValue(private val reads: AtomicInteger) {
        val next: Int get() = reads.incrementAndGet()
    }

    @Test
    fun identityFieldsKeepFirstGetterResultWhenIdsChangeAcrossSplit() {
        val reads = AtomicInteger()
        val value = IdentifiedValue(reads)
        val sibling = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { json ->
            json["goals"].filter { it["name"].asText() == "second" }.forEach {
                seen.add(it.at("/properties/data").toString())
            }
        }
        respond = { if (it == 1) 413 else if (it == 3) 500 else 200 }
        context.track("first", mapOf("other" to Identified("first")))
        context.track("second", mapOf("data" to listOf(ChangingValue(sibling), value, value)))
        assertFailsWith<CompletionException> { context.publish().join() }
        context.publish().join()
        val initial = """[{"next":1},{"id":2,"next":1},2]"""
        val split = """[{"next":1},{"id":1,"next":1},1]"""
        assertEquals(listOf(initial, split, split), seen.toList())
        assertEquals(1, sibling.get())
        assertEquals(1, reads.get())
    }

    @Test
    fun locallyImpossibleGoalCanBeReducedBeforeRetry() {
        val payload = mutableListOf("x".repeat(6 * 1024 * 1024))
        context.track("first", mapOf("payload" to payload, "text" to "y".repeat(5 * 1024 * 1024)))
        assertFailsWith<CompletionException> { context.publish().join() }
        payload[0] = "small"
        context.publish().join()
        assertEquals(listOf(listOf("first")), requests.toList())
        assertEquals(0, context.pendingCount)
    }

    @JsonIdentityInfo(generator = ObjectIdGenerators.PropertyGenerator::class, property = "id")
    private class Order(var id: Int?, private val reads: AtomicInteger) {
        val next: Int get() = reads.incrementAndGet()
    }

    @Test
    fun retryKeepsPropertyBasedReferencesConsistentWhenIdsChange() {
        val reads = AtomicInteger()
        val order = Order(1, reads)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/orders").toString()) }
        respond = { if (it == 1) 500 else 200 }
        context.track("first", mapOf("orders" to listOf(order, order)))
        assertFailsWith<CompletionException> { context.publish().join() }
        order.id = 42
        context.publish().join()
        assertEquals(listOf("""[{"id":1,"next":1},1]""", """[{"id":42,"next":1},42]"""), seen.toList())
        assertEquals(1, reads.get())
    }

    @Test
    fun hardRejectionCanRemeasureListBesideConsumedSequenceInSameProperty() {
        val mutable = mutableListOf("x".repeat(6 * 1024 * 1024))
        val iterator = listOf(1, 2).iterator()
        val data = mapOf("items" to sequence { yieldAll(iterator) }, "mutable" to mutable)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data").toString()) }
        context.track("first", mapOf("data" to data, "text" to "z".repeat(5 * 1024 * 1024)))
        assertFailsWith<CompletionException> { context.publish().join() }
        mutable[0] = "small"
        context.publish().join()
        assertEquals(listOf("""{"items":[1,2],"mutable":["small"]}"""), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    private class MappedItems(private val reads: AtomicInteger) {
        private val iterator = listOf(1, 2).iterator()
        val items: Sequence<Int>
            get() {
                reads.incrementAndGet()
                return iterator.asSequence().map { it }
            }
    }

    @Test
    fun firstAttributeMeasurementSurvivesEnvelopeCheck() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/items").toString()) }
        onPublish = { event ->
            val data = event.attributes!!.single().value as Map<*, *>
            confirmed.add(mapper.writeValueAsString(data["items"]))
        }
        context.setAttribute("data", MappedItems(reads))
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(seen.toList(), confirmed.toList())
        assertEquals(1, reads.get())
        assertEquals(requests.toList(), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    private class MappedReferences(item: Identified) {
        private val input = listOf(item, item).iterator()
        val items: Sequence<Identified> get() = input.asSequence().map { it }
    }

    @Test
    fun firstLazyReadPreservesReferencesWithinEachRequest() {
        val item = Identified("x")
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/items").toString()) }
        respond = { if (it == 1) 413 else 200 }
        context.setAttribute("data", MappedReferences(item))
        context.track("first", mapOf("item" to item))
        context.track("second", null)
        context.publish().join()
        assertEquals(listOf("[1,1]", "[1,1]", """[{"id":1,"name":"x"},1]"""), seen.toList())
        assertEquals(listOf(listOf("first"), listOf("second")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun retryAfterPartialAcceptanceKeepsMeasuredAttribute() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/items").toString()) }
        onPublish = { event ->
            val data = event.attributes!!.single().value as Map<*, *>
            confirmed.add(mapper.writeValueAsString(data["items"]))
        }
        respond = {
            when (it) {
                1 -> 413
                3 -> 500
                else -> 200
            }
        }
        context.setAttribute("data", MappedItems(reads))
        context.track("first", null)
        context.track("second", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.publish().join()
        assertEquals(List(4) { "[1,2]" }, seen.toList())
        assertEquals(List(2) { "[1,2]" }, confirmed.toList())
        assertEquals(1, reads.get())
        assertEquals(listOf(listOf("first"), listOf("second")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun wrappedOneShotAttributesSurviveNewTrackingAfterRejection() {
        val once = listOf(1, 2).iterator().asSequence().asIterable()
        val stream = listOf(1, 2).stream()
        val mapped = Sequence { stream.iterator() }.map { it }
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        respond = { if (it == 1) 401 else 200 }
        context.setAttribute("values", listOf(once, mapped))
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        context.track("second", null)
        context.publish().join()
        context.track("third", null)
        context.publish().join()
        assertEquals(List(3) { "[[1,2],[1,2]]" }, seen.toList())
        assertEquals(listOf(listOf("first", "second"), listOf("third")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun notificationPreservesFloatingPointTypesAcrossExponentThresholds() {
        val observed = CopyOnWriteArrayList<Any>()
        onPublish = { event ->
            val values = event.goals!!.single().properties!!
            observed.add(values["amount"] as Double)
            observed.add((values["nested"] as Map<*, *>)["small"] as Double)
            observed.add((values["list"] as List<*>).single() as Float)
            observed.add((values["numbers"] as DoubleArray).toList())
            observed.add((event.attributes!!.single().value as FloatArray).toList())
            observed.add((values["linked"] as java.util.LinkedList<*>).single() as Double)
            observed.add((values["set"] as Set<*>).single() as Float)
        }
        context.setAttribute("data", floatArrayOf(2e7f, 0.0001f))
        context.track("g", mapOf(
            "amount" to 1e7,
            "nested" to mapOf("small" to 0.0005),
            "list" to listOf(2e7f),
            "numbers" to doubleArrayOf(1e7, 1.5),
            "linked" to java.util.LinkedList(listOf(1e7)),
            "set" to linkedSetOf(2e7f)
        ))
        context.publish().join()
        assertEquals(listOf<Any>(1e7, 0.0005, 2e7f, listOf(1e7, 1.5), listOf(2e7f, 0.0001f), 1e7, 2e7f), observed.toList())
        assertEquals(listOf(listOf("g")), delivered.toList())
    }

    private class GeneratedRows(private val reads: AtomicInteger) {
        val rows: List<GeneratedRow> get() = listOf(GeneratedRow(reads.incrementAndGet()))
    }

    private class GeneratedRow(private val id: Int) {
        val tags: Sequence<Int> get() = sequence { yield(id) }
    }

    @Test
    fun failedRetriesReuseOneSetOfGeneratedAttributeRows() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/rows/0/tags").toString()) }
        respond = { if (it <= 4) 401 else 200 }
        context.setAttribute("data", GeneratedRows(reads))
        context.track("first", null)
        repeat(4) { assertFailsWith<CompletionException> { context.publish().join() } }
        context.publish().join()
        context.track("second", null)
        context.publish().join()
        assertEquals(List(5) { "[1]" } + "[2]", seen.toList())
        assertEquals(2, reads.get())
        assertEquals(0, context.pendingCount)
    }

    @com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.ARRAY)
    private class ArrayGetter {
        private val input = listOf(1, 2).iterator()
        val items: Sequence<Int> get() = input.asSequence().map { it }
    }

    private class DrainingGetters {
        private val input = listOf(1, 2).iterator()
        private val other = listOf(3, 4).iterator()
        val items: List<Int> get() = input.asSequence().toList()
        val wrapped: Any get() = other.asSequence().map { it }
    }

    @Test
    fun attributeEnvelopePreservesDrainingBeanFieldsAndElements() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = {
            seen.add(it.at("/attributes/0/value/0/items").toString())
            seen.add(it.at("/attributes/0/value/0/wrapped").toString())
            seen.add(it.at("/attributes/0/value/1/0").toString())
        }
        context.setAttribute("data", listOf(DrainingGetters(), ArrayGetter()))
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf("[1,2]", "[3,4]", "[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    private class JsonValueItems(private val reads: AtomicInteger) {
        private val input = listOf(1, 2).iterator()

        @get:JsonValue
        val items: List<Int> get() {
            reads.incrementAndGet()
            return input.asSequence().toList()
        }
    }

    @Test
    fun jsonValueGetterKeepsFirstReadOnFirstPut() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        onPublish = { confirmed.add(mapper.writeValueAsString(it.attributes!!.single().value)) }
        context.setAttribute("values", JsonValueItems(reads))
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(seen.toList(), confirmed.toList())
        assertEquals(1, reads.get())
        assertEquals(0, context.pendingCount)
    }

    private class JsonValueMap {
        private val input = listOf(1, 2).iterator()

        @get:JsonAnyGetter
        val entries: Map<String, Any> get() = mapOf("items" to input.asSequence().toList())
    }

    @Test
    fun jsonValueKeepsFirstReadFromAnyGetter() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/items").toString()) }
        context.setAttribute("values", JsonValueMap())
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
    }

    private class JsonValueSource {
        var available = false

        @get:JsonValue
        val items: Iterator<Int> get() = object : Iterator<Int> {
            private var index = 0
            override fun hasNext() = index < 2
            override fun next(): Int {
                check(index == 0 || available)
                return ++index
            }
        }
    }

    @Test
    fun jsonValueReopensFailedIteratorWithoutSendingAPrefix() {
        val value = JsonValueSource()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", value)
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        value.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    private class JsonValueRows(private val source: JsonValueSource) {
        @get:JsonValue
        val rows: List<Any> get() = listOf(source.items)
    }

    private class JsonAnyRows(private val source: JsonValueSource) {
        @JsonAnyGetter
        fun rows(): Map<String, Any> = mapOf("rows" to source.items)
    }

    private class JsonValueSnapshot(private val available: Boolean) {
        val items: List<Int> get() {
            check(available)
            return listOf(1, 2)
        }
    }

    private class JsonValueBean(private val source: JsonValueSource) {
        @get:JsonValue
        val row: JsonValueSnapshot get() = JsonValueSnapshot(source.available)
    }

    private class JsonValueUnsupported(private val source: JsonValueSource) {
        @get:JsonValue
        val row: Any get() = if (source.available) listOf(1, 2) else Any()
    }

    @Test
    fun jsonValueFailureRetriesOnlyTheAffectedGetter() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data").toString()) }
        val source = JsonValueSource()
        context.track("first", mapOf("data" to listOf(JsonValueItems(reads), JsonValueRows(source))))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        source.available = true
        context.track("later", null)
        context.publish().join()
        assertEquals(listOf("[[1,2],[[1,2]]]"), seen.toList())
        assertEquals(1, reads.get())
        assertEquals(listOf(listOf("first", "later")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun jsonValueRecoveryAfterAnyGetterIteratorFailure() {
        val source = JsonValueSource()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", listOf(JsonValueMap(), JsonAnyRows(source)))
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        source.available = true
        context.publish().join()
        assertEquals(listOf("""[{"items":[1,2]},{"rows":[1,2]}]"""), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun jsonValueRecoveryAfterWritingReturnedObjectFails() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data").toString()) }
        val source = JsonValueSource()
        for (bean in listOf(JsonValueBean(source), JsonValueUnsupported(source), JsonAnyRows(source))) {
            source.available = false
            context.track("goal", mapOf("data" to bean))
            assertFailsWith<CompletionException> { context.publish().join() }
            assertEquals(1, context.pendingCount)
            source.available = true
            context.publish().join()
            assertEquals(0, context.pendingCount)
        }
        assertEquals(listOf("""{"items":[1,2]}""", "[1,2]", """{"rows":[1,2]}"""), seen.toList())
    }

    private class FlakyRows {
        var available = false

        @get:JsonValue
        val rows: Iterator<Int> get() = object : Iterator<Int> {
            private var index = 0
            override fun hasNext() = index < 2
            override fun next(): Int {
                if (!available) throw java.io.IOException("Source unavailable")
                return ++index
            }
        }
    }

    private class ExtraRows(private val source: FlakyRows) {
        @get:JsonAnyGetter
        val columns: Map<String, Any> get() = mapOf("rows" to source.rows)
    }

    private class NonEmptyRows(@get:JsonInclude(JsonInclude.Include.NON_EMPTY) val rows: FlakyRows)

    @com.fasterxml.jackson.databind.annotation.JsonSerialize(converter = RowsConverter::class)
    private class ConvertedRows(val source: FlakyRows)

    private class RowsConverter : com.fasterxml.jackson.databind.util.StdConverter<ConvertedRows, FlakyRows>() {
        override fun convert(value: ConvertedRows) = value.source
    }

    private fun assertReadRecovery(path: String, data: (FlakyRows) -> Any) {
        val seen = CopyOnWriteArrayList<String>()
        val source = FlakyRows()
        inspect = { seen.add(it.at("/goals/0/properties/data$path").toString()) }
        context.track("first", mapOf("data" to data(source)))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(requests.isEmpty())
        source.available = true
        context.track("later", null)
        context.publish().join()
        assertEquals(listOf(listOf("first", "later")), delivered.toList())
        source.available = false
        inspect = { seen.add(it.at("/attributes/0/value$path").toString()) }
        context.setAttribute("values", data(source))
        context.track("last", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        source.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]", "[1,2]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun jsonValueRetriesAnyGetterOnIoFailure() = assertReadRecovery("/rows", ::ExtraRows)

    @Test
    fun jsonValueRetriesAfterCheckingForEmptyRows() = assertReadRecovery("/rows", ::NonEmptyRows)

    @Test
    fun jsonValueRetriesConvertedRows() = assertReadRecovery("", ::ConvertedRows)

    private enum class Column(@get:JsonValue val wire: String) {
        ROWS("rows")
    }

    private class ExtraColumns(private val source: FlakyRows) {
        @get:JsonAnyGetter
        val columns: Map<Column, Any> get() = mapOf(Column.ROWS to source.rows)
    }

    private class NestedColumns(private val source: FlakyRows) {
        @get:JsonValue
        val items: List<Any> get() = listOf(mapOf(Column.ROWS to 1), source.rows)
    }

    private class TemporaryKey(private val source: FlakyRows) {
        @get:JsonValue
        val name: String? get() = if (source.available) "rows" else null
    }

    @Test
    fun jsonValueRetriesAnyGetterAfterWritingAnEnumKey() = assertReadRecovery("/rows", ::ExtraColumns)

    @Test
    fun jsonValueRetriesOuterReaderWhenANestedKeySucceeds() = assertReadRecovery("/1", ::NestedColumns)

    @Test
    fun jsonValueRetriesKeyAfterNullResult() = assertReadRecovery("/rows") {
        mapOf(TemporaryKey(it) to listOf(1, 2))
    }

    private class OneShotKey {
        private val names = listOf("first", "later").iterator()

        @get:com.fasterxml.jackson.annotation.JsonKey
        val name: String get() = names.next()
    }

    @Test
    fun jsonValueKeepsFirstReadOfExplicitMapKey() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", mapOf(OneShotKey() to 1))
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf("""{"first":1}"""), seen.toList())
    }

    @Test
    fun jsonValueKeepsDrainedSiblingWhenFailuresMoveAcrossThreeReaders() {
        val sources = List(4) { JsonValueSource() }
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data/2").toString()) }
        val values = sources.mapTo(mutableListOf<Any>(), ::LiveRows)
        values.add(2, JsonValueItems(reads))
        context.track("first", mapOf("data" to values))
        for (failing in listOf(3, 0, 1)) {
            sources.forEachIndexed { index, source -> source.available = index != failing }
            assertFailsWith<CompletionException> { context.publish().join() }
        }
        sources.forEach { it.available = true }
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(1, reads.get())
    }

    private class LiveRows(private val source: JsonValueSource) {
        @get:JsonValue
        val row = object {
            val items: List<Int> get() {
                check(source.available)
                return listOf(1, 2)
            }
        }
    }

    @Test
    fun jsonValueKeepsSuccessfulSiblingAcrossDifferentReadFailures() {
        val reads = AtomicInteger()
        val left = JsonValueSource().apply { available = true }
        val right = JsonValueSource()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data/1").toString()) }
        context.track("first", mapOf("data" to listOf(LiveRows(left), JsonValueItems(reads), LiveRows(right))))
        assertFailsWith<CompletionException> { context.publish().join() }
        left.available = false
        right.available = true
        assertFailsWith<CompletionException> { context.publish().join() }
        left.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(1, reads.get())
    }

    private class ExtraItems(private val source: JsonValueSource) {
        private val iterator = listOf(1, 2).iterator()
        val first: Boolean get() {
            check(source.available)
            return true
        }

        @get:JsonAnyGetter
        val entries: Map<String, Any> get() = mapOf("items" to iterator.asSequence().toList())
    }

    @Test
    fun jsonValueKeepsAnyGetterWhenAnEarlierPropertyFailsOnRetry() {
        val left = JsonValueSource().apply { available = true }
        val right = JsonValueSource()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data/0/items").toString()) }
        context.track("first", mapOf("data" to listOf(ExtraItems(left), LiveRows(right))))
        assertFailsWith<CompletionException> { context.publish().join() }
        left.available = false
        right.available = true
        assertFailsWith<CompletionException> { context.publish().join() }
        left.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
    }

    private class FlattenedOrder(@get:JsonUnwrapped(prefix = "order_") val order: Order) {
        val ref = order
    }

    @Test
    fun jsonValueUnwrappedPropertyIdTracksEditedReference() {
        val order = Order(1, AtomicInteger())
        val seen = CopyOnWriteArrayList<Pair<Int, Int>>()
        inspect = {
            val data = it.at("/goals/0/properties/data")
            seen.add(data.path("order_id").asInt() to data.path("ref").asInt())
        }
        respond = { if (it == 1) 401 else 200 }
        context.track("first", mapOf("data" to FlattenedOrder(order)))
        assertFailsWith<CompletionException> { context.publish().join() }
        order.id = 42
        context.publish().join()
        assertEquals(listOf(1 to 1, 42 to 42), seen.toList())
    }

    private open class OpenItems(private val reads: AtomicInteger) {
        val next: Int get() = reads.incrementAndGet()
    }

    private class FlattenedItems(@get:JsonUnwrapped(prefix = "rows_") val items: OpenItems, val order: Order)

    @Test
    fun jsonValueUnwrappedDynamicFieldsReuseRecordingsAcrossRetries() {
        val reads = AtomicInteger()
        val seen = CopyOnWriteArrayList<Int>()
        inspect = { seen.add(it.at("/goals/0/properties/data/rows_next").asInt()) }
        respond = { if (it <= 3) 401 else 200 }
        context.track("first", mapOf("data" to FlattenedItems(OpenItems(reads), Order(1, AtomicInteger()))))
        repeat(3) { assertFailsWith<CompletionException> { context.publish().join() } }
        context.publish().join()
        assertEquals(List(4) { 1 }, seen.toList())
        assertEquals(1, reads.get())
    }

    private class JsonValueFlat(val items: List<Int>)

    private class JsonValueUnwrapped(private val reads: AtomicInteger) {
        private val input = listOf(1, 2).iterator()

        @get:JsonUnwrapped(prefix = "outer_")
        val flat: JsonValueFlat get() {
            reads.incrementAndGet()
            return JsonValueFlat(input.asSequence().toList())
        }

        @get:JsonUnwrapped(prefix = "inner_")
        val more = object {
            private val other = listOf(3, 4).iterator()
            val nested: List<Int> get() = other.asSequence().toList()
        }
    }

    @Test
    fun jsonValuePreservesUnwrappedGetterAndItsRenamedProperties() {
        val seen = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        inspect = {
            seen.add(it.at("/attributes/0/value/outer_items").toString())
            seen.add(it.at("/attributes/0/value/inner_nested").toString())
        }
        context.setAttribute("values", JsonValueUnwrapped(reads))
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf("[1,2]", "[3,4]"), seen.toList())
        assertEquals(1, reads.get())
    }

    private class FailingJsonValue {
        var available = false

        @get:JsonValue
        val items: List<Int> get() {
            check(available)
            return listOf(1, 2)
        }
    }

    @Test
    fun jsonValueReadFailureKeepsTheGoalPendingUntilRecovery() {
        val value = FailingJsonValue()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", value)
        context.track("first", null)
        val error = assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(error.cause is IllegalStateException)
        assertEquals(1, context.pendingCount)
        assertTrue(requests.isEmpty())
        assertTrue(delivered.isEmpty())
        value.available = true
        context.publish().join()
        assertEquals(listOf("[1,2]"), seen.toList())
        assertEquals(listOf(listOf("first")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    private class TypedJsonValue {
        private val input = listOf(1, 2).iterator()

        @get:JsonValue
        @get:com.fasterxml.jackson.databind.annotation.JsonSerialize(using = com.fasterxml.jackson.databind.ser.std.ToStringSerializer::class)
        val items: List<Int> get() = input.asSequence().toList()
    }

    private class TypedHolder(val wrapped: TypedJsonValue)

    @Test
    fun jsonValueKeepsAnnotatedSerializerAndTypeId() {
        val expected = mapper.readTree(mapper.writeValueAsBytes(TypedHolder(TypedJsonValue())))
        val seen = CopyOnWriteArrayList<JsonNode>()
        inspect = { seen.add(it.at("/attributes/0/value")) }
        context.setAttribute("values", TypedHolder(TypedJsonValue()))
        context.track("first", null)
        context.publish().join()
        assertEquals(listOf(expected), seen.toList())
        assertEquals("[1, 2]", seen.single()["wrapped"].elements().next().asText())
    }

    private class JsonValueReferences(item: Identified) {
        private val input = listOf(item, item).iterator()

        @get:JsonValue
        val items: List<Identified> get() = input.asSequence().toList()
    }

    @Test
    fun jsonValueRebuildsNestedIdentityThroughSplitAndRetry() {
        val item = Identified("x")
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/items").toString()) }
        onPublish = {
            val value = it.attributes!!.single().value as Map<*, *>
            confirmed.add(mapper.writeValueAsString(value["items"]))
        }
        respond = { if (it == 1) 413 else if (it == 3) 500 else 200 }
        context.setAttribute("data", mapOf("items" to JsonValueReferences(item)))
        context.track("first", mapOf("item" to item))
        context.track("second", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        context.publish().join()
        val definition = """[{"id":1,"name":"x"},1]"""
        assertEquals(listOf("[1,1]", "[1,1]", definition, definition), seen.toList())
        assertEquals(listOf("[1,1]", definition), confirmed.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun orderedSetNotificationsFollowBothGoalsOfAnAcceptedRetry() {
        val items = linkedSetOf(1, 2)
        val nested = mapOf("list" to listOf(items))
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = { json ->
            json["goals"].forEach {
                seen.add(it.at("/properties/items").toString())
                seen.add(it.at("/properties/nested/list/0").toString())
            }
        }
        onPublish = { event ->
            event.goals!!.forEach {
                val values = it.properties!!
                val direct = values["items"] as MutableSet<*>
                val wrapped = ((values["nested"] as Map<*, *>)["list"] as List<*>).single()
                confirmed.add(mapper.writeValueAsString(direct))
                confirmed.add(mapper.writeValueAsString(wrapped))
            }
            (event.goals!!.first().properties!!["items"] as MutableSet<*>).clear()
        }
        respond = { if (it == 1) 401 else 200 }
        context.track("first", mapOf("items" to items, "nested" to nested))
        assertFailsWith<CompletionException> { context.publish().join() }
        items.remove(1)
        items.add(1)
        context.track("second", mapOf("items" to items, "nested" to nested))
        context.publish().join()
        assertEquals(listOf("[1,2]", "[1,2]", "[2,1]", "[2,1]"), seen.drop(2))
        assertEquals(seen.drop(2), confirmed.toList())
        assertEquals(listOf(2, 1), items.toList())
        assertEquals(listOf(listOf("first", "second")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun orderedSetNotificationsFollowNestedAttributesAcrossBatches() {
        val items = linkedSetOf(1, 2)
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = {
            seen.add(it.at("/attributes/0/value/0/items").toString())
            seen.add(it.at("/attributes/1/value").toString())
        }
        respond = {
            if (it == 2) {
                items.remove(1)
                items.add(1)
            }
            if (it == 1) 413 else 200
        }
        onPublish = {
            val nested = (it.attributes!![0].value as Array<*>).single() as Map<*, *>
            val copy = nested["items"] as MutableSet<*>
            confirmed.add(mapper.writeValueAsString(copy))
            confirmed.add(mapper.writeValueAsString(it.attributes!![1].value))
            copy.clear()
        }
        context.setAttribute("data", arrayOf(mapOf("items" to items)))
        context.setAttribute("direct", items)
        context.track("first", null)
        context.track("second", null)
        context.publish().join()
        assertEquals(listOf("[1,2]", "[1,2]", "[2,1]", "[2,1]"), seen.drop(2))
        assertEquals(seen.drop(2), confirmed.toList())
        assertEquals(listOf(2, 1), items.toList())
        assertEquals(listOf(listOf("first"), listOf("second")), delivered.toList())
    }

    @Test
    fun repeatedNotificationValuesStayIsolatedAndFollowWireEdits() {
        val bytes = byteArrayOf(7)
        val seen = CopyOnWriteArrayList<Byte>()
        val confirmed = CopyOnWriteArrayList<Byte>()
        inspect = { seen.add(it.at("/attributes/0/value").binaryValue().single()) }
        respond = {
            if (it == 3) bytes[0] = 8
            if (it == 1) 413 else 200
        }
        onPublish = { event ->
            val copy = event.attributes!!.single().value as ByteArray
            confirmed.add(copy.single())
            copy[0] = 9
        }
        context.setAttribute("data", bytes)
        repeat(3) { context.track("g$it", null) }
        context.publish().join()
        assertEquals(listOf<Byte>(7, 7, 8), seen.drop(1))
        assertEquals(seen.drop(1), confirmed.toList())
        assertEquals(listOf(listOf("g0"), listOf("g1"), listOf("g2")), delivered.toList())
        assertEquals(8, bytes.single().toInt())
    }

    @Test
    fun notificationPreservesExactNumbersAfterTypeChangingEdits() {
        val decimal = BigDecimal("123456789012345678901234567890.120000")
        val integer = "9".repeat(90).toBigInteger()
        val nested = mutableMapOf<String, Any>("amount" to decimal, "id" to integer)
        val confirmed = CopyOnWriteArrayList<Any?>()
        onPublish = { event ->
            val data = event.goals!!.single().properties!!["nested"] as Map<*, *>
            confirmed.add(data["amount"])
            confirmed.add(data["id"])
        }
        respond = { if (it == 1) 401 else 200 }
        context.track("first", mapOf("nested" to nested))
        assertFailsWith<CompletionException> { context.publish().join() }
        nested["amount"] = 1.0
        nested["id"] = 1L
        context.publish().join()
        assertEquals(listOf<Any?>(decimal, integer), confirmed.toList())
        assertEquals(listOf(listOf("first")), delivered.toList())
    }

    @Test
    fun failedAttributeOpenDoesNotPublishHistoricalData() {
        val seen = CopyOnWriteArrayList<String>()
        var available = true
        var item = 1
        context.setAttribute("data", Iterable {
            check(available) { "source unavailable" }
            listOf(item, 2).iterator()
        })
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.track("first", null)
        context.publish().join()
        available = false
        context.track("second", null)
        val failure = assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(failure.cause is IllegalStateException)
        assertEquals(1, context.pendingCount)
        assertEquals(listOf(listOf("first")), requests.toList())
        assertEquals(requests.toList(), delivered.toList())
        item = 3
        available = true
        context.publish().join()
        assertEquals(listOf("[1,2]", "[3,2]"), seen.toList())
        assertEquals(listOf(listOf("first"), listOf("second")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    private class RecoveringGetter {
        private var attempts = 0

        val items: Sequence<Int>
            get() {
                val attempt = ++attempts
                return Sequence {
                    check(attempt != 2) { "This sequence can be consumed only once." }
                    listOf(attempt).iterator()
                }
            }
    }

    @Test
    fun applicationFailureWithConsumptionMessageRemainsVisible() {
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value/items").toString()) }
        context.setAttribute("values", RecoveringGetter())
        context.track("first", null)
        context.publish().join()
        context.track("second", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        assertEquals(listOf(listOf("first")), delivered.toList())
        context.publish().join()
        assertEquals(listOf("[1]", "[3]"), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun newTrackingRefreshesAttributesAfterCompleteRejection() {
        val names = mutableListOf("old")
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        respond = { if (it == 1) 401 else 200 }
        context.setAttribute("names", names.asSequence())
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        names[0] = "new"
        context.track("second", null)
        context.publish().join()
        assertEquals(listOf("""["old"]""", """["new"]"""), seen.toList())
        assertEquals(listOf(listOf("first", "second")), delivered.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun notificationReportsAcceptedNestedGoalAfterCallerEdit() {
        val nested = mutableMapOf("name" to "before")
        val seen = CopyOnWriteArrayList<String>()
        val confirmed = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/nested/name").asText()) }
        respond = { if (it == 1) 401 else 200 }
        onPublish = { event ->
            val value = event.goals!!.single().properties!!["nested"] as MutableMap<*, *>
            confirmed.add(value["name"] as String)
            value.clear()
        }
        context.track("first", mapOf("nested" to nested))
        assertFailsWith<CompletionException> { context.publish().join() }
        assertTrue(confirmed.isEmpty())
        nested["name"] = "after"
        context.publish().join()
        assertEquals(listOf("before", "before"), seen.toList())
        assertEquals(listOf("before"), confirmed.toList())
        assertEquals("after", nested["name"])
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun hardRejectionsReuseCompletedSequenceGetterWhenSiblingIsCorrected() {
        val reads = AtomicInteger()
        val mutable = mutableListOf("x".repeat(6 * 1024 * 1024))
        val data = mapOf("bean" to MappedItems(reads), "mutable" to mutable)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/goals/0/properties/data").toString()) }
        context.track("first", mapOf("data" to data, "text" to "z".repeat(5 * 1024 * 1024)))
        repeat(3) { assertFailsWith<CompletionException> { context.publish().join() } }
        mutable[0] = "small"
        context.publish().join()
        assertEquals(listOf("""{"bean":{"items":[1,2]},"mutable":["small"]}"""), seen.toList())
        assertEquals(1, reads.get())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun interruptedOneShotSourceResumesAfterRepeatedHardRejections() {
        val item = mutableListOf("x".repeat(11 * 1024 * 1024))
        val source = listOf("before", item, "after").iterator().asSequence()
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", source)
        context.track("first", null)
        repeat(3) { assertFailsWith<CompletionException> { context.publish().join() } }
        item[0] = "small"
        context.publish().join()
        assertEquals(listOf("""["before",["small"],"after"]"""), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun interruptedOneShotSourceSurvivesEarlierRepeatableInterruption() {
        val large = "x".repeat(11 * 1024 * 1024)
        val repeatable = mutableListOf("first")
        val item = mutableListOf(large)
        val reads = mutableListOf<Int>()
        val values = linkedMapOf(
            "c" to Iterable { repeatable.iterator().also { reads.add(repeatable.single().length) } },
            "a" to listOf("before", item, "after").iterator().asSequence()
        )
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        val tasks = mutableListOf<Runnable>()
        val config = clientConfig().setExecutor(Executor { if (tasks.size < 2) tasks.add(it) else it.run() })
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config))).use { sdk ->
            val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            ctx.setAttribute("values", values)
            ctx.track("first", null)
            val first = ctx.publish()
            ctx.track("second", null)
            val second = ctx.publish()
            tasks[0].run()
            val firstFailure = assertFailsWith<CompletionException> { first.join() }
            assertEquals("Publish metadata exceeds the collector body limit", firstFailure.cause?.message)
            repeatable[0] = large
            tasks[1].run()
            val secondFailure = assertFailsWith<CompletionException> { second.join() }
            assertEquals("Publish metadata exceeds the collector body limit", secondFailure.cause?.message)
            assertEquals(listOf("first".length, large.length), reads)
            assertEquals(2, ctx.pendingCount)
            assertTrue(requests.isEmpty())
            repeatable[0] = "changed"
            item[0] = "small"
            ctx.publish().join()
            assertEquals(listOf("""{"c":["changed"],"a":["before",["small"],"after"]}"""), seen.toList())
            assertEquals(listOf(listOf("second", "first")), requests.toList())
            assertEquals(0, ctx.pendingCount)
        }
    }

    @Test
    fun interruptedOneShotSourceSurvivesEarlierInsertionAndSizeFailure() {
        val large = "x".repeat(11 * 1024 * 1024)
        val item = mutableListOf(large)
        val values = mutableListOf<Any>(listOf("before", item, "after").iterator().asSequence())
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", values)
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        item[0] = "small"
        values.add(0, Iterable { listOf("earlier").iterator() })
        values.add(1, large)
        assertFailsWith<CompletionException> { context.publish().join() }
        assertEquals(1, context.pendingCount)
        values[1] = "corrected"
        context.publish().join()
        assertEquals(listOf("""[["earlier"],"corrected",["before",["small"],"after"]]"""), seen.toList())
        assertEquals(listOf(listOf("first")), requests.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun interruptedOneShotSourceSurvivesIntermediateFlushWithoutIt() {
        val item = mutableListOf("x".repeat(11 * 1024 * 1024))
        val source = listOf("before", item, "after").iterator().asSequence()
        val values = mutableMapOf<String, Any>("items" to source)
        val seen = CopyOnWriteArrayList<String>()
        inspect = { seen.add(it.at("/attributes/0/value").toString()) }
        context.setAttribute("values", values)
        context.track("first", null)
        assertFailsWith<CompletionException> { context.publish().join() }
        values.remove("items")
        values["other"] = sequenceOf("ok")
        context.publish().join()
        item[0] = "small"
        values.remove("other")
        values["items"] = source
        context.track("second", null)
        context.publish().join()
        assertEquals(listOf("""{"other":["ok"]}""", """{"items":["before",["small"],"after"]}"""), seen.toList())
        assertEquals(0, context.pendingCount)
    }

    @Test
    fun independentFlushesSeeMutableAttributeEditsAndReplayIterators() {
        val values = CopyOnWriteArrayList<String>()
        val items = CopyOnWriteArrayList<String>()
        val attr = mutableMapOf<String, Any>("name" to "before", "items" to listOf(1, 2).iterator())
        context.setAttribute("user", attr)
        inspect = { json ->
            values.add(json.at("/attributes/0/value/name").asText())
            items.add(json.at("/attributes/0/value/items").toString())
        }
        context.track("a", null)
        context.publish().join()
        attr["name"] = "after"
        context.track("b", null)
        context.publish().join()
        assertEquals("after", (context.getAttribute("user") as Map<*, *>)["name"])
        assertEquals(listOf("before", "after"), values.toList())
        assertEquals(listOf("[1,2]", "[1,2]"), items.toList())
    }

    @Test
    fun customSerializationIsolatesMutableDateFromPublishLogger() {
        val times = CopyOnWriteArrayList<Long>()
        val redactions = AtomicInteger()
        inspect = { json -> times.add(json.at("/attributes/0/value").asLong()) }
        val logger = object : ContextEventLogger {
            override fun handleEvent(context: Context, type: ContextEventLogger.EventType, data: Any?) {
                if (type == ContextEventLogger.EventType.Publish && data is PublishEvent) {
                    (data.attributes!!.single().value as Date).time = 0
                    redactions.incrementAndGet()
                }
            }
        }
        val serializer = object : ContextEventSerializer {
            override fun serialize(event: PublishEvent) = mapper.writeValueAsBytes(event)
        }
        val config = clientConfig().setContextEventSerializer(serializer)
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config)).setContextEventLogger(logger)).use { sdk ->
            val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            val timestamp = Date(456)
            ctx.setAttribute("timestamp", timestamp)
            repeat(9001) { ctx.track("g$it", null) }
            ctx.publish().join()
            assertEquals(listOf(9000, 1), requests.map { it.size })
            assertEquals(2, redactions.get())
            assertEquals(listOf(456L, 456L), times.toList())
            assertEquals(456L, timestamp.time)
        }
    }

    @Test
    fun batchContinuationUsesTheConfiguredExecutor() {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "publish-worker") }
        val config = clientConfig().setExecutor(executor)
        val workers = CopyOnWriteArrayList<String>()
        val logger = object : ContextEventLogger {
            override fun handleEvent(context: Context, type: ContextEventLogger.EventType, data: Any?) {
                if (type == ContextEventLogger.EventType.Publish) workers.add(Thread.currentThread().name)
            }
        }
        try {
            ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config)).setContextEventLogger(logger)).use { sdk ->
                val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
                respond = { if (it == 1) 413 else 200 }
                ctx.track("a", null)
                ctx.track("b", null)
                ctx.publish().get(10, TimeUnit.SECONDS)
                assertEquals(listOf("publish-worker", "publish-worker"), workers.toList())
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun directExecutorDrainsThousandsOfSynchronousCompletionsWithoutRecursion() {
        val sent = AtomicInteger()
        val caller = Thread.currentThread()
        val http = object : HTTPClient {
            override fun get(url: String, query: Map<String, String>?, headers: Map<String, String>?) = error("Unexpected GET")
            override fun post(url: String, query: Map<String, String>?, headers: Map<String, String>?, body: ByteArray) = error("Unexpected POST")
            override fun put(url: String, query: Map<String, String>?, headers: Map<String, String>?, body: ByteArray): CompletableFuture<HTTPClient.Response> {
                check(Thread.currentThread() === caller)
                sent.incrementAndGet()
                return CompletableFuture.completedFuture(HTTPClient.Response(200, "OK", "application/json", ByteArray(0)))
            }
            override fun close() {}
        }
        val oversize = ByteArray(9 * 1024 * 1024 + 1)
        val serializer = object : ContextEventSerializer {
            override fun serialize(event: PublishEvent) = if (event.goals!!.size > 1) oversize else byteArrayOf(1)
        }
        val config = ClientConfig.create().setEndpoint("https://example.test")
            .setAPIKey("test").setApplication("app").setEnvironment("test")
            .setContextEventSerializer(serializer).setExecutor(Executor { it.run() })
        ABsmartly.create(ABSmartlyConfig.create().setClient(Client.create(config, http))).use { sdk ->
            val ctx = sdk.createContextWith(ContextConfig.create().setUnit("user", "1").setPublishDelay(-1), ContextData())
            repeat(4096) { ctx.track("g$it", null) }
            ctx.publish().get(10, TimeUnit.SECONDS)
            assertEquals(4096, sent.get())
            assertEquals(0, ctx.pendingCount)
        }
    }

    @Test
    fun usesActualCustomSerializerBytesForBatching() {
        val serializer = object : ContextEventSerializer {
            override fun serialize(event: PublishEvent): ByteArray {
                val json = mapper.writeValueAsBytes(event)
                return if (event.goals.orEmpty().size == 1) json else json + ByteArray(9 * 1024 * 1024) { 32 }
            }
        }
        val config = clientConfig().setContextEventSerializer(serializer)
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
