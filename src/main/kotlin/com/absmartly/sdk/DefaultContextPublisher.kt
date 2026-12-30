package com.absmartly.sdk

import java.util.concurrent.CompletableFuture

class DefaultContextPublisher(private val client: Client) : ContextPublisher {
    internal fun publishBatch(event: PublishEvent, singleton: Boolean): CompletableFuture<Void> =
        client.publishBatch(event, (if (singleton) 10 else 9) * 1024 * 1024)

    override fun publish(context: Context, event: PublishEvent): CompletableFuture<Void> {
        return client.publish(event)
    }
}
