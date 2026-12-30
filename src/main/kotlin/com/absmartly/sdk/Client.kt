package com.absmartly.sdk

import java.io.Closeable
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool

class Client private constructor(config: ClientConfig, private val httpClient: HTTPClient) : Closeable {

    companion object {
        // Trimmed, then sent only as 1 to 18 ASCII digits, like the Java SDK; anything else is "0".
        internal fun applicationVersionHeader(version: String): String =
            version.trim().takeIf { it.isNotEmpty() && it.length <= 18 && it.all { c -> c in '0'..'9' } } ?: "0"
        @JvmStatic
        fun create(config: ClientConfig): Client {
            val httpClient = DefaultHTTPClient.create()
            try {
                return Client(config, httpClient)
            } catch (e: Throwable) {
                httpClient.close()
                throw e
            }
        }

        @JvmStatic
        fun create(config: ClientConfig, httpClient: HTTPClient): Client {
            return Client(config, httpClient)
        }
    }

    private val url: String
    private val query: Map<String, String>
    private val headers: Map<String, String>
    internal val executor: Executor
    private var deserializer: ContextDataDeserializer
    internal val serializer: ContextEventSerializer

    // The configured application and environment names, made available to audiences and rule conditions.
    val application: String
    val environment: String
    val applicationVersion: String
    val agentVersion: String get() = SdkVersion.VERSION
    val agent: String get() = SdkVersion.AGENT

    init {
        val endpoint = config.endpoint
        require(!endpoint.isNullOrEmpty()) { "Missing Endpoint configuration" }

        if (!endpoint.startsWith("https://")) {
            if (endpoint.startsWith("http://")) {
                System.err.println(
                    "WARNING: ABSmartly SDK endpoint is not using HTTPS. API keys will be transmitted in plaintext: $endpoint"
                )
            } else {
                throw IllegalArgumentException("Endpoint must use http:// or https:// protocol: $endpoint")
            }
        }

        val apiKey = config.apiKey
        require(!apiKey.isNullOrEmpty()) { "Missing APIKey configuration" }

        val application = config.application
        require(!application.isNullOrEmpty()) { "Missing Application configuration" }

        val environment = config.environment
        require(!environment.isNullOrEmpty()) { "Missing Environment configuration" }

        this.application = application
        this.environment = environment
        this.applicationVersion = config.applicationVersion ?: "0"

        url = "$endpoint/context"
        executor = config.executor ?: ForkJoinPool.commonPool()
        deserializer = config.deserializer ?: DefaultContextDataDeserializer()
        serializer = config.serializer ?: DefaultContextEventSerializer()

        headers = mapOf(
            "X-API-Key" to apiKey,
            "X-Application" to application,
            "X-Environment" to environment,
            // The collector parses this header as a whole number and rejects anything else, so a version such as
            // "2.4.1" is sent as "0"; the full version is still available as Client.applicationVersion.
            "X-Application-Version" to applicationVersionHeader(applicationVersion),
            "X-Agent" to SdkVersion.AGENT
        )

        query = mapOf(
            "application" to application,
            "environment" to environment
        )
    }

    fun getContextData(): CompletableFuture<ContextData> {
        return httpClient.get(url, query, headers).thenApply { response ->
            val code = response.statusCode
            if (code / 100 != 2) {
                throw Exception("HTTP $code: ${response.statusMessage} - ${String(response.content ?: ByteArray(0))}")
            }
            val content = response.content
            if (content.isEmpty()) {
                throw IllegalStateException("Empty response body from context data endpoint")
            }
            deserializer.deserialize(content, 0, content.size)
                ?: throw IllegalStateException("Failed to deserialize context data")
        }
    }

    fun publish(event: PublishEvent): CompletableFuture<Void> = publishBatch(event, null).thenAccept { }

    internal fun publishBatch(
        event: PublishEvent,
        limit: Int?,
        checkEnvelope: Boolean = false,
        executor: Executor = this.executor,
        notify: Boolean = false
    ): CompletableFuture<PublishEvent> {
        return CompletableFuture.supplyAsync({
            val content = if (limit != null && serializer is DefaultContextEventSerializer) {
                if (checkEnvelope) serializer.checkEnvelope(event)
                serializer.serializeBatch(event, limit)
            } else {
                serializer.serialize(event) ?: throw IllegalStateException("Failed to serialize publish event")
            }
            if (limit != null && content.size > limit) throw PublishSizeLimit()
            val notification = if (notify && serializer is DefaultContextEventSerializer) {
                serializer.notification(event, content)
            } else event
            content to notification
        }, executor).thenCompose { (content, notification) ->
            httpClient.put(url, null, headers, content).thenApply { response ->
                val code = response.statusCode
                if (code / 100 != 2) {
                    val message = "HTTP $code: ${response.statusMessage} - ${String(response.content)}"
                    if (limit != null && code == 413) throw PublishRejected(message)
                    throw Exception(message)
                }
                notification
            }
        }
    }

    override fun close() {
        httpClient.close()
    }
}
