// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent.pubsub

import app.accrescent.server.core.Error
import app.accrescent.server.core.ThrowableError
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.runOnVirtualThread
import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import arrow.core.Either
import arrow.core.None
import arrow.core.Option
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.right
import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.InstantiatingGrpcChannelProvider
import com.google.cloud.pubsub.v1.Subscriber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * Receiver and processor for Google Cloud Storage upload events delivered via
 * [Pub/Sub notifications](https://docs.cloud.google.com/storage/docs/pubsub-notifications).
 *
 * `OBJECT_FINALIZE` notifications containing the
 * [attributes](https://docs.cloud.google.com/storage/docs/pubsub-notifications#attributes) required
 * for processing will be processed. All other messages will be acknowledged with a warning since
 * they can never be processed and should never be received in a correct infrastructure setup.
 *
 * Authentication to Google Cloud occurs via
 * [application default credentials](https://docs.cloud.google.com/docs/authentication/application-default-credentials)
 * unless connecting to an emulator.
 */
class PubSubUploadEventProcessor private constructor(
    uploadEventProcessor: UploadEventProcessor,
    appDraftIconUploadSubscription: String,
    emulatorEndpoint: Option<String>,
) {
    companion object {
        private val logger = LoggerFactory.getLogger(PubSubUploadEventProcessor::class.java)

        /**
         * Starts the processor, suspending until the subscriber is running.
         *
         * @param uploadEventProcessor the processor to deliver valid upload events to.
         * @param appDraftIconUploadSubscription the resource name of the subscription receiving
         * upload notifications from the app draft icon upload bucket, of the form
         * `projects/<project>/subscriptions/<subscription>`.
         * @param emulatorEndpoint the `host:port` endpoint of the
         * [Pub/Sub emulator](https://docs.cloud.google.com/pubsub/docs/emulator) to connect to
         * instead of Google Cloud, or [None] to connect to Google Cloud.
         * @return the running processor, or [PubSubSubscriberStartError] if the subscriber failed
         * to start.
         */
        suspend fun start(
            uploadEventProcessor: UploadEventProcessor,
            appDraftIconUploadSubscription: String,
            emulatorEndpoint: Option<String> = None,
        ): Either<PubSubSubscriberStartError, PubSubUploadEventProcessor> {
            val processor = PubSubUploadEventProcessor(
                uploadEventProcessor,
                appDraftIconUploadSubscription,
                emulatorEndpoint,
            )

            return try {
                runOnVirtualThread {
                    processor.appDraftIconUploadSubscriber.startAsync().awaitRunning()
                }
                processor.right()
            } catch (e: IllegalStateException) {
                processor.scope.cancel()
                PubSubSubscriberStartError().causedBy(ThrowableError(e)).left()
            } catch (e: CancellationException) {
                // The subscriber may be running even though the caller was canceled, so stop it to
                // prevent leaking it.
                withContext(NonCancellable) { processor.stop() }.getOrElse {
                    logger.warn("Failed to stop Pub/Sub subscriber after canceled start: {}", it)
                }
                throw e
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob())
    private val appDraftIconUploadSubscriber = Subscriber
        .newBuilder(
            appDraftIconUploadSubscription,
            AppDraftIconUploadMessageReceiver(uploadEventProcessor, scope),
        )
        // Connect without TLS or credentials when connecting to an emulator
        .apply {
            emulatorEndpoint.onSome { endpoint ->
                setChannelProvider(
                    InstantiatingGrpcChannelProvider.newBuilder()
                        .setEndpoint(endpoint)
                        .setChannelConfigurator { it.usePlaintext() }
                        .build()
                )
                setCredentialsProvider(NoCredentialsProvider.create())
            }
        }
        .build()

    /**
     * Stops the processor, suspending until the subscriber has terminated.
     *
     * Messages currently being processed are negatively acknowledged.
     *
     * @return [PubSubSubscriberStopError] if the subscriber failed.
     */
    suspend fun stop(): Either<PubSubSubscriberStopError, Unit> {
        scope.cancel()
        return runOnVirtualThread {
            try {
                appDraftIconUploadSubscriber.stopAsync().awaitTerminated().right()
            } catch (e: IllegalStateException) {
                PubSubSubscriberStopError().causedBy(ThrowableError(e)).left()
            }
        }
    }
}

/**
 * An error which can occur while starting a [PubSubUploadEventProcessor].
 */
class PubSubSubscriberStartError : Error() {
    override val message = "starting Pub/Sub subscriber failed"
}

/**
 * An error which can occur while stopping a [PubSubUploadEventProcessor].
 */
class PubSubSubscriberStopError : Error() {
    override val message = "stopping Pub/Sub subscriber failed"
}
