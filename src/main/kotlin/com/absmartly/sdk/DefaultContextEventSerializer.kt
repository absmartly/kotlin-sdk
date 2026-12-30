package com.absmartly.sdk

import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.BeanDescription
import com.fasterxml.jackson.databind.BeanProperty
import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.SerializationConfig
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.jsontype.TypeSerializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.BeanSerializerFactory
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier
import com.fasterxml.jackson.databind.ser.ContextualSerializer
import com.fasterxml.jackson.databind.ser.impl.IteratorSerializer
import com.fasterxml.jackson.databind.ser.std.AsArraySerializerBase
import com.fasterxml.jackson.databind.ser.std.IterableSerializer
import com.fasterxml.jackson.databind.ser.std.StdDelegatingSerializer
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference

class DefaultContextEventSerializer : ContextEventSerializer {
    private val writer = jacksonObjectMapper().registerModule(
        SimpleModule().addSerializer(ReplayValue::class.java, ReplaySerializer()).setSerializerModifier(
            object : BeanSerializerModifier() {
                override fun modifySerializer(config: SerializationConfig, beanDesc: BeanDescription, serializer: JsonSerializer<*>): JsonSerializer<*> =
                    ReplaySequenceSerializer.wrap(serializer)
            }
        )
    ).apply {
        serializerFactory = object : BeanSerializerFactory((serializerFactory as BeanSerializerFactory).factoryConfig) {
            override fun createSerializer(provider: SerializerProvider, type: JavaType): JsonSerializer<Any> {
                val serializer = super.createSerializer(provider, type)
                if (type.isTypeOrSubTypeOf(Sequence::class.java) && serializer is StdDelegatingSerializer &&
                    serializer.delegatee is ReplaySequenceSerializer<*>) {
                    return SequenceSerializer(serializer)
                }
                return serializer
            }
        }
    }.writerFor(PublishEvent::class.java)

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

    private class ReplayKey(source: Any) : WeakReference<Any>(source) {
        private val hash = System.identityHashCode(source)
        override fun hashCode() = hash
        override fun equals(other: Any?) = this === other || other is ReplayKey && get()?.let { it === other.get() } == true
    }

    private class Records {
        val opened = mutableMapOf<ReplayKey, History>()
        val histories = mutableMapOf<ReplayKey, History>()

        fun history(source: Iterator<*>) = histories.getOrPut(ReplayKey(source)) { History() }
    }

    private class ReplayValue(
        val value: Any,
        private val records: Records = Records()
    ) {
        private val sources = mutableMapOf<ReplayKey, Iterator<*>>()
        var oversized = false

        fun nextFlush() = ReplayValue(value, records)

        fun source(value: Any, create: () -> Iterator<*>): Iterator<*> {
            val key = ReplayKey(value)
            val cached = sources[key]
            if (cached != null && records.history(cached).failure == null) return cached
            val opened = try {
                create()
            } catch (consumed: IllegalStateException) {
                val history = records.opened[key] ?: throw consumed
                history.reopen().also { records.histories[ReplayKey(it)] = history }
            }
            val history = records.history(opened)
            records.opened.put(key, history)?.unfinished = null
            if (!history.complete && history.failure == null) history.unfinished = opened
            sources[key] = opened
            return opened
        }

        fun cursor(source: Iterator<*>): Iterator<*> = records.history(source).cursor(source)

        fun write(gen: JsonGenerator, provider: SerializerProvider, property: BeanProperty?) = synchronized(records) {
            sources.keys.removeIf { it.get() == null }
            records.histories.keys.removeIf { it.get() == null }
            records.opened.keys.removeIf { it.get() == null }
            if (oversized) {
                sources.values.removeIf { !records.history(it).complete }
                oversized = false
            }
            val key = ReplayValue::class.java
            val parent = provider.getAttribute(key)
            provider.setAttribute(key, this)
            try {
                provider.findValueSerializer(value.javaClass, property).serialize(value, gen, provider)
            } finally {
                provider.setAttribute(key, parent)
            }
        }
    }

    private class History {
        private val items = mutableListOf<Any?>()
        var failure: Exception? = null
            private set
        var complete = false
            private set

        var unfinished: Iterator<*>? = null

        fun reopen(): Iterator<*> {
            failure?.let { throw it }
            return unfinished ?: items.iterator()
        }

        fun cursor(source: Iterator<*>): Iterator<Any?> = iterator {
            var index = 0
            while (true) {
                if (index == items.size) {
                    failure?.let { throw it }
                    if (complete) break
                    try {
                        if (!source.hasNext()) {
                            unfinished = null
                            complete = true
                            break
                        }
                        items.add(source.next())
                    } catch (error: Exception) {
                        unfinished = null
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

    private class SequenceSerializer(private val delegate: StdDelegatingSerializer) : JsonSerializer<Any>(), ContextualSerializer {
        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) =
            SequenceSerializer(delegate.createContextual(provider, property) as StdDelegatingSerializer)

        private fun replay(value: Any, provider: SerializerProvider): Any {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue ?: return value
            val sequence = value as Sequence<*>
            return Sequence { wrapper.source(sequence, sequence::iterator) }
        }

        override fun isEmpty(provider: SerializerProvider, value: Any) = delegate.isEmpty(provider, replay(value, provider))

        override fun serialize(value: Any, gen: JsonGenerator, provider: SerializerProvider) =
            delegate.serialize(replay(value, provider), gen, provider)

        override fun serializeWithType(value: Any, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer) =
            delegate.serializeWithType(replay(value, provider), gen, provider, type)
    }

    private class ReplaySequenceSerializer<T : Any>(
        private val delegate: AsArraySerializerBase<T>,
        private val contents: (T, JsonGenerator, SerializerProvider) -> kotlin.Unit,
        private val replay: (ReplayValue, T) -> T
    ) : JsonSerializer<T>(), ContextualSerializer {
        companion object {
            fun wrap(serializer: JsonSerializer<*>): JsonSerializer<*> = when (serializer) {
                is IteratorSerializer -> ReplaySequenceSerializer(serializer, serializer::serializeContents) { wrapper, value ->
                    wrapper.cursor(value)
                }
                is IterableSerializer -> ReplaySequenceSerializer(serializer, serializer::serializeContents) { wrapper, value ->
                    Iterable { wrapper.cursor(wrapper.source(value, value::iterator)) }
                }
                else -> serializer
            }
        }

        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) =
            wrap(delegate.createContextual(provider, property))

        private fun cursor(value: T, provider: SerializerProvider): T {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue ?: return value
            return replay(wrapper, value)
        }

        override fun isEmpty(provider: SerializerProvider, value: T) = delegate.isEmpty(provider, cursor(value, provider))

        override fun serialize(value: T, gen: JsonGenerator, provider: SerializerProvider) =
            delegate.serialize(cursor(value, provider), gen, provider)

        override fun serializeWithType(value: T, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer) {
            val id = type.writeTypePrefix(gen, type.typeId(value, JsonToken.START_ARRAY))
            gen.assignCurrentValue(value)
            contents(cursor(value, provider), gen, provider)
            type.writeTypeSuffix(gen, id)
        }
    }

    internal fun replayable(value: Any?): Any? = when (value) {
        null, is String, is Boolean, is Int, is Long, is Double, is Float, is Byte, is Short -> value
        else -> ReplayValue(value)
    }

    internal fun nextFlush(attribute: Attribute): Attribute {
        val wrapper = attribute.value as? ReplayValue ?: return attribute
        return Attribute(attribute.name, wrapper.nextFlush(), attribute.setAt)
    }

    internal fun notificationValue(value: Any?): Any? = if (value is ReplayValue) value.value else value

    internal fun checkEnvelope(event: PublishEvent) {
        val minimum = PublishEvent(event.hashed, event.units, event.publishedAt, goals = listOf(GoalAchievement()), attributes = event.attributes)
        try {
            writeBatch(minimum, MAX_PUBLISH_BYTES)
        } catch (_: PublishSizeLimit) {
            event.attributes?.forEach { (it.value as? ReplayValue)?.oversized = true }
            diagnostic()
            throw IllegalStateException("Publish metadata exceeds the collector body limit")
        }
    }

    internal fun serializeBatch(event: PublishEvent, limit: Int): ByteArray = try {
        writeBatch(event, limit).toByteArray()
    } catch (error: PublishSizeLimit) {
        if (limit == MAX_PUBLISH_BYTES) {
            event.goals?.singleOrNull()?.properties?.values?.forEach { (it as? ReplayValue)?.oversized = true }
        }
        throw error
    }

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
