// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.uploadevent

import app.accrescent.server.adapters.driven.blobstorage2.LocalBlobStorage
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import kotlin.time.Duration

/**
 * Receiver and processor for [LocalBlobStorage] upload events delivered in memory.
 *
 * This processor is intended for only development and testing. Events whose delivery fails are
 * continuously redelivered after a delay until either delivery succeeds or this processor is
 * stopped.
 */
class LocalUploadEventProcessor private constructor(
    dispatcher: CoroutineDispatcher,
    private val uploadEventProcessor: UploadEventProcessor,
    private val retryDelay: Duration,
) {
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + dispatcher)

    /**
     * Stops processing upload events.
     *
     * All event processing in progress is canceled, and this function suspends until all jobs have
     * terminated. Events published after stopping are not processed.
     */
    suspend fun stop() {
        job.cancelAndJoin()
    }

    private suspend fun processAppDraftIconUpload(version: BlobVersion) {
        while (true) {
            uploadEventProcessor.processAppDraftIconUpload(version).fold(
                { logger.warn("Failed to process app draft icon upload event, retrying: {}", it) },
                { return },
            )
            delay(retryDelay)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(LocalUploadEventProcessor::class.java)

        /**
         * Starts processing the upload events of a [LocalBlobStorage] in the background.
         *
         * @param dispatcher the dispatcher to deliver upload events on.
         * @param blobStorage the blob storage to deliver the upload events from.
         * @param uploadEventProcessor the processor to deliver upload events to.
         * @param appDraftIconUploadBucketName the name of the bucket clients upload app draft icons
         * to.
         * @param retryDelay the time to wait between failed attempts to process an event.
         * @return the running processor.
         */
        fun start(
            dispatcher: CoroutineDispatcher,
            blobStorage: LocalBlobStorage,
            uploadEventProcessor: UploadEventProcessor,
            appDraftIconUploadBucketName: String,
            retryDelay: Duration,
        ): LocalUploadEventProcessor {
            val processor = LocalUploadEventProcessor(dispatcher, uploadEventProcessor, retryDelay)
            processor.scope.launch {
                for (version in blobStorage.uploadEvents) {
                    if (version.location.bucketName == appDraftIconUploadBucketName) {
                        launch { processor.processAppDraftIconUpload(version) }
                    }
                }
            }

            return processor
        }
    }
}
