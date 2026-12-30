package com.absmartly.sdk

import com.fasterxml.jackson.annotation.ObjectIdGenerator
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.databind.BeanDescription
import com.fasterxml.jackson.databind.BeanProperty
import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.SerializationConfig
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.cfg.CacheProvider
import com.fasterxml.jackson.databind.introspect.ObjectIdInfo
import com.fasterxml.jackson.databind.jsontype.TypeSerializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.BeanPropertyWriter
import com.fasterxml.jackson.databind.ser.BeanSerializerFactory
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier
import com.fasterxml.jackson.databind.ser.ContextualSerializer
import com.fasterxml.jackson.databind.ser.DefaultSerializerProvider
import com.fasterxml.jackson.databind.ser.SerializerFactory
import com.fasterxml.jackson.databind.ser.impl.IteratorSerializer
import com.fasterxml.jackson.databind.ser.impl.PropertyBasedObjectIdGenerator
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
                override fun changeProperties(
                    config: SerializationConfig, beanDesc: BeanDescription, properties: MutableList<BeanPropertyWriter>
                ): MutableList<BeanPropertyWriter> {
                    properties.replaceAll { if (it.javaClass == BeanPropertyWriter::class.java) ReplayField(it) else it }
                    return properties
                }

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
        setSerializerProvider(PublishProvider())
    }.writerFor(PublishEvent::class.java)

    private class PublishProvider : DefaultSerializerProvider {
        constructor() : super()
        private constructor(source: PublishProvider, config: SerializationConfig, factory: SerializerFactory) : super(source, config, factory)
        private constructor(source: PublishProvider, caches: CacheProvider) : super(source, caches)

        override fun createInstance(config: SerializationConfig, factory: SerializerFactory) = PublishProvider(this, config, factory)
        override fun withCaches(caches: CacheProvider) = PublishProvider(this, caches)

        private val propertyIds = mutableSetOf<PropertyBasedObjectIdGenerator>()

        fun writesObjectId(field: BeanPropertyWriter) = propertyIds.any { generator ->
            generator.canUseFor(PropertyBasedObjectIdGenerator(ObjectIdInfo.empty(), field).forScope(generator.scope))
        }

        override fun findObjectId(value: Any, generator: ObjectIdGenerator<*>) =
            super.findObjectId(value, generator).also {
                if (generator is PropertyBasedObjectIdGenerator) propertyIds.add(generator)
                (getAttribute(ReplayValue::class.java) as? ReplayValue)?.let { it.objectIds++ }
            }
    }

    private class ReplayField(property: BeanPropertyWriter) : BeanPropertyWriter(property) {
        val lazySource = type.isTypeOrSubTypeOf(Sequence::class.java) || type.isTypeOrSubTypeOf(Iterator::class.java) ||
            type.rawClass == Iterable::class.java

        override fun serializeAsField(bean: Any, gen: JsonGenerator, provider: SerializerProvider) {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
            val output = gen.outputTarget as? LimitedOutput
            if (wrapper != null && !wrapper.goal && lazySource) {
                val previous = wrapper.pendingField
                wrapper.pendingField = ReplayKey(bean) to this
                try {
                    return super.serializeAsField(bean, gen, provider)
                } finally {
                    wrapper.pendingField = previous
                }
            }
            if (wrapper == null || !wrapper.goal || output == null || provider is PublishProvider && provider.writesObjectId(this)) {
                return super.serializeAsField(bean, gen, provider)
            }
            wrapper.fields?.get(ReplayKey(bean))?.get(this)?.let { json ->
                if (json.isNotEmpty()) {
                    gen.writeFieldName(serializedName)
                    gen.writeRawValue(json)
                }
                return
            }
            val ids = wrapper.objectIds
            val children = output.fields.size
            val start = output.size() + gen.outputBuffered
            val comma = if (gen.outputContext.entryCount == 0) 0 else 1
            super.serializeAsField(bean, gen, provider)
            if (ids == wrapper.objectIds) {
                val end = output.size() + gen.outputBuffered
                val value = if (end == start) end else start + comma + serializedName.asQuotedUTF8().size + 3
                if (children < output.fields.size) output.fields.subList(children, output.fields.size).clear()
                val field = FieldRange(bean, this, value, end)
                if (lazySource && end > value) {
                    gen.flush()
                    output.remember(wrapper, field)
                } else {
                    output.fields.add(field)
                }
            }
        }
    }

    private class FieldRange(val bean: Any, val writer: ReplayField, val start: Int, val end: Int)

    private class LimitedOutput(private var limit: Int) : ByteArrayOutputStream() {
        val fields = mutableListOf<FieldRange>()

        fun remember(wrapper: ReplayValue, field: FieldRange) {
            val saved = wrapper.fields ?: mutableMapOf<ReplayKey, MutableMap<ReplayField, String>>().also { wrapper.fields = it }
            saved.getOrPut(ReplayKey(field.bean)) { mutableMapOf() }[field.writer] =
                String(buf, field.start, field.end - field.start, Charsets.UTF_8)
        }

        fun measure(gen: JsonGenerator, wrapper: ReplayValue, write: () -> kotlin.Unit) {
            val original = limit
            val start = count + gen.outputBuffered + 1
            if (start > limit) throw PublishSizeLimit()
            limit = start + MAX_PUBLISH_BYTES
            try {
                write()
                gen.flush()
                if (wrapper.objectIds == 0) {
                    wrapper.encoded = String(buf, start, count - start, Charsets.UTF_8)
                } else {
                    for (field in fields) remember(wrapper, field)
                }
            } finally {
                fields.clear()
                limit = original
            }
            if (count > limit) throw PublishSizeLimit()
        }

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

    private class Read(val index: Int, val iterator: Iterator<*>, val field: Pair<ReplayKey, ReplayField>?)

    private class Records {
        val opened = mutableMapOf<ReplayKey, History>()
        val histories = mutableMapOf<ReplayKey, History>()
        val interrupted = mutableMapOf<History, Read>()

        fun history(source: Iterator<*>) = histories.getOrPut(ReplayKey(source)) { History() }

        fun finish(reads: Map<History, Read>) {
            if (interrupted.isNotEmpty()) {
                val covered = if (reads.keys.any { it.incomplete }) reads.size else 0
                val completedFields = reads.mapNotNullTo(mutableSetOf()) { (history, read) ->
                    if (history.complete) read.field else null
                }
                val live = opened.values.toSet()
                interrupted.entries.removeIf { (history, read) ->
                    read.index < covered || read.field in completedFields || history !in live || !history.incomplete
                }
            }
            for ((history, read) in reads) {
                if (history.incomplete) interrupted[history] = read
            }
        }
    }

    private class ReplayValue(
        val value: Any,
        private val records: Records = Records(),
        val goal: Boolean = false
    ) {
        var encoded: String? = null
        var objectIds = 0
        var fields: MutableMap<ReplayKey, MutableMap<ReplayField, String>>? = null
        private val sources = mutableMapOf<ReplayKey, Iterator<*>>()
        var pendingField: Pair<ReplayKey, ReplayField>? = null
        private val reads = mutableMapOf<History, Read>()
        private var oversized = false

        fun nextFlush() = ReplayValue(value, records)

        fun source(value: Any, create: () -> Iterator<*>): Iterator<*> {
            val key = ReplayKey(value)
            val cached = sources[key]
            val opened = cached ?: try {
                create()
            } catch (consumed: IllegalStateException) {
                val history = records.opened[key] ?: throw consumed
                val replay = records.interrupted[history]?.iterator ?: history.reopen()
                records.histories[ReplayKey(replay)] = history
                replay
            }
            val history = records.history(opened)
            if (cached == null) {
                records.opened[key] = history
                sources[key] = opened
            }
            reads.getOrPut(history) { Read(reads.size, opened, pendingField) }
            pendingField = null
            return opened
        }

        fun cursor(source: Iterator<*>): Iterator<*> = records.history(source).cursor(source)

        fun reject() = synchronized(records) {
            oversized = true
            encoded = null
            fields?.values?.forEach { properties -> properties.keys.removeIf { !it.lazySource } }
            sources.replaceAll { _, iterator ->
                val history = records.history(iterator)
                if (history.complete) history.reopen().also { records.histories[ReplayKey(it)] = history } else iterator
            }
        }

        fun release() {
            encoded = null
            fields = null
            sources.clear()
            records.histories.clear()
            records.opened.clear()
            records.interrupted.clear()
        }

        fun write(gen: JsonGenerator, provider: SerializerProvider, property: BeanProperty?) = synchronized(records) {
            encoded?.let { return@synchronized gen.writeRawValue(it) }
            fields?.keys?.removeIf { it.get() == null }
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
                val serializer = provider.findValueSerializer(value.javaClass, property)
                val output = gen.outputTarget as? LimitedOutput
                if (goal && output != null) {
                    output.measure(gen, this) { serializer.serialize(value, gen, provider) }
                } else {
                    serializer.serialize(value, gen, provider)
                }
            } finally {
                provider.setAttribute(key, parent)
                records.finish(reads)
                reads.clear()
                sources.values.removeIf { records.history(it).failure != null }
            }
        }
    }

    private class History {
        private val items = mutableListOf<Any?>()
        var failure: Exception? = null
            private set
        var complete = false
            private set

        val incomplete get() = !complete && failure == null

        fun reopen(): Iterator<*> {
            failure?.let { throw it }
            check(complete)
            return items.iterator()
        }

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

    internal fun replayable(value: Any?): Any? = replayable(value, false)

    internal fun replayableGoal(value: Any?): Any? = replayable(value, true)

    private fun replayable(value: Any?, goal: Boolean): Any? = when (value) {
        null, is String, is Boolean, is Int, is Long, is Double, is Float, is Byte, is Short -> value
        else -> ReplayValue(value, goal = goal)
    }

    internal fun nextFlush(attribute: Attribute): Attribute {
        val wrapper = attribute.value as? ReplayValue ?: return attribute
        return Attribute(attribute.name, wrapper.nextFlush(), attribute.setAt)
    }

    internal fun releaseGoals(batch: PublishEvent) {
        batch.goals?.forEach { goal -> goal.properties?.values?.forEach { (it as? ReplayValue)?.release() } }
    }

    internal fun notificationValue(value: Any?): Any? = if (value is ReplayValue) value.value else value

    internal fun checkEnvelope(event: PublishEvent) {
        val minimum = PublishEvent(event.hashed, event.units, event.publishedAt, goals = listOf(GoalAchievement()), attributes = event.attributes)
        try {
            writeBatch(minimum, MAX_PUBLISH_BYTES)
        } catch (_: PublishSizeLimit) {
            event.attributes?.forEach { (it.value as? ReplayValue)?.reject() }
            diagnostic()
            throw IllegalStateException("Publish metadata exceeds the collector body limit")
        }
    }

    internal fun serializeBatch(event: PublishEvent, limit: Int): ByteArray = try {
        writeBatch(event, limit).toByteArray()
    } catch (error: PublishSizeLimit) {
        if (limit == MAX_PUBLISH_BYTES) {
            event.goals?.singleOrNull()?.properties?.values?.forEach { (it as? ReplayValue)?.reject() }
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
