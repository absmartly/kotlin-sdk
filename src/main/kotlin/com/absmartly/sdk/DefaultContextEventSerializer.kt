package com.absmartly.sdk

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.databind.BeanDescription
import com.fasterxml.jackson.databind.BeanProperty
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.SerializationConfig
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.jsontype.TypeSerializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier
import com.fasterxml.jackson.databind.ser.ContextualSerializer
import com.fasterxml.jackson.databind.ser.impl.IteratorSerializer
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference

class DefaultContextEventSerializer : ContextEventSerializer {
    private val writer = jacksonObjectMapper().registerModule(
        SimpleModule().addSerializer(ReplayValue::class.java, ReplaySerializer()).setSerializerModifier(
            object : BeanSerializerModifier() {
                override fun modifySerializer(config: SerializationConfig, beanDesc: BeanDescription, serializer: JsonSerializer<*>): JsonSerializer<*> =
                    if (serializer is IteratorSerializer) ReplayIteratorSerializer(serializer) else serializer
            }
        )
    ).writerFor(PublishEvent::class.java)

    private class LimitedOutput(private val limit: Int) : ByteArrayOutputStream() {
        override fun write(bytes: ByteArray, off: Int, len: Int) {
            if (len > limit - count) throw PublishSizeLimit()
            super.write(bytes, off, len)
        }

        override fun write(value: Int) {
            if (count >= limit) throw PublishSizeLimit()
            super.write(value)
        }
    }

    private class IteratorKey(source: Iterator<*>) : WeakReference<Iterator<*>>(source) {
        private val hash = System.identityHashCode(source)
        override fun hashCode() = hash
        override fun equals(other: Any?) = this === other || other is IteratorKey && get()?.let { it === other.get() } == true
    }

    private class ReplayValue(val value: Any) {
        private var histories: MutableMap<IteratorKey, History>? = null

        fun cursor(source: Iterator<*>): Iterator<*> {
            val cache = histories ?: mutableMapOf<IteratorKey, History>().also { histories = it }
            return cache.getOrPut(IteratorKey(source)) { History() }.cursor(source)
        }

        @Synchronized
        fun write(gen: JsonGenerator, provider: SerializerProvider, property: BeanProperty?) {
            histories?.keys?.removeIf { it.get() == null }
            val key = ReplayValue::class.java
            val previous = provider.getAttribute(key)
            provider.setAttribute(key, this)
            try {
                provider.findValueSerializer(value.javaClass, property).serialize(value, gen, provider)
            } finally {
                provider.setAttribute(key, previous)
            }
        }
    }

    private class History {
        private val items = mutableListOf<Any?>()
        private var failure: Exception? = null
        private var complete = false

        fun cursor(source: Iterator<*>): Iterator<Any?> = iterator {
            var index = 0
            while (true) {
                if (index == items.size) {
                    failure?.let { throw it }
                    if (complete) break
                    try {
                        if (!source.hasNext()) {
                            complete = true
                            break
                        }
                        items.add(source.next())
                    } catch (error: Exception) {
                        failure = error
                        throw error
                    }
                }
                yield(items[index++])
            }
        }
    }

    private class ReplaySerializer(private val property: BeanProperty? = null) : JsonSerializer<ReplayValue>(), ContextualSerializer {
        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) = ReplaySerializer(property)
        override fun serialize(wrapper: ReplayValue, gen: JsonGenerator, provider: SerializerProvider) = wrapper.write(gen, provider, property)
    }

    private class ReplayIteratorSerializer(private val delegate: IteratorSerializer) : JsonSerializer<Iterator<*>>(), ContextualSerializer {
        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) =
            ReplayIteratorSerializer(delegate.createContextual(provider, property) as IteratorSerializer)

        private fun cursor(value: Iterator<*>, provider: SerializerProvider): Iterator<*> {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
            return wrapper?.cursor(value) ?: value
        }

        override fun isEmpty(provider: SerializerProvider, value: Iterator<*>) = delegate.isEmpty(provider, cursor(value, provider))

        override fun serialize(value: Iterator<*>, gen: JsonGenerator, provider: SerializerProvider) =
            delegate.serialize(cursor(value, provider), gen, provider)

        override fun serializeWithType(value: Iterator<*>, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer) =
            delegate.serializeWithType(cursor(value, provider), gen, provider, type)
    }

    internal fun replayable(value: Any?): Any? = when (value) {
        null, is String, is Boolean, is Int, is Long, is Double, is Float, is Byte, is Short -> value
        else -> ReplayValue(value)
    }

    internal fun notificationValue(value: Any?): Any? = if (value is ReplayValue) value.value else value

    internal fun checkEnvelope(event: PublishEvent) {
        val minimum = PublishEvent(event.hashed, event.units, event.publishedAt, goals = listOf(GoalAchievement()), attributes = event.attributes)
        try {
            writeBatch(minimum, MAX_PUBLISH_BYTES)
        } catch (_: PublishSizeLimit) {
            diagnostic()
            throw IllegalStateException("Publish metadata exceeds the collector body limit")
        }
    }

    internal fun serializeBatch(event: PublishEvent, limit: Int): ByteArray = writeBatch(event, limit).toByteArray()

    private fun writeBatch(event: PublishEvent, limit: Int): LimitedOutput {
        val output = LimitedOutput(limit)
        try {
            writer.writeValue(output, event)
        } catch (error: Exception) {
            generateSequence<Throwable>(error) { it.cause }.filterIsInstance<PublishSizeLimit>().firstOrNull()?.let { throw it }
            diagnostic()
            throw IllegalStateException("Failed to serialize publish event")
        }
        return output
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
