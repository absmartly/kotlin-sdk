package com.absmartly.sdk

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class DefaultContextPublisher(internal val client: Client) : ContextPublisher {
    internal fun publishBatch(event: PublishEvent, singleton: Boolean, checkEnvelope: Boolean, executor: Executor): CompletableFuture<Void> =
        client.publishBatch(event, if (singleton) MAX_PUBLISH_BYTES else 9 * 1024 * 1024, checkEnvelope, executor)

    override fun publish(context: Context, event: PublishEvent): CompletableFuture<Void> {
        return client.publish(event)
    }
}
