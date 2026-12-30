package com.absmartly.sdk

import com.fasterxml.jackson.annotation.JsonValue
import com.fasterxml.jackson.databind.util.RawValue
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream

class DefaultContextEventSerializer : ContextEventSerializer {
    private val mapper = jacksonObjectMapper()
    private val writer = mapper.writerFor(PublishEvent::class.java)

    private class LimitedOutput(private val limit: Int) : ByteArrayOutputStream() {
        fun arrayContents() = String(buf, 1, count - 2, Charsets.UTF_8)

        override fun write(bytes: ByteArray, off: Int, len: Int) {
            if (len > limit - count) throw PublishSizeLimit()
            super.write(bytes, off, len)
        }

        override fun write(value: Int) {
            if (count >= limit) throw PublishSizeLimit()
            super.write(value)
        }
    }

    private inner class ReplayValue(val value: Any) {
        private val encoded by lazy {
            runCatching {
                val output = LimitedOutput(MAX_PUBLISH_BYTES + 2)
                mapper.writeValue(output, arrayOf<Any?>(value))
                output.arrayContents()
            }
        }

        @JsonValue
        fun json() = RawValue(encoded.getOrThrow())
    }

    internal fun replayable(value: Any?): Any? = when (value) {
        null, is String, is Boolean, is Int, is Long, is Double, is Float, is Byte, is Short -> value
        else -> ReplayValue(value)
    }

    internal fun notificationValue(value: Any?): Any? = if (value is ReplayValue) value.value else value

    internal fun checkEnvelope(event: PublishEvent) {
        val minimum = PublishEvent(event.hashed, event.units, event.publishedAt, goals = listOf(GoalAchievement()), attributes = event.attributes)
        try {
            serializeBatch(minimum, MAX_PUBLISH_BYTES)
        } catch (_: PublishSizeLimit) {
            diagnostic()
            throw IllegalStateException("Publish metadata exceeds the collector body limit")
        }
    }

    internal fun serializeBatch(event: PublishEvent, limit: Int): ByteArray {
        val output = LimitedOutput(limit)
        try {
            writer.writeValue(output, event)
        } catch (error: Exception) {
            generateSequence<Throwable>(error) { it.cause }.filterIsInstance<PublishSizeLimit>().firstOrNull()?.let { throw it }
            diagnostic()
            throw IllegalStateException("Failed to serialize publish event")
        }
        return output.toByteArray()
    }

    private fun diagnostic() {
        System.err.println("ABSmartly: Failed to serialize publish event")
    }

    override fun serialize(event: PublishEvent): ByteArray? {
        return try {
            writer.writeValueAsBytes(event)
        } catch (_: Exception) {
            diagnostic()
            null
        }
    }
}
