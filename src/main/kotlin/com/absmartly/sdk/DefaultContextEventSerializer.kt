package com.absmartly.sdk

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.io.IOException

class DefaultContextEventSerializer : ContextEventSerializer {
    private val writer = jacksonObjectMapper().writerFor(PublishEvent::class.java)

    internal fun serializeBatch(event: PublishEvent, limit: Int): ByteArray {
        val output = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, off: Int, len: Int) {
                if (len > limit - count) throw PublishSizeLimit()
                super.write(bytes, off, len)
            }

            override fun write(value: Int) {
                if (count >= limit) throw PublishSizeLimit()
                super.write(value)
            }
        }
        try {
            writer.writeValue(output, event)
        } catch (error: IOException) {
            throw error.cause as? PublishSizeLimit ?: error
        }
        return output.toByteArray()
    }

    override fun serialize(event: PublishEvent): ByteArray? {
        return try {
            writer.writeValueAsBytes(event)
        } catch (e: Exception) {
            System.err.println("ABSmartly: Failed to serialize publish event: ${e.message}")
            null
        }
    }
}
