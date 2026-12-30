package com.absmartly.sdk

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.Closeable
import java.util.IdentityHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class Context private constructor(
    private val units: MutableMap<String, Any>,
    private val eventLogger: ContextEventLogger?,
    private val eventHandler: ContextPublisher?,
    private val dataProvider: ContextDataProvider?,
    private val publishDelay: Long,
    private val refreshInterval: Long,
    private val scheduler: ScheduledExecutorService?,
    // Non-empty application and environment names from the client config, which the collector also attaches
    // to every exposure server-side, so audiences and rule conditions can target them. Null/empty means unset.
    private val applicationName: String?,
    private val environmentName: String?,
    private val includeSystemAttributes: Boolean = false
) : Closeable {

    constructor(
        data: ContextData,
        units: Map<String, Any>,
        options: ContextOptions,
        eventLogger: ContextEventLogger? = null,
        startReady: Boolean = true
    ) : this(data, units, options, eventLogger, startReady, application = null, environment = null)

    // A separate overload, so the constructor above keeps its JVM signature; application and environment have no
    // defaults here so that calls without them still resolve to it.
    constructor(
        data: ContextData,
        units: Map<String, Any>,
        options: ContextOptions,
        eventLogger: ContextEventLogger? = null,
        startReady: Boolean = true,
        application: String?,
        environment: String?
    ) : this(
        units = HashMap(units),
        eventLogger = eventLogger,
        eventHandler = null,
        dataProvider = null,
        publishDelay = options.publishDelay,
        refreshInterval = options.refreshPeriod,
        scheduler = null,
        applicationName = application,
        environmentName = environment
    ) {
        if (startReady) {
            setData(data)
            ready_ = true
            readyFuture_.set(COMPLETED_VOID_FUTURE)
        } else {
            readyFuture_.set(CompletableFuture())
        }
    }

    companion object {
        private val COMPLETED_VOID_FUTURE: CompletableFuture<Void> = CompletableFuture.completedFuture(null)

        internal fun create(
            config: ContextConfig,
            dataFuture: CompletableFuture<ContextData>,
            dataProvider: ContextDataProvider?,
            eventHandler: ContextPublisher?,
            eventLogger: ContextEventLogger?,
            scheduler: ScheduledExecutorService?,
            application: String? = null,
            environment: String? = null
        ): Context {
            val units = mutableMapOf<String, Any>()

            val configLogger = config.eventLogger ?: eventLogger

            val context = Context(
                units = units,
                eventLogger = configLogger,
                eventHandler = eventHandler,
                dataProvider = dataProvider,
                publishDelay = config.publishDelay,
                refreshInterval = config.refreshInterval,
                scheduler = scheduler,
                applicationName = application,
                environmentName = environment,
                includeSystemAttributes = config.includeSystemAttributes
            )

            config.getUnits()?.let { context.setUnits(it) }
            config.getOverrides()?.forEach { (k, v) -> context.overrides[k] = v }
            config.getCustomAssignments()?.forEach { (k, v) -> context.cassignments[k] = v }
            config.getAttributes()?.forEach { (k, v) ->
                context.setAttribute(k, v)
            }

            val readyFuture = CompletableFuture<Void>()
            context.readyFuture_.set(readyFuture)
            dataFuture.thenAccept { data ->
                // While closing, the data is still applied: a close whose final publish fails reopens the context.
                if (context.closed_.get()) {
                    context.readyFuture_.getAndSet(COMPLETED_VOID_FUTURE)?.complete(null)
                    return@thenAccept
                }
                synchronized(context.refreshLock_) {
                    if (context.appliedRefreshSeq_ == 0L) context.setData(data)
                }
                context.logEvent(ContextEventLogger.EventType.Ready, data)
                val rf = context.readyFuture_.getAndSet(COMPLETED_VOID_FUTURE)
                rf?.complete(null)
                context.startTimers()
            }.exceptionally { exception ->
                if (context.closed_.get()) {
                    context.readyFuture_.getAndSet(COMPLETED_VOID_FUTURE)?.complete(null)
                    return@exceptionally null
                }
                synchronized(context.refreshLock_) {
                    if (context.appliedRefreshSeq_ == 0L) context.setDataFailed(exception)
                }
                val rf = context.readyFuture_.getAndSet(COMPLETED_VOID_FUTURE)
                rf?.complete(null)
                context.startTimers()
                null
            }

            return context
        }
    }

    private val objectMapper = jacksonObjectMapper()
    private val assignmentCache = ConcurrentHashMap<String, Assignment>()
    private val overrides = ConcurrentHashMap<String, Int>()
    private val cassignments = ConcurrentHashMap<String, Int>()
    private val attributes_ = mutableListOf<Attribute>()
    private val batchSerializer = (eventHandler as? DefaultContextPublisher)?.client?.serializer as? DefaultContextEventSerializer
    private val wireAttributes = mutableListOf<Attribute>()
    private var activeAttributes: List<Attribute>? = null
    private val eventLock_ = Any()
    private var exposures_ = mutableListOf<Exposure>()
    private var achievements_ = mutableListOf<GoalAchievement>()
    private var deferred_ = DeferredEvents()
    private var hasNewEvents = false
    private val hashedUnits_ = ConcurrentHashMap<String, ByteArray>()
    private val assigners_ = ConcurrentHashMap<String, VariantAssigner>()

    private val audienceMatcher = AudienceMatcher()

    private var data: ContextData = ContextData()
    private var index_ = mutableMapOf<String, ContextExperiment>()
    private var indexVariables_ = mutableMapOf<String, MutableList<ContextExperiment>>()

    @Volatile private var ready_ = false
    @Volatile private var failed_ = false
    @Volatile private var readyError_: Throwable? = null
    private val closed_ = AtomicBoolean(false)
    private val closing_ = AtomicBoolean(false)
    private val publishExecutor = (eventHandler as? DefaultContextPublisher)?.let { PublishExecutor(it.client.executor, closing_) }

    private val lifecycleLock_ = ReentrantReadWriteLock()
    @Volatile private var publishTask_: ScheduledFuture<*>? = null
    @Volatile private var refreshTask_: ScheduledFuture<*>? = null

    @Volatile private var scheduledRefresh_: CompletableFuture<Void>? = null
    private val inFlight_ = mutableSetOf<CompletableFuture<Void>>()
    private val refreshSeq_ = java.util.concurrent.atomic.AtomicLong(0)
    private val refreshLock_ = Any()
    private var appliedRefreshSeq_ = 0L

    private val attrsSeq_ = AtomicInteger(0)
    @Volatile private var evaluationAttrs_: Pair<Int, Map<String, Any?>>? = null
    private val pendingCount_ = AtomicInteger(0)

    private val readyFuture_ = AtomicReference<CompletableFuture<Void>?>(null)

    private class Assignment {
        var id: Int = 0
        var iteration: Int = 0
        var fullOnVariant: Int = 0
        var name: String = ""
        var unitType: String? = null
        var trafficSplit: DoubleArray = doubleArrayOf()
        var split: DoubleArray = doubleArrayOf()
        var seedHi: Int = 0
        var seedLo: Int = 0
        var trafficSeedHi: Int = 0
        var trafficSeedLo: Int = 0
        var variantConfigs: List<String?> = emptyList()
        var audience: String? = null
        var audienceStrict: Boolean = false
        var variant: Int = 0
        var assigned: Boolean = false
        var overridden: Boolean = false
        var eligible: Boolean = true
        var fullOn: Boolean = false
        var custom: Boolean = false
        var audienceMismatch: Boolean = false
        var ruleOverride: Boolean = false
        var ruleMissingUnit: Boolean = false
        @Volatile var assignmentRules: String? = null
        var variables: Map<String, Any?>? = null
        @Volatile var attrsSeq: Int = 0
        val exposed: AtomicBoolean = AtomicBoolean(false)
    }

    private class ContextExperiment(
        val data: Experiment,
        val variables: List<Map<String, Any?>>,
        // data.assignmentRules parsed once per data install; null when there are none or they are invalid.
        val rules: List<*>?
    )

    val isReady: Boolean get() = ready_
    val isFailed: Boolean get() = failed_
    val isClosed: Boolean get() = closed_.get()
    val isClosing: Boolean get() = !closed_.get() && closing_.get()
    val isFinalized: Boolean get() = isClosed
    val isFinalizing: Boolean get() = isClosing

    val pendingCount: Int get() = pendingCount_.get()

    fun readyError(): Throwable? = readyError_

    private fun startTimers() {
        val sched = scheduler ?: return
        synchronized(this) {
            if (closed_.get() || closing_.get() || publishTask_ != null || refreshTask_ != null) return
            if (publishDelay > 0) {
                publishTask_ = sched.scheduleWithFixedDelay({
                    try {
                        if (!closed_.get() && !closing_.get() && pendingCount_.get() > 0) flush()
                    } catch (_: Exception) {
                    }
                }, publishDelay, publishDelay, TimeUnit.MILLISECONDS)
            }
            if (refreshInterval > 0) {
                refreshTask_ = sched.scheduleWithFixedDelay({
                    try {
                        if (!closed_.get() && !closing_.get()) {
                            val prev = scheduledRefresh_
                            if (prev == null || prev.isDone) {
                                val f = refresh()
                                scheduledRefresh_ = f
                            }
                        }
                    } catch (e: Exception) {
                        logEvent(ContextEventLogger.EventType.Error, e)
                    }
                }, refreshInterval, refreshInterval, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun stopTimers() {
        synchronized(this) {
            publishTask_?.cancel(false)
            refreshTask_?.cancel(false)
            publishTask_ = null
            refreshTask_ = null
        }
    }

    fun getUnits(): Map<String, Any> = HashMap(units)

    fun getAttributes(): Map<String, Any?> = buildAttributesMap()

    fun setUnits(newUnits: Map<String, Any>) {
        for ((k, v) in newUnits) {
            setUnitValue(k, v)
        }
    }

    fun setAttributes(newAttributes: Map<String, Any?>) {
        for ((k, v) in newAttributes) {
            setAttribute(k, v)
        }
    }

    fun setOverrides(newOverrides: Map<String, Int>) {
        for ((k, v) in newOverrides) {
            setOverride(k, v)
        }
    }

    fun setCustomAssignments(newAssignments: Map<String, Int>) {
        for ((k, v) in newAssignments) {
            setCustomAssignment(k, v)
        }
    }

    fun waitUntilReady(): Context {
        if (!ready_) {
            val future = readyFuture_.get()
            if (future != null && !future.isDone) {
                future.join()
            }
        }
        return this
    }

    fun waitUntilReadyAsync(): CompletableFuture<Context> {
        if (ready_) {
            return CompletableFuture.completedFuture(this)
        }
        val rf = readyFuture_.get()
        return if (rf != null) {
            rf.thenApply { this }
        } else {
            CompletableFuture.completedFuture(this)
        }
    }

    val experiments: List<String>
        get() {
            checkReady(false)
            return data.experiments.map { it.name }
        }

    val variableKeys: Map<String, List<String>>
        get() {
            checkReady(true)
            val result = mutableMapOf<String, List<String>>()
            for ((key, exps) in indexVariables_) {
                result[key] = exps.map { it.data.name }
            }
            return result
        }

    val customFieldKeys: Set<String>
        get() {
            checkReady(true)
            val keys = mutableSetOf<String>()
            for (experiment in data.experiments) {
                experiment.customFieldValues?.forEach { keys.add(it.name) }
            }
            return keys
        }

    fun setUnit(unitType: String, uid: String) = setUnitValue(unitType, uid)

    // Numeric UIDs keep their type, as in the JavaScript SDK; they hash as their rounded integer form.
    fun setUnit(unitType: String, uid: Number) = setUnitValue(unitType, uid)

    private fun setUnitValue(unitType: String, uid: Any) {
        checkNotClosed()
        val value: Any = when (uid) {
            is String -> {
                val trimmed = uid.trim()
                if (trimmed.isEmpty()) {
                    throw IllegalArgumentException("Unit '$unitType' UID must not be blank.")
                }
                trimmed
            }
            is Number -> uid
            else -> throw IllegalArgumentException("Unit '$unitType' must be a string or a number.")
        }
        val previous = units[unitType]
        if (previous != null) {
            if (!sameUid(previous, value)) throw IllegalArgumentException("Unit '$unitType' UID already set.")
            // An equal reset keeps the stored value, which the cached unit hash was computed from.
            return
        }
        units[unitType] = value
        // A split rule resolved without its unit gave the full-on variant; re-randomize it now, but only while
        // that variant is still unseen.
        assignmentCache.values.removeIf { it.ruleMissingUnit && it.unitType == unitType && !it.exposed.get() }
    }

    // Exact numeric comparison, so distinct large Long ids that share a Double never compare equal.
    private fun sameUid(a: Any, b: Any): Boolean {
        if (a is Number && b is Number) {
            val x = Hashing.exactValue(a)
            val y = Hashing.exactValue(b)
            return if (x == null || y == null) a.toDouble().equals(b.toDouble()) else x.compareTo(y) == 0
        }
        return a == b
    }

    fun getUnit(unitType: String): Any? = units[unitType]

    fun setAttribute(name: String, value: Any?) {
        checkNotClosed()
        synchronized(attributes_) {
            val attribute = Attribute(name, value, System.currentTimeMillis())
            attributes_.add(attribute)
            wireAttributes.add(if (batchSerializer == null) attribute else Attribute(name, batchSerializer.replayable(value), attribute.setAt))
        }
        attrsSeq_.incrementAndGet()
    }

    fun getAttribute(name: String): Any? {
        synchronized(attributes_) {
            for (i in attributes_.indices.reversed()) {
                if (attributes_[i].name == name) return attributes_[i].value
            }
        }
        return null
    }

    fun setOverride(experimentName: String, variant: Int) {
        overrides[experimentName] = variant
    }

    fun setCustomAssignment(experimentName: String, variant: Int) {
        cassignments[experimentName] = variant
    }

    fun getTreatment(experimentName: String): Int {
        checkReady(true)
        val assignment = getAssignment(experimentName)
        if (!assignment.exposed.get()) {
            queueExposure(assignment)
        }
        return assignment.variant
    }

    fun peekTreatment(experimentName: String): Int {
        checkReady(true)
        return getAssignment(experimentName).variant
    }

    fun getVariableValue(key: String, defaultValue: Any?): Any? {
        checkReady(true)
        val assignment = getVariableAssignment(key)
        if (assignment != null && assignment.variables != null) {
            if (!assignment.exposed.get()) {
                queueExposure(assignment)
            }
            if (assignment.variables!!.containsKey(key)) {
                return assignment.variables!![key]
            }
        }
        return defaultValue
    }

    fun peekVariableValue(key: String, defaultValue: Any?): Any? {
        checkReady(true)
        val assignment = getVariableAssignment(key)
        if (assignment != null && assignment.variables != null) {
            if (assignment.variables!!.containsKey(key)) {
                return assignment.variables!![key]
            }
        }
        return defaultValue
    }

    fun getCustomFieldValue(experimentName: String, key: String): Any? {
        checkReady(true)
        val experiment = index_[experimentName] ?: return null
        val field = experiment.data.customFieldValues?.find { it.name == key } ?: return null
        if (field.value == null) return null

        return when {
            field.type != null && field.type!!.startsWith("json") -> {
                try {
                    objectMapper.readValue(field.value, Any::class.java)
                } catch (e: Exception) {
                    field.value
                }
            }
            field.type == "boolean" -> field.value.toBoolean()
            field.type == "number" -> {
                try {
                    field.value!!.toDouble()
                } catch (e: NumberFormatException) {
                    field.value
                }
            }
            else -> field.value
        }
    }

    fun getCustomFieldValueType(experimentName: String, key: String): String? {
        checkReady(true)
        val experiment = index_[experimentName] ?: return null
        val field = experiment.data.customFieldValues?.find { it.name == key } ?: return null
        return field.type
    }

    fun track(goalName: String, properties: Map<String, Any?>?) {
        val achievement = GoalAchievement(
            name = goalName,
            achievedAt = System.currentTimeMillis(),
            properties = properties?.let { java.util.TreeMap(it) }
        )
        val values = achievement.properties
        val queued = if (batchSerializer != null && values != null) {
            GoalAchievement(goalName, achievement.achievedAt, values.mapValues { batchSerializer.replayableGoal(it.value) })
        } else achievement
        val lock = lifecycleLock_.readLock()
        lock.lock()
        try {
            checkNotClosed()
            synchronized(eventLock_) {
                achievements_.add(queued)
                hasNewEvents = true
                pendingCount_.incrementAndGet()
            }
        } finally {
            lock.unlock()
        }
        logEvent(ContextEventLogger.EventType.Goal, achievement)
    }

    fun publish(): CompletableFuture<Void> = flush()

    override fun close() {
        if (closed_.get()) return
        val wl = lifecycleLock_.writeLock()
        val won: Boolean
        wl.lock()
        try {
            // Taking the write lock waits for in-flight event producers; later ones see closing_.
            won = !closed_.get() && closing_.compareAndSet(false, true)
        } finally {
            wl.unlock()
        }
        if (won) {
            stopTimers()
            val earlier = synchronized(eventLock_) { inFlight_.toList() }
            var failure: Throwable? = null
            try {
                if (pendingCount_.get() > 0) {
                    flush(finalPublish = true).join()
                }
            } catch (e: Throwable) {
                failure = e
            }
            publishExecutor?.drain()
            for (f in earlier) {
                try {
                    f.join()
                } catch (e: Exception) {
                    if (failure == null && pendingCount_.get() != 0) failure = e
                }
            }
            if (failure != null) {
                // A failed final publish leaves the events queued and the context open, so close() can be retried.
                closing_.set(false)
                startTimers()
                val cause = if (failure is java.util.concurrent.CompletionException && failure.cause != null) failure.cause!! else failure
                throw cause
            }
            // closing_ stays set: isClosing already reports false once closed_ is true, and keeping it
            // set stops a late close() from winning the CAS again.
            closed_.set(true)
            readyFuture_.get()?.let { if (!it.isDone) it.complete(null) }
            logEvent(ContextEventLogger.EventType.Close, null)
        }
    }

    @Deprecated("Use close() instead", ReplaceWith("close()"))
    fun finalize() {
        close()
    }

    fun setDataAndReady(newData: ContextData) {
        setData(newData)
        failed_ = false
        readyError_ = null
        ready_ = true
        logEvent(ContextEventLogger.EventType.Ready, newData)
        readyFuture_.getAndSet(COMPLETED_VOID_FUTURE)?.complete(null)
    }

    // A context whose initial load failed stays failed: refresh is a successful no-op, like the JavaScript SDK.
    fun refresh(): CompletableFuture<Void> {
        if (dataProvider == null || failed_) {
            return CompletableFuture.completedFuture(null)
        }
        if (closed_.get() || closing_.get()) return CompletableFuture.completedFuture(null)
        val seq = refreshSeq_.incrementAndGet()
        return dataProvider.getContextData().thenAccept { newData ->
            applyRefresh(seq, newData)
        }.whenComplete { _, ex ->
            if (ex != null) logEvent(ContextEventLogger.EventType.Error, unwrap(ex))
        }
    }

    fun refresh(newData: ContextData) {
        if (failed_ || closed_.get() || closing_.get()) return
        applyRefresh(refreshSeq_.incrementAndGet(), newData)
    }

    private fun unwrap(ex: Throwable): Throwable =
        if (ex is java.util.concurrent.CompletionException && ex.cause != null) ex.cause!! else ex

    private fun applyRefresh(seq: Long, newData: ContextData) {
        synchronized(refreshLock_) {
            if (closed_.get() || closing_.get()) return
            if (seq < refreshSeq_.get() || seq <= appliedRefreshSeq_) return
            appliedRefreshSeq_ = seq
            setData(newData)
            readyFuture_.getAndSet(COMPLETED_VOID_FUTURE)?.complete(null)
        }
        logEvent(ContextEventLogger.EventType.Refresh, newData)
    }

    internal fun setData(data: ContextData) {
        this.data = data
        val newIndex = mutableMapOf<String, ContextExperiment>()
        val newVarIndex = mutableMapOf<String, MutableList<ContextExperiment>>()

        for (experiment in data.experiments) {
            val rules = audienceMatcher.parseRules(experiment.assignmentRules)
            val variantVariables = mutableListOf<Map<String, Any?>>()
            for (variant in experiment.variants) {
                if (variant.config != null && variant.config!!.isNotEmpty()) {
                    try {
                        @Suppress("UNCHECKED_CAST")
                        val vars = objectMapper.readValue(variant.config, Map::class.java) as Map<String, Any?>
                        variantVariables.add(vars)

                        val indexed = ContextExperiment(experiment, variantVariables, rules)
                        for (key in vars.keys) {
                            val list = newVarIndex.getOrPut(key) { mutableListOf() }
                            val existing = list.find { it.data.name == experiment.name }
                            if (existing == null) {
                                val insertAt = list.indexOfFirst { it.data.id > experiment.id }
                                if (insertAt < 0) list.add(indexed) else list.add(insertAt, indexed)
                            }
                        }
                    } catch (e: Exception) {
                        variantVariables.add(emptyMap())
                    }
                } else {
                    variantVariables.add(emptyMap())
                }
            }
            newIndex[experiment.name] = ContextExperiment(experiment, variantVariables, rules)
        }

        index_ = newIndex
        indexVariables_ = newVarIndex
        ready_ = true

        val iter = assignmentCache.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            val assignment = entry.value
            val experiment = newIndex[entry.key]
            if (experiment == null) {
                if ((assignment.assigned || assignment.ruleOverride) && !assignment.overridden) iter.remove()
            } else if (!experimentMatches(experiment.data, assignment)) {
                if (assignment.overridden) {
                    continue
                } else {
                    iter.remove()
                }
            }
        }
    }

    private fun setDataFailed(exception: Throwable) {
        failed_ = true
        readyError_ = exception
        ready_ = true
        logEvent(ContextEventLogger.EventType.Error, exception)
    }

    private fun getAssignment(experimentName: String): Assignment {
        val cached = assignmentCache[experimentName]

        if (cached != null) {
            val custom = cassignments[experimentName]
            val override = overrides[experimentName]
            val experiment = index_[experimentName]

            if (override != null) {
                if (cached.overridden && cached.variant == override) {
                    return cached
                }
            } else if (experiment == null) {
                if (!cached.assigned && !cached.ruleOverride) {
                    return cached
                }
            } else if (custom == null || cached.ruleOverride || custom == cached.variant) {
                if (experimentMatches(experiment.data, cached) && attributesMatch(experiment, cached)) {
                    return cached
                }
            }
        }

        val custom = cassignments[experimentName]
        val override = overrides[experimentName]
        val experiment = index_[experimentName]

        val assignment = Assignment()
        assignment.name = experimentName
        assignment.eligible = true

        if (override != null) {
            if (experiment != null) {
                assignment.id = experiment.data.id
                assignment.unitType = experiment.data.unitType
            }
            assignment.overridden = true
            assignment.variant = override
        } else {
            if (experiment != null) {
                val unitType = experiment.data.unitType
                // Read before evaluating, so an attribute set meanwhile is still seen as newer than this assignment.
                val attrsSeq = attrsSeq_.get()

                // A matching rule is an explicit, author-specified assignment, like an override: it wins over the
                // audience, traffic and custom assignments, is not flagged assigned, and is exposed with ruleOverride.
                val rule = resolveRule(experiment, unitPinnedMissing = false)
                if (rule != null) {
                    assignment.variant = rule.variant
                    assignment.ruleOverride = true
                    assignment.ruleMissingUnit = rule.missingUnit
                }

                if (!assignment.ruleOverride && experiment.data.audience != null && experiment.data.audience!!.isNotEmpty()) {
                    val attrs = buildEvaluationAttributesMap()
                    val match = audienceMatcher.evaluate(experiment.data.audience!!, attrs)
                    if (match != null) assignment.audienceMismatch = !match.value
                }

                if (!assignment.ruleOverride && experiment.data.audienceStrict && assignment.audienceMismatch) {
                    assignment.variant = 0
                } else if (!assignment.ruleOverride && experiment.data.fullOnVariant == 0) {
                    val uid = units[experiment.data.unitType]
                    if (uid != null) {
                        val unitHash = getUnitHash(unitType!!, uid)
                        val assigner = getVariantAssigner(unitType, unitHash)
                        val eligible = assigner.assign(
                            experiment.data.trafficSplit,
                            experiment.data.trafficSeedHi,
                            experiment.data.trafficSeedLo
                        ) == 1
                        if (eligible) {
                            if (custom != null) {
                                assignment.variant = custom
                                assignment.custom = true
                            } else {
                                assignment.variant = assigner.assign(
                                    experiment.data.split,
                                    experiment.data.seedHi,
                                    experiment.data.seedLo
                                )
                            }
                        } else {
                            assignment.eligible = false
                            assignment.variant = 0
                        }
                        assignment.assigned = true
                    }
                } else if (!assignment.ruleOverride) {
                    assignment.assigned = true
                    assignment.variant = experiment.data.fullOnVariant
                    assignment.fullOn = true
                }

                assignment.unitType = unitType
                assignment.id = experiment.data.id
                assignment.iteration = experiment.data.iteration
                assignment.trafficSplit = experiment.data.trafficSplit
                assignment.split = experiment.data.split
                assignment.seedHi = experiment.data.seedHi
                assignment.seedLo = experiment.data.seedLo
                assignment.trafficSeedHi = experiment.data.trafficSeedHi
                assignment.trafficSeedLo = experiment.data.trafficSeedLo
                assignment.variantConfigs = experiment.data.variants.map { it.config }
                assignment.audience = experiment.data.audience
                assignment.audienceStrict = experiment.data.audienceStrict
                assignment.assignmentRules = experiment.data.assignmentRules
                assignment.fullOnVariant = experiment.data.fullOnVariant
                assignment.attrsSeq = attrsSeq
            }
        }

        if (experiment != null && assignment.variant >= 0 && assignment.variant < experiment.data.variants.size) {
            if (assignment.variant < experiment.variables.size) {
                assignment.variables = experiment.variables[assignment.variant]
            }
        }

        assignmentCache[experimentName] = assignment
        return assignment
    }

    private class RuleResolution(val variant: Int, val missingUnit: Boolean)

    // Variant bounds and split length are checked against the experiment, as in the JavaScript SDK; a rule that does
    // not fit is ignored. A split rule without its unit falls back to the experiment's full-on variant.
    private fun resolveRule(experiment: ContextExperiment, unitPinnedMissing: Boolean): RuleResolution? {
        val rules = experiment.rules ?: return null
        val action = audienceMatcher.evaluateParsedRules(rules, environmentName, buildEvaluationAttributesMap())
            ?: return null
        val data = experiment.data
        val variantCount = data.variants.size
        action.variant?.let { return if (it in 0 until variantCount) RuleResolution(it, false) else null }
        val split = action.split ?: return null
        if (split.size != variantCount) return null
        val unitType = data.unitType
        val uid = if (unitPinnedMissing) null else unitType?.let { units[it] }
        if (unitType == null || uid == null) return RuleResolution(data.fullOnVariant, true)
        return RuleResolution(getVariantAssigner(unitType, getUnitHash(unitType, uid)).assign(split, data.seedHi, data.seedLo), false)
    }

    // Revalidates a cached assignment after an attribute or its experiment's rules changed. It stays valid, and is
    // not exposed again, while the rule outcome and audience result are the same; then the validated rules and
    // attribute sequence are recorded so later reads skip the work. An exposed split resolved without its unit stays
    // pinned to that variant.
    private fun attributesMatch(experiment: ContextExperiment, assignment: Assignment): Boolean {
        val data = experiment.data
        if (data.assignmentRules == assignment.assignmentRules && attrsSeq_.get() <= assignment.attrsSeq) return true
        synchronized(assignment) {
            val rulesChanged = data.assignmentRules != assignment.assignmentRules
            val attrsSeq = attrsSeq_.get()
            if (!rulesChanged && attrsSeq <= assignment.attrsSeq) return true

            val rule = resolveRule(experiment, unitPinnedMissing = assignment.ruleMissingUnit && assignment.exposed.get())
            val cachedVariant = if (assignment.ruleOverride) assignment.variant else null
            if (rule?.variant != cachedVariant) return false

            // A rule-won assignment never consulted the audience, so the audience cannot make it stale.
            val audience = data.audience
            if (!assignment.ruleOverride && !audience.isNullOrEmpty() && attrsSeq > assignment.attrsSeq) {
                val match = audienceMatcher.evaluate(audience, buildEvaluationAttributesMap())
                val newAudienceMismatch = if (match != null) !match.value else false
                if (newAudienceMismatch != assignment.audienceMismatch) return false
            }

            if (rule != null) assignment.ruleMissingUnit = rule.missingUnit
            assignment.assignmentRules = data.assignmentRules
            assignment.attrsSeq = attrsSeq
            return true
        }
    }

    private fun getVariableAssignment(key: String): Assignment? {
        val keyExperiments = indexVariables_[key] ?: return null
        for (experiment in keyExperiments) {
            val assignment = getAssignment(experiment.data.name)
            if (assignment.assigned || assignment.overridden || assignment.ruleOverride) {
                return assignment
            }
        }
        return null
    }

    private fun experimentMatches(experiment: Experiment, assignment: Assignment): Boolean {
        return experiment.id == assignment.id &&
                experiment.unitType != null && experiment.unitType == assignment.unitType &&
                experiment.iteration == assignment.iteration &&
                experiment.fullOnVariant == assignment.fullOnVariant &&
                experiment.trafficSplit.contentEquals(assignment.trafficSplit) &&
                experiment.split.contentEquals(assignment.split) &&
                experiment.seedHi == assignment.seedHi && experiment.seedLo == assignment.seedLo &&
                experiment.trafficSeedHi == assignment.trafficSeedHi &&
                experiment.trafficSeedLo == assignment.trafficSeedLo &&
                experiment.variants.map { it.config } == assignment.variantConfigs &&
                experiment.audience == assignment.audience &&
                experiment.audienceStrict == assignment.audienceStrict
    }

    private fun queueExposure(assignment: Assignment) {
        val lock = lifecycleLock_.readLock()
        var publishedExposure: Exposure? = null
        lock.lock()
        try {
            if (closed_.get() || closing_.get()) return
            if (!assignment.exposed.compareAndSet(false, true)) return
            val exposure = Exposure(
                id = assignment.id,
                name = assignment.name,
                unit = assignment.unitType,
                variant = assignment.variant,
                exposedAt = System.currentTimeMillis(),
                assigned = assignment.assigned,
                eligible = assignment.eligible,
                overridden = assignment.overridden,
                fullOn = assignment.fullOn,
                custom = assignment.custom,
                audienceMismatch = assignment.audienceMismatch
            ).apply { ruleOverride = assignment.ruleOverride }
            synchronized(eventLock_) {
                exposures_.add(exposure)
                hasNewEvents = true
                pendingCount_.incrementAndGet()
            }
            publishedExposure = exposure
        } finally {
            lock.unlock()
        }
        logEvent(ContextEventLogger.EventType.Exposure, publishedExposure)
    }

    private fun flush(finalPublish: Boolean = false): CompletableFuture<Void> {
        val placeholder = CompletableFuture<Void>()
        synchronized(eventLock_) {
            if (!finalPublish) checkNotClosed()
            if (pendingCount_.get() == 0) return CompletableFuture.completedFuture(null)
            inFlight_.add(placeholder)
        }
        placeholder.whenComplete { _, _ -> synchronized(eventLock_) { inFlight_.remove(placeholder) } }
        try {
            flushInternal().whenComplete { _, ex ->
                if (ex != null) placeholder.completeExceptionally(ex) else placeholder.complete(null)
            }
            return placeholder.thenApply { it }
        } catch (e: Throwable) {
            placeholder.completeExceptionally(e)
            throw e
        }
    }

    private fun flushInternal(): CompletableFuture<Void> {
        if (pendingCount_.get() <= 0) {
            return CompletableFuture.completedFuture(null)
        }

        // Hashed before the queues are drained, so a hashing failure cannot drop queued events.
        val unitList = units.map { (type, uid) ->
            com.absmartly.sdk.Unit(type, String(getUnitHash(type, uid), Charsets.US_ASCII))
        }

        val exposureList: List<Exposure>
        val goalList: List<GoalAchievement>
        val deferred: DeferredEvents
        val refreshAttributes: Boolean
        synchronized(eventLock_) {
            if (pendingCount_.get() == 0) return CompletableFuture.completedFuture(null)
            exposureList = exposures_
            goalList = achievements_
            deferred = deferred_
            refreshAttributes = hasNewEvents
            hasNewEvents = false
            deferred_ = DeferredEvents()
            exposures_ = mutableListOf()
            achievements_ = mutableListOf()
            pendingCount_.set(0)
        }

        val attrList = synchronized(attributes_) {
            if (wireAttributes.isEmpty()) null else {
                if (batchSerializer != null && (activeAttributes != null || refreshAttributes)) {
                    wireAttributes.replaceAll(batchSerializer::nextFlush)
                }
                wireAttributes.toList().also { activeAttributes = it }
            }
        }

        // sdk_name and sdk_version only; application and environment are evaluation-only, as the collector attaches
        // them server-side. The collector only applies attributes with setAt <= an event's time, so these carry the
        // earliest event in the batch, and are left out when the user set the same name so theirs is kept.
        val publishedAt = System.currentTimeMillis()
        val publishedAttributes = if (!includeSystemAttributes) attrList else {
            val userNames = attrList?.mapTo(HashSet()) { it.name } ?: emptySet()
            val stamp = minOf(
                publishedAt,
                exposureList.minOfOrNull { it.exposedAt } ?: publishedAt,
                goalList.minOfOrNull { it.achievedAt } ?: publishedAt,
                deferred.exposures.minOfOrNull { it.exposedAt } ?: publishedAt,
                deferred.goals.minOfOrNull { it.achievedAt } ?: publishedAt
            )
            buildList {
                fun addSystem(name: String, value: Any?) {
                    if (value != null && name !in userNames) add(Attribute(name, value, stamp))
                }
                addSystem("sdk_name", SdkVersion.NAME)
                addSystem("sdk_version", SdkVersion.VERSION)
                addAll(attrList ?: emptyList())
            }
        }

        val event = PublishEvent(
            hashed = true,
            publishedAt = publishedAt,
            units = unitList,
            exposures = exposureList.ifEmpty { null },
            goals = goalList.ifEmpty { null },
            attributes = publishedAttributes
        )

        fun restore(pending: DeferredEvents, retry: DeferredEvents = DeferredEvents()) {
            synchronized(eventLock_) {
                exposures_.addAll(0, pending.exposures)
                achievements_.addAll(0, pending.goals)
                deferred_ = DeferredEvents(retry.exposures + deferred_.exposures, retry.goals + deferred_.goals)
                pendingCount_.addAndGet(pending.size + retry.size)
            }
        }

        if (eventHandler is DefaultContextPublisher) {
            val notifications = if (eventLogger != null) ArrayDeque<PublishEvent>() else null
            val snapshots = notifications?.let { IdentityHashMap<Any, Any>() }
            var accepted = false
            val batches = PublishBatches(
                event, deferred, eventHandler, checkNotNull(publishExecutor), notifications != null
            ) { batch, notification ->
                accepted = true
                if (snapshots != null) batchSerializer?.prepareNotification(batch, notification, snapshots)
                notifications?.addLast(notification)
                batchSerializer?.releaseGoals(batch)
            }
            return batches.publish().whenComplete { _, error ->
                if (error != null) {
                    if (!accepted && attrList != null && batchSerializer != null) {
                        synchronized(attributes_) {
                            if (activeAttributes === attrList) activeAttributes = null
                        }
                    }
                    restore(batches.pending(), batches.retry())
                }
                try {
                    snapshots?.clear()
                    while (!notifications.isNullOrEmpty()) {
                        logEvent(ContextEventLogger.EventType.Publish, notifications.removeFirst())
                    }
                } finally {
                    if (error != null) logEvent(ContextEventLogger.EventType.Error, error)
                }
            }
        }

        val future: CompletableFuture<Void> = try {
            if (eventHandler == null) CompletableFuture.completedFuture(null)
            else checkNotNull(eventHandler.publish(this, event))
        } catch (error: Exception) {
            CompletableFuture<Void>().also { it.completeExceptionally(error) }
        }
        return future.whenComplete { _, error ->
            if (error != null) {
                restore(DeferredEvents(exposureList, goalList))
                logEvent(ContextEventLogger.EventType.Error, error)
            } else logEvent(ContextEventLogger.EventType.Publish, event)
        }
    }

    private fun notification(batch: PublishEvent): PublishEvent {
        val copies = IdentityHashMap<Any, Any>()
        fun copy(input: Any?): Any? {
            val value = input ?: return null
            copies[value]?.let { return it }
            return when (value) {
                is Map<*, *> -> linkedMapOf<Any?, Any?>().also { result ->
                    copies[value] = result
                    value.forEach { (key, item) -> result[key] = copy(item) }
                }
                is Collection<*> -> {
                    val result = when (value) {
                        is Set<*> -> linkedSetOf<Any?>()
                        is java.util.LinkedList<*> -> java.util.LinkedList<Any?>()
                        else -> arrayListOf<Any?>()
                    }
                    copies[value] = result
                    value.mapTo(result) { copy(it) }
                }
                is Array<*> -> {
                    var result = java.lang.reflect.Array.newInstance(value.javaClass.componentType, value.size) as Array<*>
                    copies[value] = result
                    for (i in value.indices) {
                        val item = copy(value[i])
                        if (item != null && !result.javaClass.componentType.isInstance(item)) {
                            result = Array<Any?>(value.size) { if (it < i) result[it] else null }
                            copies[value] = result
                        }
                        java.lang.reflect.Array.set(result, i, item)
                    }
                    result
                }
                is java.util.Date -> value.clone()
                is java.util.Calendar -> value.clone()
                is com.fasterxml.jackson.databind.JsonNode -> value.deepCopy<com.fasterxml.jackson.databind.JsonNode>()
                is ByteArray -> value.clone()
                is ShortArray -> value.clone()
                is IntArray -> value.clone()
                is LongArray -> value.clone()
                is FloatArray -> value.clone()
                is DoubleArray -> value.clone()
                is CharArray -> value.clone()
                is BooleanArray -> value.clone()
                else -> value
            }
        }
        batch.units = batch.units?.map { Unit(it.type, it.uid) }
        batch.attributes = batch.attributes?.map { Attribute(it.name, copy(it.value), it.setAt) }
        batch.goals = batch.goals?.map { goal ->
            GoalAchievement(goal.name, goal.achievedAt, goal.properties?.mapValues { copy(it.value) })
        }
        return batch
    }

    private fun getUnitHash(unitType: String, uid: Any): ByteArray {
        return hashedUnits_.computeIfAbsent(unitType) {
            Hashing.hashUnit(uid)
        }
    }

    private fun getVariantAssigner(unitType: String, unitHash: ByteArray): VariantAssigner {
        return assigners_.computeIfAbsent(unitType) {
            VariantAssigner(unitHash)
        }
    }

    private fun buildAttributesMap(): Map<String, Any?> {
        val result = mutableMapOf<String, Any?>()
        synchronized(attributes_) {
            for (attr in attributes_) {
                result[attr.name] = attr.value
            }
        }
        return result
    }

    // Variables for audiences and rule conditions. System values go first, so a user attribute of the same name wins.
    // Built once per attribute sequence; the result is shared, so it must not be modified.
    internal fun buildEvaluationAttributesMap(): Map<String, Any?> {
        val seq = attrsSeq_.get()
        evaluationAttrs_?.let { if (it.first == seq) return it.second }
        val result = mutableMapOf<String, Any?>()
        putIfNotEmpty(result, "application", applicationName)
        putIfNotEmpty(result, "environment", environmentName)
        synchronized(attributes_) {
            for (attr in attributes_) {
                result[attr.name] = attr.value
            }
        }
        evaluationAttrs_ = seq to result
        return result
    }

    private fun putIfNotEmpty(map: MutableMap<String, Any?>, key: String, value: String?) {
        if (!value.isNullOrEmpty()) {
            map[key] = value
        }
    }

    private fun logEvent(type: ContextEventLogger.EventType, data: Any?) {
        try {
            val logger = eventLogger ?: return
            val payload = if (type == ContextEventLogger.EventType.Publish && data is PublishEvent &&
                eventHandler is DefaultContextPublisher) {
                notification(data)
            } else data
            logger.handleEvent(this, type, payload)
        } catch (_: Exception) {
        }
    }

    private fun checkReady(expectNotClosed: Boolean) {
        if (!ready_) throw IllegalStateException("ABsmartly Context is not yet ready.")
        if (expectNotClosed) checkNotClosed()
    }

    private fun checkNotClosed() {
        if (closed_.get()) throw IllegalStateException("ABsmartly Context is finalized.")
        if (closing_.get()) throw IllegalStateException("ABsmartly Context is finalizing.")
    }
}
