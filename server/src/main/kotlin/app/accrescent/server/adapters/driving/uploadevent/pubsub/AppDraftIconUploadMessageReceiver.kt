// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent.pubsub

import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import arrow.core.Either
import com.google.cloud.pubsub.v1.AckReplyConsumer
import com.google.cloud.pubsub.v1.MessageReceiver
import com.google.pubsub.v1.PubsubMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Receiver for app draft icon upload Pub/Sub notifications.
 *
 * When this class receives a message, it is processed in a new coroutine in [scope]. Malformed
 * messages (which can never be processed) and successfully processed messages are acknowledged,
 * while all other messages are negatively acknowledged.
 *
 * @param uploadEventProcessor the event processor to deliver valid upload events to.
 * @param scope the coroutine scope to process messages in.
 */
class AppDraftIconUploadMessageReceiver(
    private val uploadEventProcessor: UploadEventProcessor,
    private val scope: CoroutineScope,
) : MessageReceiver {
    companion object {
        private val logger = LoggerFactory.getLogger(AppDraftIconUploadMessageReceiver::class.java)
    }

    override fun receiveMessage(message: PubsubMessage, consumer: AckReplyConsumer) {
        val shouldAck = AtomicBoolean(false)
        scope
            .launch { shouldAck.set(processMessage(message)) }
            .invokeOnCompletion {
                if (shouldAck.get()) {
                    consumer.ack()
                } else {
                    consumer.nack()
                }
            }
    }

    /**
     * Processes an app draft icon upload notification.
     *
     * @return whether the message should be acknowledged, i.e., whether it was either successfully
     * processed or can never be processed.
     */
    private suspend fun processMessage(message: PubsubMessage): Boolean {
        return when (val result = parseObjectFinalizeNotification(message)) {
            is Either.Left -> {
                logger.warn(
                    "Received invalid app draft icon upload message. Check your Pub/Sub " +
                            "configuration. Acknowledging the message which failed parsing with " +
                            "the following error: {}",
                    result.value,
                )
                true
            }

            is Either.Right -> uploadEventProcessor.processAppDraftIconUpload(result.value).fold(
                {
                    logger.warn("Failed to process app draft icon upload event: {}. Retrying", it)
                    false
                },
                { true },
            )
        }
    }
}
