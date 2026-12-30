package com.absmartly.sdk

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

class DefaultContextPublisher(internal val client: Client) : ContextPublisher {
    internal fun publishBatch(
        event: PublishEvent, singleton: Boolean, checkEnvelope: Boolean, executor: Executor, notify: Boolean
    ): CompletableFuture<PublishEvent> =
        client.publishBatch(event, if (singleton) MAX_PUBLISH_BYTES else 9 * 1024 * 1024, checkEnvelope, executor, notify)

    override fun publish(context: Context, event: PublishEvent): CompletableFuture<Void> {
        return client.publish(event)
    }
}
