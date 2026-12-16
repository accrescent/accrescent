// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent

import app.accrescent.server.adapters.driven.blobstorage2.LocalBlobStorage
import app.accrescent.server.adapters.driven.randomsource.DeterministicRandomSource
import app.accrescent.server.adapters.driven.timestampsource.FixedTimestampSource
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driving.uploadevent.ProcessAppDraftIconUploadError
import app.accrescent.server.domain.ports.driving.uploadevent.ServerError
import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import app.accrescent.server.httpPut
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

class LocalUploadEventProcessorTest {
    @Test
    suspend fun `delivers upload to app draft icon upload bucket as app draft icon upload`() {
        val receiver = RecordingUploadEventProcessor()
        withProcessor(receiver) { blobStorage, dispatcher ->
            upload(blobStorage, ICON_UPLOAD_LOCATION)
            dispatcher.scheduler.runCurrent()

            val delivered = receiver.appDraftIconUploads.single()
            assertEquals(ICON_UPLOAD_LOCATION, delivered.location)
        }
    }

    @Test
    suspend fun `does not deliver upload to other bucket`() {
        val receiver = RecordingUploadEventProcessor()
        withProcessor(receiver) { blobStorage, dispatcher ->
            upload(blobStorage, BlobLocation(BlobService.LOCAL, "other-bucket", "object"))
            dispatcher.scheduler.runCurrent()

            assertTrue(receiver.appDraftIconUploads.isEmpty())
        }
    }

    @Test
    suspend fun `redelivers upload whose delivery failed after retry delay`() {
        val receiver = RecordingUploadEventProcessor(failFirstDelivery = true)
        withProcessor(receiver) { blobStorage, dispatcher ->
            upload(blobStorage, ICON_UPLOAD_LOCATION)
            dispatcher.scheduler.runCurrent()
            val delivered = receiver.appDraftIconUploads.single()

            dispatcher.scheduler.advanceTimeBy(RETRY_DELAY)
            dispatcher.scheduler.runCurrent()

            assertEquals(listOf(delivered, delivered), receiver.appDraftIconUploads)
        }
    }

    private companion object {
        private const val ICON_UPLOAD_BUCKET_NAME = "icon-uploads"
        private val ICON_UPLOAD_LOCATION =
            BlobLocation(BlobService.LOCAL, ICON_UPLOAD_BUCKET_NAME, "object")
        private val MAX_SIZE_BYTES = NonNegativeLong.new(100).unwrap()
        private val CONTENTS = Bytes("contents".encodeToByteArray())
        private val RETRY_DELAY = 1.seconds

        /**
         * Runs a lambda with a new, temporary [LocalUploadEventProcessor].
         *
         * The processor is stopped once [block] returns.
         *
         * @param processor the upload event processor to process events with.
         * @param block the lambda to run with a new, temporary [LocalUploadEventProcessor].
         */
        private suspend fun withProcessor(
            processor: UploadEventProcessor,
            block: suspend (LocalBlobStorage, TestDispatcher) -> Unit,
        ) {
            LocalBlobStorage.start(DeterministicRandomSource(), FixedTimestampSource())
                .unwrap()
                .use { blobStorage ->
                    val dispatcher = StandardTestDispatcher()
                    val processor = LocalUploadEventProcessor.start(
                        dispatcher,
                        blobStorage,
                        processor,
                        ICON_UPLOAD_BUCKET_NAME,
                        RETRY_DELAY,
                    )

                    coroutineScope {
                        try {
                            block(blobStorage, dispatcher)
                        } finally {
                            val stopping =
                                launch(start = CoroutineStart.UNDISPATCHED) { processor.stop() }
                            dispatcher.scheduler.runCurrent()
                            stopping.join()
                        }
                    }
                }
        }

        private suspend fun upload(blobStorage: LocalBlobStorage, location: BlobLocation) {
            (val uri, val headers) = blobStorage.signUploadUri(location, MAX_SIZE_BYTES).unwrap()
            httpPut(uri, CONTENTS, headers)
        }
    }
}

/**
 * An [UploadEventProcessor] which records the events it receives.
 *
 * Receiving an event succeeds, except for the first event received if [failFirstDelivery] is true.
 *
 * @param failFirstDelivery whether the first event received fails.
 */
private class RecordingUploadEventProcessor(
    failFirstDelivery: Boolean = false,
) : UploadEventProcessor {
    private val failNextDelivery = AtomicBoolean(failFirstDelivery)
    private val appDraftIconUploadQueue = ConcurrentLinkedQueue<BlobVersion>()

    /**
     * The object versions of the app draft icon upload events received, in the order they were
     * received.
     */
    val appDraftIconUploads: List<BlobVersion>
        get() = appDraftIconUploadQueue.toList()

    override suspend fun processAppDraftIconUpload(
        version: BlobVersion,
    ): Either<ProcessAppDraftIconUploadError, Unit> {
        appDraftIconUploadQueue.add(version)

        return if (failNextDelivery.getAndSet(false)) {
            ServerError.ServiceUnavailableError().left()
        } else {
            Unit.right()
        }
    }
}
