// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent.pubsub

import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driving.uploadevent.ProcessAppDraftIconUploadError
import app.accrescent.server.domain.ports.driving.uploadevent.ServerError
import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import com.google.cloud.pubsub.v1.AckReplyConsumer
import com.google.pubsub.v1.PubsubMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AppDraftIconUploadMessageReceiverTest {
    @Test
    suspend fun `acks message whose processing succeeds`() {
        val processor = StubUploadEventProcessor { Unit.right() }
        val receiver = AppDraftIconUploadMessageReceiver(processor, CoroutineScope(SupervisorJob()))
        val consumer = RecordingAckReplyConsumer()

        receiver.receiveMessage(OBJECT_FINALIZE_NOTIFICATION, consumer)

        assertEquals(Reply.ACK, consumer.reply.await())
    }

    @Test
    suspend fun `acks malformed message without processing it`() {
        val processor = StubUploadEventProcessor { ServerError.InternalServerError().left() }
        val receiver = AppDraftIconUploadMessageReceiver(processor, CoroutineScope(SupervisorJob()))
        val consumer = RecordingAckReplyConsumer()

        receiver.receiveMessage(PubsubMessage.getDefaultInstance(), consumer)

        assertEquals(Reply.ACK, consumer.reply.await())
    }

    @Test
    suspend fun `nacks message whose processing fails`() {
        val processor = StubUploadEventProcessor { ServerError.InternalServerError().left() }
        val receiver = AppDraftIconUploadMessageReceiver(processor, CoroutineScope(SupervisorJob()))
        val consumer = RecordingAckReplyConsumer()

        receiver.receiveMessage(OBJECT_FINALIZE_NOTIFICATION, consumer)

        assertEquals(Reply.NACK, consumer.reply.await())
    }

    @Test
    suspend fun `nacks message whose processing throws`() {
        val processor = StubUploadEventProcessor { error("simulated unexpected exception") }
        val receiver = AppDraftIconUploadMessageReceiver(processor, CoroutineScope(SupervisorJob()))
        val consumer = RecordingAckReplyConsumer()

        receiver.receiveMessage(OBJECT_FINALIZE_NOTIFICATION, consumer)

        assertEquals(Reply.NACK, consumer.reply.await())
    }

    private companion object {
        /**
         * An `OBJECT_FINALIZE` notification as Cloud Storage sends it.
         *
         * Attributes are sourced from
         * https://docs.cloud.google.com/storage/docs/pubsub-notifications#attributes.
         */
        private val OBJECT_FINALIZE_NOTIFICATION = PubsubMessage.newBuilder()
            .putAttributes("bucketId", "foo")
            .putAttributes("eventType", "OBJECT_FINALIZE")
            .putAttributes("objectGeneration", "123456")
            .putAttributes("objectId", "bar")
            .build()
    }
}

private enum class Reply { ACK, NACK }

private class RecordingAckReplyConsumer : AckReplyConsumer {
    val reply = CompletableDeferred<Reply>()

    override fun ack() {
        reply.complete(Reply.ACK)
    }

    override fun nack() {
        reply.complete(Reply.NACK)
    }
}

private class StubUploadEventProcessor(
    private val process: suspend (BlobVersion) -> Either<ProcessAppDraftIconUploadError, Unit>,
) : UploadEventProcessor {
    override suspend fun processAppDraftIconUpload(version: BlobVersion) = process(version)
}
