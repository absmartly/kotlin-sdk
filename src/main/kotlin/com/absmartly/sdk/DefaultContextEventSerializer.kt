package com.absmartly.sdk

import com.fasterxml.jackson.annotation.ObjectIdGenerator
import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonGenerator
import com.fasterxml.jackson.core.JsonStreamContext
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import com.fasterxml.jackson.core.io.SerializedString
import com.fasterxml.jackson.core.json.JsonWriteContext
import com.fasterxml.jackson.databind.BeanDescription
import com.fasterxml.jackson.databind.BeanProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JavaType
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.JsonSerializer
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyName
import com.fasterxml.jackson.databind.SerializationConfig
import com.fasterxml.jackson.databind.SerializerProvider
import com.fasterxml.jackson.databind.cfg.CacheProvider
import com.fasterxml.jackson.databind.cfg.MapperConfig
import com.fasterxml.jackson.databind.introspect.AccessorNamingStrategy
import com.fasterxml.jackson.databind.introspect.AnnotatedClass
import com.fasterxml.jackson.databind.introspect.AnnotatedMember
import com.fasterxml.jackson.databind.introspect.AnnotationMap
import com.fasterxml.jackson.databind.introspect.BasicClassIntrospector
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition
import com.fasterxml.jackson.databind.introspect.ObjectIdInfo
import com.fasterxml.jackson.databind.introspect.POJOPropertiesCollector
import com.fasterxml.jackson.databind.jsontype.TypeSerializer
import com.fasterxml.jackson.databind.module.SimpleModule
import com.fasterxml.jackson.databind.ser.BeanPropertyWriter
import com.fasterxml.jackson.databind.ser.BeanSerializerFactory
import com.fasterxml.jackson.databind.ser.BeanSerializerModifier
import com.fasterxml.jackson.databind.ser.ContextualSerializer
import com.fasterxml.jackson.databind.ser.DefaultSerializerProvider
import com.fasterxml.jackson.databind.ser.PropertyBuilder
import com.fasterxml.jackson.databind.ser.ResolvableSerializer
import com.fasterxml.jackson.databind.ser.SerializerFactory
import com.fasterxml.jackson.databind.ser.impl.IteratorSerializer
import com.fasterxml.jackson.databind.ser.impl.PropertyBasedObjectIdGenerator
import com.fasterxml.jackson.databind.ser.impl.UnwrappingBeanPropertyWriter
import com.fasterxml.jackson.databind.ser.std.AsArraySerializerBase
import com.fasterxml.jackson.databind.ser.std.BeanSerializerBase
import com.fasterxml.jackson.databind.ser.std.IterableSerializer
import com.fasterxml.jackson.databind.ser.std.JsonValueSerializer
import com.fasterxml.jackson.databind.ser.std.StdDelegatingSerializer
import com.fasterxml.jackson.databind.util.NameTransformer
import com.fasterxml.jackson.databind.util.SimpleBeanPropertyDefinition
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.function.Supplier

class DefaultContextEventSerializer : ContextEventSerializer {
    private val activeValue = ThreadLocal<ReplayValue>()
    private val writer = jacksonObjectMapper().registerModule(
        SimpleModule().addSerializer(ReplayValue::class.java, ReplaySerializer(activeValue)).setSerializerModifier(
            object : BeanSerializerModifier() {
                override fun changeProperties(
                    config: SerializationConfig, beanDesc: BeanDescription, properties: MutableList<BeanPropertyWriter>
                ): MutableList<BeanPropertyWriter> {
                    properties.replaceAll { property ->
                        when (property.javaClass) {
                            BeanPropertyWriter::class.java -> ReplayField(property)
                            UnwrappingBeanPropertyWriter::class.java ->
                                ReplayUnwrapped(property, config.annotationIntrospector.findUnwrappingNameTransformer(property.member))
                            else -> property
                        }
                    }
                    return properties
                }

                override fun modifyKeySerializer(
                    config: SerializationConfig, type: JavaType, beanDesc: BeanDescription, serializer: JsonSerializer<*>
                ): JsonSerializer<*> = if (serializer is JsonValueSerializer) ReplayAnnotated(serializer) else serializer

                override fun modifySerializer(config: SerializationConfig, beanDesc: BeanDescription, serializer: JsonSerializer<*>): JsonSerializer<*> =
                    if (serializer is BeanSerializerBase && beanDesc.findAnyGetter() is ValueAccessor) ReplayAnnotated(serializer)
                    else ReplaySequenceSerializer.wrap(serializer)
            }
        )
    ).apply {
        serializerFactory = object : BeanSerializerFactory((serializerFactory as BeanSerializerFactory).factoryConfig) {
            override fun _constructWriter(
                provider: SerializerProvider, definition: BeanPropertyDefinition, builder: PropertyBuilder,
                staticTyping: Boolean, accessor: AnnotatedMember
            ): BeanPropertyWriter {
                if (accessor !is ValueAccessor) return super._constructWriter(provider, definition, builder, staticTyping, accessor)
                val property = SimpleBeanPropertyDefinition.construct(provider.config, accessor.original, definition.fullName)
                return super._constructWriter(provider, property, builder, staticTyping, accessor.original)
            }

            override fun _createSerializer2(
                provider: SerializerProvider, type: JavaType, description: BeanDescription, staticTyping: Boolean
            ): JsonSerializer<*> {
                val serializer = super._createSerializer2(provider, type, description, staticTyping)
                return if (serializer is JsonValueSerializer) ReplayAnnotated(serializer) else serializer
            }

            override fun createSerializer(provider: SerializerProvider, type: JavaType): JsonSerializer<Any> {
                val serializer = super.createSerializer(provider, type)
                if (type.isTypeOrSubTypeOf(Sequence::class.java) && serializer is StdDelegatingSerializer &&
                    serializer.delegatee is ReplaySequenceSerializer<*>) {
                    return SequenceSerializer(serializer)
                }
                return serializer
            }
        }
        setConfig(serializationConfig.with(object : BasicClassIntrospector() {
            override fun constructPropertyCollector(
                config: MapperConfig<*>, owner: AnnotatedClass, type: JavaType, serialize: Boolean, naming: AccessorNamingStrategy
            ) = object : POJOPropertiesCollector(config, serialize, type, owner, naming) {
                override fun getJsonKeyAccessor() = super.getJsonKeyAccessor()?.let { ValueAccessor(it, activeValue) }
                override fun getJsonValueAccessor() = super.getJsonValueAccessor()?.let { ValueAccessor(it, activeValue) }
                override fun getAnyGetterMethod() = super.getAnyGetterMethod()?.let { ValueAccessor(it, activeValue) }
            }
        }))
        setSerializerProvider(PublishProvider())
    }.writerFor(PublishEvent::class.java)

    private class ValueAccessor(
        val original: AnnotatedMember, private val active: ThreadLocal<ReplayValue>
    ) : AnnotatedMember(original) {
        override fun getValue(bean: Any): Any? {
            val wrapper = active.get() ?: return original.getValue(bean)
            val key = ReplayKey(bean) to this
            wrapper.pendingAccessor = key
            return wrapper.saved(key) { original.getValue(bean) }.get()
        }

        override fun withAnnotations(annotations: AnnotationMap) =
            ValueAccessor(original.withAnnotations(annotations) as AnnotatedMember, active)
        override fun getDeclaringClass() = original.declaringClass
        override fun getMember() = original.member
        override fun getAnnotated() = original.annotated
        override fun getModifiers() = member.modifiers
        override fun getName() = original.name
        override fun getType() = original.type
        override fun getRawType() = original.rawType
        override fun setValue(bean: Any, value: Any?) = original.setValue(bean, value)
        override fun equals(other: Any?) = other is ValueAccessor && original == other.original
        override fun hashCode() = original.hashCode()
        override fun toString() = original.toString()
    }

    private class PublishProvider : DefaultSerializerProvider {
        constructor() : super()
        private constructor(source: PublishProvider, config: SerializationConfig, factory: SerializerFactory) : super(source, config, factory)
        private constructor(source: PublishProvider, caches: CacheProvider) : super(source, caches)

        override fun createInstance(config: SerializationConfig, factory: SerializerFactory) = PublishProvider(this, config, factory)
        override fun withCaches(caches: CacheProvider) = PublishProvider(this, caches)

        override fun handlePrimaryContextualization(serializer: JsonSerializer<*>?, property: BeanProperty?) =
            wrapIdentity(super.handlePrimaryContextualization(serializer, property))

        override fun handleSecondaryContextualization(serializer: JsonSerializer<*>?, property: BeanProperty?) =
            wrapIdentity(super.handleSecondaryContextualization(serializer, property))

        private fun wrapIdentity(serializer: JsonSerializer<*>?) =
            if (serializer != null && serializer !is IdentitySerializer<*> && serializer.usesObjectId()) IdentitySerializer(serializer) else serializer

        private val propertyIds = mutableSetOf<PropertyBasedObjectIdGenerator>()

        fun writesObjectId(field: BeanPropertyWriter) = propertyIds.any { generator ->
            generator.canUseFor(PropertyBasedObjectIdGenerator(ObjectIdInfo.empty(), field).forScope(generator.scope))
        }

        override fun findObjectId(value: Any, generator: ObjectIdGenerator<*>) =
            super.findObjectId(value, generator).also { objectId ->
                if (generator is PropertyBasedObjectIdGenerator) propertyIds.add(generator)
                (getAttribute(ReplayValue::class.java) as? ReplayValue)?.let { wrapper ->
                    check(wrapper.row == null)
                    if (generator is PropertyBasedObjectIdGenerator && objectId.id == null) {
                        wrapper.identity?.let { snapshot ->
                            val key = ReplayKey(value)
                            wrapper.resumed[snapshot]?.identifiers?.record(wrapper.path(), key)
                            objectId.id = snapshot.ids.getOrPut(key) { objectId.generateId(value) }
                        }
                    }
                    wrapper.objectIds++
                }
            }
    }

    private class ReplayUnwrapped(property: BeanPropertyWriter, transformer: NameTransformer) :
        UnwrappingBeanPropertyWriter(property, transformer) {
        private val writer by lazy {
            object : UnwrappingBeanPropertyWriter(this, _nameTransformer) {
                init {
                    _accessorMethod = Supplier::class.java.getMethod("get")
                    _field = null
                }
            }
        }

        override fun _new(transformer: NameTransformer, name: SerializedString) =
            ReplayUnwrapped(super._new(transformer, name), transformer)

        override fun serializeAsField(bean: Any, gen: JsonGenerator, provider: SerializerProvider) {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
                ?: return super.serializeAsField(bean, gen, provider)
            wrapper.beginField(bean)
            val key = ReplayKey(bean) to member
            val saved = wrapper.saved(key) { get(bean) }
            if (saved.get() === bean) return super.serializeAsField(bean, gen, provider)
            try {
                writer.serializeAsField(saved, gen, provider)
            } catch (error: Exception) {
                if (generateSequence<Throwable>(error) { it.cause }.none { it is PublishSizeLimit }) wrapper.forget(key)
                throw error
            }
        }
    }

    private class ReplayField(property: BeanPropertyWriter, original: ReplayField? = null) : BeanPropertyWriter(property) {
        private val source = original ?: this
        override fun _new(name: PropertyName) = ReplayField(super._new(name), source)

        val lazySource = type.isTypeOrSubTypeOf(Sequence::class.java) || type.isTypeOrSubTypeOf(Iterator::class.java) ||
            type.rawClass == Iterable::class.java

        private class SavedField(property: ReplayField) : BeanPropertyWriter(property) {
            init {
                _accessorMethod = Supplier::class.java.getMethod("get")
                _field = null
            }
        }

        private fun writeField(
            bean: Any, gen: JsonGenerator, provider: SerializerProvider, wrapper: ReplayValue, element: Boolean = false
        ) {
            if (!lazySource && wrapper.goal && wrapper.row == null && !element) return super.serializeAsField(bean, gen, provider)
            val identity = ReplayKey(bean)
            val key = identity to member
            val previous = wrapper.pendingField
            if (lazySource) wrapper.pendingField = identity to source
            try {
                val saved = wrapper.saved(key) { get(bean) }
                val writer = SavedField(this)
                if (element) writer.serializeAsElement(saved, gen, provider) else writer.serializeAsField(saved, gen, provider)
            } catch (error: Exception) {
                if (generateSequence<Throwable>(error) { it.cause }.none { it is PublishSizeLimit }) {
                    wrapper.forget(key)
                }
                throw error
            } finally {
                wrapper.pendingField = previous
            }
        }

        override fun serializeAsElement(bean: Any, gen: JsonGenerator, provider: SerializerProvider) {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
            wrapper?.beginField(bean)
            if (wrapper == null || gen.outputTarget !is LimitedOutput || provider is PublishProvider && provider.writesObjectId(source)) {
                return super.serializeAsElement(bean, gen, provider)
            }
            writeField(bean, gen, provider, wrapper, element = true)
        }

        override fun serializeAsField(bean: Any, gen: JsonGenerator, provider: SerializerProvider) {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
            val output = gen.outputTarget as? LimitedOutput
            wrapper?.beginField(bean)
            if (wrapper == null || output == null) return super.serializeAsField(bean, gen, provider)
            val snapshot = wrapper.identity
            if (provider is PublishProvider && provider.writesObjectId(source)) {
                val id = snapshot?.ids?.get(ReplayKey(bean)) ?: return super.serializeAsField(bean, gen, provider)
                return SavedField(this).serializeAsField(Supplier { id }, gen, provider)
            }
            if (wrapper.row != null || !wrapper.goal && snapshot == null) {
                return writeField(bean, gen, provider, wrapper)
            }
            if (snapshot != null) {
                val key = ReplayKey(bean)
                wrapper.resumed[snapshot]?.fields?.record(wrapper.path(), key)
                val fields = snapshot.fields.getOrPut(key) { mutableMapOf() }
                if (source in fields) {
                    fields[source]?.let {
                        gen.writeFieldName(serializedName)
                        it.write(gen, provider)
                    }
                    return
                }
                val rows = checkNotNull(wrapper.identityBuffer)
                val first = rows.references.size
                val start = rows.position(gen)
                val comma = if (gen.outputContext.entryCount == 0) 0 else 1
                wrapper.row = Row(rows, snapshot)
                try {
                    writeField(bean, gen, provider, wrapper)
                    gen.flush()
                    output.copyTo(rows.bytes)
                    fields[source] = if (start == rows.bytes.size()) null
                        else rows.record(start + comma + serializedName.asQuotedUTF8().size + 3, first)
                } finally {
                    wrapper.row = null
                }
                return
            }
            wrapper.fields?.get(ReplayKey(bean))?.get(source)?.let { json ->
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
            writeField(bean, gen, provider, wrapper)
            if (ids == wrapper.objectIds) {
                val end = output.size() + gen.outputBuffered
                val value = if (end == start) end else start + comma + serializedName.asQuotedUTF8().size + 3
                if (children < output.fields.size) output.fields.subList(children, output.fields.size).clear()
                val field = FieldRange(bean, source, value, end)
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

    private class LimitedOutput(private var limit: Int, val envelope: Boolean) : ByteArrayOutputStream() {
        val fields = mutableListOf<FieldRange>()

        fun copyTo(rows: RowBytes) {
            val position = rows.origin + rows.size()
            rows.write(buf, position, count - position)
        }

        fun remember(wrapper: ReplayValue, field: FieldRange) {
            val saved = wrapper.fields
                ?: mutableMapOf<ReplayKey, MutableMap<ReplayField, String>>().also { wrapper.fields = it }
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

    private class ReadPath(private val parts: IntArray) {
        private val hash = parts.contentHashCode()

        override fun hashCode() = hash
        override fun equals(other: Any?) = other is ReadPath && parts.contentEquals(other.parts)
    }

    private class ReadPositions<K : Any> {
        private class Reads<K : Any>(var first: K) {
            var count = 0
            var rest: MutableList<K>? = null

            fun record(key: K): K? {
                val index = count++
                if (index == 0) return first.also { first = key }
                val remaining = rest ?: ArrayList<K>(1).also { rest = it }
                if (index <= remaining.size) return remaining.set(index - 1, key)
                remaining.add(key)
                return null
            }
        }

        private val keys = HashMap<ReadPath, Reads<K>>()
        private val replaced = mutableSetOf<K>()

        fun record(path: ReadPath, key: K) {
            val previous = keys.getOrPut(path) { Reads(key) }.record(key)
            if (previous != null && previous != key) replaced.add(previous)
        }

        fun finish(entries: MutableSet<K>?) {
            for (reads in keys.values) {
                reads.count = 0
                if (replaced.isNotEmpty()) {
                    replaced.remove(reads.first)
                    reads.rest?.forEach { replaced.remove(it) }
                }
            }
            if (replaced.isNotEmpty()) {
                entries?.removeAll(replaced)
                replaced.clear()
            }
        }
    }

    private class RowReads {
        val getters = ReadPositions<Pair<ReplayKey, AnnotatedMember>>()
        val sources = ReadPositions<ReplayKey>()
        val fields = ReadPositions<ReplayKey>()
        val identifiers = ReadPositions<ReplayKey>()

        fun finish(pending: ReadValues, failed: Boolean) {
            getters.finish(if (failed && pending.hasValues) pending.values.keys else null)
            sources.finish(if (failed && pending.hasSources) pending.sources.keys else null)
            if (pending is IdentityValues) {
                fields.finish(if (failed) pending.fields.keys else null)
                identifiers.finish(if (failed && pending.hasIds) pending.ids.keys else null)
            }
        }
    }

    private class RetryValue(val key: Pair<ReplayKey, AnnotatedMember>, private val value: Any?) : Supplier<Any?> {
        override fun get() = value
    }

    private class ReplayValue(
        val value: Any,
        private val records: Records = Records(),
        val goal: Boolean = false
    ) {
        companion object {
            private val onceClass = emptyList<Any>().iterator().asSequence().javaClass.name
        }

        var encoded: String? = null
        var objectIds = 0
        var fields: MutableMap<ReplayKey, MutableMap<ReplayField, String>>? = null
        var row: Row? = null
        var identity: IdentityValues? = null
        var identityBuffer: RowBuffer? = null
        private val sources = mutableMapOf<ReplayKey, Iterator<*>>()
        private val savedValues = mutableMapOf<Pair<ReplayKey, AnnotatedMember>, Supplier<Any?>?>()
        private var visited: MutableSet<Pair<ReplayKey, AnnotatedMember>>? = null
        var pendingField: Pair<ReplayKey, ReplayField>? = null
        var pendingAccessor: Pair<ReplayKey, AnnotatedMember>? = null
        private val reads = mutableMapOf<History, Read>()
        val resumed = mutableMapOf<ReadValues, RowReads>()
        private var oversized = false
        private var generator: JsonGenerator? = null
        private var root: JsonStreamContext? = null
        private var referenceStart: Int? = null

        fun path(): ReadPath {
            val current = checkNotNull(generator).outputContext
            var context: JsonStreamContext? = current
            var size = if (referenceStart == null) 0 else 1
            while (context != null && context !== root) {
                size++
                context = context.parent
            }
            val parts = IntArray(size)
            var index = 0
            context = current
            while (context != null && context !== root) {
                parts[index++] = if (context.inArray()) context.entryCount else -context.entryCount - 1
                context = context.parent
            }
            referenceStart?.let { parts[index] = it }
            return ReadPath(parts)
        }

        fun writeReference(reference: Reference, nested: JsonGenerator, provider: SerializerProvider) {
            val parent = generator
            val previous = referenceStart
            generator = nested
            referenceStart = reference.start
            try {
                reference.write(nested, provider)
            } finally {
                generator = parent
                referenceStart = previous
            }
        }

        fun nextFlush() = ReplayValue(value, records)

        private val scope get() = row?.pending ?: identity
        private val values get() = scope?.values ?: savedValues

        fun saved(key: Pair<ReplayKey, AnnotatedMember>, read: () -> Any?): Supplier<Any?> {
            val current = values
            val retry = resumed[scope]
            val saved = current[key] ?: run {
                val value = read()
                val result = if (retry == null) Supplier { value } else RetryValue(key, value)
                current[key] = result
                result
            }
            if (current === savedValues) visited?.add(key)
            else if (saved is RetryValue) retry?.getters?.record(path(), saved.key)
            else if (saved is RowValue) retry?.getters?.record(path(), key)
            return saved
        }

        fun complete(pending: PendingRow) {
            if (pending.hasValues) {
                val parent = values
                for ((key, saved) in pending.values) {
                    val type = key.second.rawType
                    if (!Iterator::class.java.isAssignableFrom(type) && !Sequence::class.java.isAssignableFrom(type) &&
                        type != Iterable::class.java) continue
                    val previous = parent[key]
                    if (saved != null && (previous == null || previous is RowValue)) {
                        parent[key] = if (saved is RowValue) saved else RowValue(saved)
                        resumed[scope]?.getters?.record(path(), key)
                    }
                }
            }
        }

        fun forget(key: Pair<ReplayKey, AnnotatedMember>) {
            if (key in values) values[key] = null
        }

        fun beginField(bean: Any) {
            if (pendingAccessor?.first?.get() === bean) pendingAccessor = null
        }

        fun source(value: Any, create: () -> Iterator<*>): Iterator<*> {
            val key = ReplayKey(value)
            val openedSources = scope?.sources ?: sources
            resumed[scope]?.sources?.record(path(), key)
            val cached = openedSources[key]
            val opened = cached ?: try {
                create()
            } catch (consumed: IllegalStateException) {
                val history = records.opened[key] ?: throw consumed
                val origin = consumed.stackTrace.firstOrNull() ?: throw consumed
                val constrained = origin.className == onceClass && origin.methodName == "iterator"
                val stream = origin.className == "java.util.stream.AbstractPipeline" && origin.methodName == "spliterator"
                if (!constrained && !stream) throw consumed
                val replay = records.interrupted[history]?.iterator ?: history.reopen()
                records.histories[ReplayKey(replay)] = history
                replay
            }
            val history = records.history(opened)
            if (cached == null) {
                records.opened[key] = history
                openedSources[key] = opened
            }
            reads.getOrPut(history) { Read(reads.size, opened, pendingField) }
            pendingField = null
            return opened
        }

        fun cursor(source: Iterator<*>, gen: JsonGenerator?, provider: SerializerProvider): Iterator<*> {
            val history = records.history(source)
            if (gen == null || gen.outputTarget !is LimitedOutput) return history.probe(source)
            return history.cursor(source, this, gen, provider)
        }

        fun resume(pending: ReadValues) {
            if (pending in resumed) return
            if (pending is IdentityValues) pending.retire()
            if (pending.hasValues) pending.values.keys.removeIf { it.first.get() == null }
            if (pending.hasSources) pending.sources.entries.removeIf { (key, source) ->
                key.get() == null || records.history(source).needsReopen
            }
            resumed[pending] = pending.positions ?: RowReads().also { pending.positions = it }
            pending.identity?.let { resume(it) }
        }

        fun reject() = synchronized(records) {
            oversized = true
            records.histories.values.forEach { it.reject() }
            encoded = null
            savedValues.clear()
            fields?.values?.forEach { properties -> properties.keys.removeIf { !it.lazySource } }
            sources.replaceAll { _, iterator ->
                val history = records.history(iterator)
                if (history.complete) history.reopen().also { records.histories[ReplayKey(it)] = history } else iterator
            }
        }

        fun release() {
            encoded = null
            fields = null
            savedValues.clear()
            sources.clear()
            records.histories.clear()
            records.opened.clear()
            records.interrupted.clear()
        }

        private fun retireUnused(complete: Boolean) {
            val used = visited ?: return
            var field = 0
            savedValues.keys.removeIf { (complete || field++ < used.size) && it !in used }
            var source = 0
            sources.values.removeIf { (complete || source++ < reads.size) && records.history(it) !in reads }
        }

        fun write(gen: JsonGenerator, provider: SerializerProvider, property: BeanProperty?): kotlin.Unit = synchronized(records) {
            encoded?.let { return@synchronized gen.writeRawValue(it) }
            savedValues.keys.removeIf { it.first.get() == null }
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
            generator = gen
            root = gen.outputContext
            var failed = false
            try {
                val serializer = provider.findValueSerializer(value.javaClass, property)
                val output = gen.outputTarget as? LimitedOutput
                if ((goal || output?.envelope == true) && (savedValues.isNotEmpty() || sources.isNotEmpty())) {
                    visited = mutableSetOf()
                }
                if (goal && output != null) {
                    output.measure(gen, this) { serializer.serialize(value, gen, provider) }
                } else {
                    serializer.serialize(value, gen, provider)
                    retireUnused(complete = true)
                }
            } catch (error: Exception) {
                if (generateSequence<Throwable>(error) { it.cause }.none { it is PublishSizeLimit }) {
                    retireUnused(complete = false)
                }
                failed = true
                throw error
            } finally {
                row = null
                generator = null
                root = null
                visited = null
                provider.setAttribute(key, parent)
                resumed.forEach { (pending, used) -> used.finish(pending, failed) }
                resumed.clear()
                records.finish(reads)
                if (encoded != null) savedValues.clear()
                reads.clear()
                sources.values.removeIf { records.history(it).failure != null }
            }
        }
    }

    private class IdentitySerializer<T : Any>(private val delegate: JsonSerializer<T>) : JsonSerializer<T>(), ContextualSerializer {
        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) =
            provider.handlePrimaryContextualization(delegate, property)

        override fun usesObjectId() = true
        override fun handledType() = delegate.handledType()
        override fun isEmpty(provider: SerializerProvider, value: T) = delegate.isEmpty(provider, value)
        override fun isUnwrappingSerializer() = delegate.isUnwrappingSerializer
        override fun unwrappingSerializer(transformer: NameTransformer) = IdentitySerializer(delegate.unwrappingSerializer(transformer))

        override fun serialize(value: T, gen: JsonGenerator, provider: SerializerProvider) =
            write(value, gen, provider, null)

        override fun serializeWithType(value: T, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer) =
            write(value, gen, provider, type)

        private fun write(
            value: T, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer?, replay: IdentityValues? = null
        ) {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
            val row = wrapper?.row
            val previous = wrapper?.identity
            val snapshot = replay ?: row?.pending?.snapshot() ?: previous
            val context = gen.outputContext
            val field = if (context.inObject() && !isUnwrappingSerializer) context.currentName else null
            val start = when {
                row == null -> 0
                field != null -> row.buffer.position(gen)
                isUnwrappingSerializer -> row.buffer.position(gen) + if (context.entryCount > 0) 1 else 0
                else -> row.buffer.valueStart(gen)
            }
            if (replay?.interrupted == true) wrapper?.resume(replay)
            val parentBuffer = wrapper?.identityBuffer
            if (snapshot != null && snapshot !== previous && wrapper != null) {
                val bytes = row?.buffer?.bytes ?: RowBytes((gen.outputTarget as LimitedOutput).size() + gen.outputBuffered)
                wrapper.identityBuffer = RowBuffer(bytes)
            }
            wrapper?.row = null
            wrapper?.identity = snapshot
            try {
                if (type == null) delegate.serialize(value, gen, provider) else delegate.serializeWithType(value, gen, provider, type)
                if (row != null) {
                    row.buffer.references.add(Reference(start, row.buffer.position(gen), field, isUnwrappingSerializer) { output, serializers ->
                        write(value, output, serializers, type, snapshot)
                    })
                }
            } catch (error: Exception) {
                if (replay != null) replay.interrupted = true
                throw error
            } finally {
                wrapper?.identityBuffer = parentBuffer
                wrapper?.identity = previous
                wrapper?.row = row
            }
        }
    }

    private class IdentityValues : ReadValues() {
        var interrupted = false
        val fields = mutableMapOf<ReplayKey, MutableMap<ReplayField, RecordedRow?>>()
        private val identifiers = lazy { mutableMapOf<ReplayKey, Any?>() }
        val hasIds get() = identifiers.isInitialized()
        val ids by identifiers

        fun retire() {
            interrupted = false
            fields.keys.removeIf { it.get() == null }
            if (hasIds) ids.keys.removeIf { it.get() == null }
        }
    }

    private class Reference(
        val start: Int, val end: Int, val field: String?, val unwrapped: Boolean,
        val write: (JsonGenerator, SerializerProvider) -> kotlin.Unit
    )

    private class RowValue(saved: Supplier<Any?>) : Supplier<Any?> by saved

    private open class ReadValues {
        private val getters = lazy { mutableMapOf<Pair<ReplayKey, AnnotatedMember>, Supplier<Any?>?>() }
        val hasValues get() = getters.isInitialized()
        val values by getters
        private val opened = lazy { mutableMapOf<ReplayKey, Iterator<*>>() }
        val hasSources get() = opened.isInitialized()
        val sources by opened
        var identity: IdentityValues? = null
        var positions: RowReads? = null

        fun snapshot() = identity ?: IdentityValues().also { identity = it }
    }

    private class PendingRow(val item: Any) : ReadValues()

    private class Row(val buffer: RowBuffer, val pending: ReadValues)

    private class RowBytes(val origin: Int) : ByteArrayOutputStream() {
        fun text(start: Int, end: Int): String = String(buf, start, end - start, Charsets.UTF_8)
    }

    private class RowBuffer(val bytes: RowBytes) {
        val references = mutableListOf<Reference>()

        fun position(gen: JsonGenerator) = (gen.outputTarget as LimitedOutput).size() + gen.outputBuffered - bytes.origin

        fun valueStart(gen: JsonGenerator): Int {
            val context = gen.outputContext
            return position(gen) + if (context.inObject() || context.inArray() && context.entryCount > 0) 1 else 0
        }

        fun record(start: Int, first: Int): RecordedRow =
            if (first == references.size) RecordedRow(this, start, bytes.size())
            else ReferencedRow(this, start, bytes.size(), first, references.size)
    }

    private open class RecordedRow(val rows: RowBuffer, val start: Int, val end: Int) {
        open fun write(gen: JsonGenerator, provider: SerializerProvider) = gen.writeRawValue(rows.bytes.text(start, end))
    }

    private class ReferencedRow(
        rows: RowBuffer, start: Int, end: Int, val firstReference: Int, val lastReference: Int
    ) : RecordedRow(rows, start, end) {
        companion object {
            private val factory = JsonFactory().setRootValueSeparator(null)
                .disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET).disable(JsonGenerator.Feature.AUTO_CLOSE_JSON_CONTENT)
        }

        override fun write(gen: JsonGenerator, provider: SerializerProvider) {
            val only = rows.references[firstReference]
            if (firstReference + 1 == lastReference && only.start <= start && only.end == end) {
                return only.write(gen, provider)
            }
            gen.writeRawValue("")
            gen.flush()
            val wrapper = provider.getAttribute(ReplayValue::class.java) as ReplayValue
            factory.createGenerator(gen.outputTarget as LimitedOutput).use { nested ->
                nested.codec = gen.codec
                var offset = start
                for (i in firstReference until lastReference) {
                    val reference = rows.references[i]
                    val context = nested.outputContext as JsonWriteContext
                    if (reference.unwrapped || reference.field != null && reference.start >= start) {
                        context.reset(JsonStreamContext.TYPE_OBJECT)
                        if (reference.field != null) context.writeFieldName(reference.field)
                    } else {
                        context.reset(JsonStreamContext.TYPE_ARRAY)
                    }
                    nested.writeRaw(rows.bytes.text(offset, maxOf(reference.start, start)))
                    wrapper.writeReference(reference, nested, provider)
                    offset = reference.end
                }
                nested.writeRaw(rows.bytes.text(offset, end))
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
        private var rejected = false
        val needsReopen get() = failure != null || rejected && !complete

        fun reject() {
            rejected = true
            val pending = items.lastOrNull() as? PendingRow ?: return
            pending.values.clear()
            pending.identity = null
        }

        fun reopen(): Iterator<*> {
            failure?.let { throw it }
            check(complete)
            return items.iterator()
        }

        private inline fun <T> read(block: () -> T): T = try {
            block()
        } catch (error: Exception) {
            failure = error
            throw error
        }

        fun probe(source: Iterator<*>) = object : Iterator<Any?> {
            private var index = 0

            override fun hasNext(): Boolean {
                if (index < items.size) return true
                failure?.let { throw it }
                if (!complete) complete = !read { source.hasNext() }
                return !complete
            }

            override fun next(): Any? {
                if (index == items.size) items.add(read { source.next() })
                return items[index++]
            }
        }

        fun cursor(source: Iterator<*>, wrapper: ReplayValue, gen: JsonGenerator, provider: SerializerProvider): Iterator<Any?> = iterator {
            val input = probe(source)
            val output = gen.outputTarget as LimitedOutput
            var buffer: RowBuffer? = null
            var index = 0
            while (input.hasNext()) {
                when (val item = input.next()) {
                    is RecordedRow -> item.write(gen, provider)
                    null, is String, is Boolean, is Int, is Long, is Double, is Float, is Byte, is Short -> yield(item)
                    else -> {
                        val parent = wrapper.row
                        val rows = parent?.buffer ?: buffer ?: RowBuffer(RowBytes(output.size() + gen.outputBuffered)).also { buffer = it }
                        val start = rows.valueStart(gen)
                        val first = rows.references.size
                        val pending = if (item is PendingRow) item.also(wrapper::resume)
                            else PendingRow(item).also { items[index] = it }
                        wrapper.row = Row(rows, pending)
                        yield(pending.item)
                        wrapper.row = parent
                        gen.flush()
                        output.copyTo(rows.bytes)
                        wrapper.complete(pending)
                        items[index] = rows.record(start, first)
                    }
                }
                index++
            }
        }
    }

    private class ReplayAnnotated<T : Any>(private val delegate: JsonSerializer<T>) :
        JsonSerializer<T>(), ContextualSerializer, ResolvableSerializer {
        override fun resolve(provider: SerializerProvider) {
            (delegate as? ResolvableSerializer)?.resolve(provider)
        }

        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) =
            ReplayAnnotated(provider.handlePrimaryContextualization(delegate, property))

        override fun unwrappingSerializer(transformer: NameTransformer) = ReplayAnnotated(delegate.unwrappingSerializer(transformer))
        override fun isUnwrappingSerializer() = delegate.isUnwrappingSerializer
        override fun usesObjectId() = delegate.usesObjectId()
        override fun handledType() = delegate.handledType()

        private inline fun <R> write(provider: SerializerProvider, encode: () -> R): R {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue ?: return encode()
            val parent = wrapper.pendingAccessor
            wrapper.pendingAccessor = null
            try {
                return encode()
            } catch (error: Exception) {
                if (generateSequence<Throwable>(error) { it.cause }.none { it is PublishSizeLimit }) {
                    wrapper.pendingAccessor?.let(wrapper::forget)
                }
                throw error
            } finally {
                wrapper.pendingAccessor = parent
            }
        }

        override fun isEmpty(provider: SerializerProvider, value: T) =
            write(provider) { delegate.isEmpty(provider, value) }

        override fun serialize(value: T, gen: JsonGenerator, provider: SerializerProvider) =
            write(provider) { delegate.serialize(value, gen, provider) }

        override fun serializeWithType(value: T, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer) =
            write(provider) { delegate.serializeWithType(value, gen, provider, type) }
    }

    private class ReplaySerializer(
        private val active: ThreadLocal<ReplayValue>, private val property: BeanProperty? = null
    ) : JsonSerializer<ReplayValue>(), ContextualSerializer {
        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) = ReplaySerializer(active, property)

        override fun serialize(wrapper: ReplayValue, gen: JsonGenerator, provider: SerializerProvider) {
            val previous = active.get()
            active.set(wrapper)
            try {
                wrapper.write(gen, provider, property)
            } finally {
                if (previous == null) active.remove() else active.set(previous)
            }
        }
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
        private val replay: (ReplayValue, T, JsonGenerator?, SerializerProvider) -> T
    ) : JsonSerializer<T>(), ContextualSerializer {
        companion object {
            fun wrap(serializer: JsonSerializer<*>): JsonSerializer<*> = when (serializer) {
                is IteratorSerializer -> ReplaySequenceSerializer(serializer, serializer::serializeContents) { wrapper, value, gen, provider ->
                    wrapper.cursor(value, gen, provider)
                }
                is IterableSerializer -> ReplaySequenceSerializer(serializer, serializer::serializeContents) { wrapper, value, gen, provider ->
                    var beforeArray = gen?.outputContext
                    Iterable {
                        val probing = beforeArray != null && gen?.outputContext === beforeArray
                        beforeArray = null
                        wrapper.cursor(wrapper.source(value, value::iterator), if (probing) null else gen, provider)
                    }
                }
                else -> serializer
            }
        }

        override fun createContextual(provider: SerializerProvider, property: BeanProperty?) =
            wrap(delegate.createContextual(provider, property))

        private fun cursor(value: T, provider: SerializerProvider, gen: JsonGenerator? = null): T {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue ?: return value
            return replay(wrapper, value, gen, provider)
        }

        override fun isEmpty(provider: SerializerProvider, value: T) = delegate.isEmpty(provider, cursor(value, provider))

        private inline fun write(value: T, gen: JsonGenerator, provider: SerializerProvider, encode: (T) -> kotlin.Unit) {
            val wrapper = provider.getAttribute(ReplayValue::class.java) as? ReplayValue
            val parent = wrapper?.row
            try {
                encode(cursor(value, provider, gen))
            } finally {
                wrapper?.row = parent
            }
        }

        override fun serialize(value: T, gen: JsonGenerator, provider: SerializerProvider) =
            write(value, gen, provider) { delegate.serialize(it, gen, provider) }

        override fun serializeWithType(value: T, gen: JsonGenerator, provider: SerializerProvider, type: TypeSerializer) =
            write(value, gen, provider) { input ->
                val id = type.writeTypePrefix(gen, type.typeId(value, JsonToken.START_ARRAY))
                gen.assignCurrentValue(value)
                contents(input, gen, provider)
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

    private val reader = ObjectMapper().apply {
        enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        factory.setStreamReadConstraints(StreamReadConstraints.builder()
            .maxNameLength(MAX_PUBLISH_BYTES)
            .maxNumberLength(MAX_PUBLISH_BYTES)
            .build())
    }

    internal fun readNotification(content: ByteArray): PublishEvent = try {
        reader.readValue(content, PublishEvent::class.java)
    } catch (_: Exception) {
        diagnostic()
        throw IllegalStateException("Failed to read publish notification")
    }

    internal fun prepareNotification(batch: PublishEvent, accepted: PublishEvent, snapshots: IdentityHashMap<Any, Any>) {
        accepted.attributes?.forEachIndexed { index, attribute ->
            attribute.value = snapshots.typedValue(attribute.value, batch.attributes?.get(index)?.value)
        }
        accepted.goals?.forEachIndexed { index, goal ->
            val original = batch.goals?.get(index)?.properties
            goal.properties = goal.properties?.mapValues { (key, value) -> snapshots.typedValue(value, original?.get(key)) }
        }
    }

    private fun matchesNumber(original: Number, value: Any?): Boolean = when (original) {
        is Double, is Float -> if (original.toDouble().isFinite()) {
            value is Number && original.toString().toBigDecimal().compareTo(value.toString().toBigDecimal()) == 0
        } else value == original.toString()
        else -> value is Number && original.toString() == value.toString()
    }

    private fun IdentityHashMap<Any, Any>.typedValue(value: Any?, source: Any?): Any? {
        val original = if (source is ReplayValue) source.value else source
        if (value == null || original == null) return value
        val snapshot = try {
            when {
                original is ByteArray && value is String -> java.util.Base64.getDecoder().decode(value)
                original is CharArray && value is String -> value.toCharArray()
                original is Char && value is String -> value.single()
                original is java.util.Date && (value is Int || value is Long) ->
                    (original.clone() as java.util.Date).apply { time = (value as Number).toLong() }
                original is java.util.Calendar && (value is Int || value is Long) ->
                    java.util.Calendar.getInstance().apply { timeInMillis = (value as Number).toLong() }
                original is JsonNode -> reader.valueToTree<JsonNode>(value)
                original is String && original == value -> original
                original is Enum<*> && original.name == value -> original
                original is java.util.UUID && original.toString() == value -> original
                original is Number -> when (original) {
                    is Long, is Float, is Double, is Short, is Byte, is java.math.BigInteger, is java.math.BigDecimal ->
                        if (matchesNumber(original, value)) original else value
                    else -> value
                }
                original is Array<*> && value is List<*> -> {
                    val items = Array(value.size) { typedValue(value[it], original.getOrNull(it)) }
                    val type = original.javaClass.componentType
                    if (items.any { it != null && !type.isInstance(it) }) items
                    else java.lang.reflect.Array.newInstance(type, items.size).also { System.arraycopy(items, 0, it, 0, items.size) }
                }
                original.javaClass.isArray && value is List<*> -> {
                    val array = reader.convertValue(value, original.javaClass)
                    if (value.indices.all { i ->
                        val item = java.lang.reflect.Array.get(array, i)
                        if (item is Number) matchesNumber(item, value[i]) else item == value[i]
                    }) array else value
                }
                original is List<*> && original is RandomAccess && value is List<*> ->
                    value.mapIndexed { i, item -> typedValue(item, original.getOrNull(i)) }
                original is java.util.LinkedList<*> && value is List<*> -> {
                    val hints = original.toTypedArray()
                    value.mapIndexedTo(java.util.LinkedList()) { i, item -> typedValue(item, hints.getOrNull(i)) }
                }
                original is Set<*> && value is List<*> -> {
                    val hints = if (original.javaClass == LinkedHashSet::class.java || original.javaClass == HashSet::class.java) {
                        original.toTypedArray()
                    } else emptyArray<Any?>()
                    val items = value.mapIndexedTo(linkedSetOf()) { i, item -> typedValue(item, hints.getOrNull(i)) }
                    if (items.size == value.size) items else value
                }
                original is Map<*, *> && value is Map<*, *> ->
                    value.mapValues { (key, item) -> typedValue(item, original[key]) }
                else -> value
            }
        } catch (_: Exception) {
            value
        }
        if (snapshot == null || snapshot === original || snapshot is Number || snapshot is Boolean) return snapshot
        val previous = this[original]
        if (sameSnapshot(previous, snapshot)) return previous
        this[original] = snapshot
        return snapshot
    }

    private fun sameSnapshot(previous: Any?, current: Any?): Boolean {
        if (previous === current) return true
        if (previous == null || current == null || previous.javaClass != current.javaClass) return false
        return when {
            previous is Map<*, *> && current is Map<*, *> ->
                previous.size == current.size && previous.all { (key, item) ->
                    current.containsKey(key) && sameSnapshot(item, current[key])
                }
            previous is Collection<*> && current is Collection<*> -> {
                val items = current.iterator()
                previous.size == current.size && previous.all { sameSnapshot(it, items.next()) }
            }
            previous is Array<*> && current is Array<*> ->
                previous.size == current.size && previous.indices.all { sameSnapshot(previous[it], current[it]) }
            else -> java.util.Objects.deepEquals(previous, current)
        }
    }

    internal fun checkEnvelope(event: PublishEvent) {
        val minimum = PublishEvent(event.hashed, event.units, event.publishedAt, goals = listOf(GoalAchievement()), attributes = event.attributes)
        try {
            writeBatch(minimum, MAX_PUBLISH_BYTES, envelope = true)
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

    private fun writeBatch(event: PublishEvent, limit: Int, envelope: Boolean = false): LimitedOutput {
        val output = LimitedOutput(limit, envelope)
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
