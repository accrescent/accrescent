// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.uploadevent

import app.accrescent.server.core.bindMapLeft
import app.accrescent.server.domain.appstore.AppIcon
import app.accrescent.server.domain.appstore.AppIconParseError
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.file.TempFileFactory
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageError
import app.accrescent.server.domain.ports.driven.datastore2.AppDraftIconUploadResult
import app.accrescent.server.domain.ports.driven.datastore2.DataStore
import app.accrescent.server.domain.ports.driving.uploadevent.ProcessAppDraftIconUploadError
import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import arrow.core.Either
import arrow.core.None
import arrow.core.getOrElse
import arrow.core.raise.either
import arrow.core.some
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * Primary implementation of [UploadEventProcessor].
 *
 * @param dataStore the data store to use for data persistence.
 * @param blobStorage the blob storage uploaded objects are stored in.
 * @param tempFileFactory the factory for the temporary files uploaded objects are downloaded to.
 */
class UploadEventProcessorImpl(
    private val dataStore: DataStore,
    private val blobStorage: BlobStorage,
    private val tempFileFactory: TempFileFactory,
) : UploadEventProcessor {
    override suspend fun processAppDraftIconUpload(
        version: BlobVersion,
    ): Either<ProcessAppDraftIconUploadError, Unit> = either {
        val pendingUpload = dataStore.runInTransaction { tx ->
            tx
                .findPendingAppDraftIconUploadBySource(version.location)
                .bindMapLeft(::toServerError)
        }
            .bindMapLeft(::toServerError)
            .bind()
            // The event isn't an icon upload or the upload was already completed or replaced, so
            // there's nothing to do
            .getOrElse { return@either }

        // Download and validate the icon
        val parseResult = tempFileFactory
            .withTempFile { path ->
                blobStorage.download(version, path).bindMapLeft {
                    if (it is BlobStorageError.NotFound) {
                        logger.warn(
                            "Got app draft icon upload event for blob {}, but the blob doesn't " +
                                    "exist. Leaving its upload pending. Make sure the app draft " +
                                    "icon upload bucket retains objects long enough to process them.",
                            version,
                        )
                        return@withTempFile None
                    }
                    toServerError(it)
                }

                withContext(Dispatchers.Default) { AppIcon.parse(path) }.some()
            }
            .bindMapLeft(::toServerError)
            .getOrElse { return@either }

        // Copy the icon to its reserved location to prepare to commit it
        if (parseResult is Either.Right) {
            blobStorage.copy(version, pendingUpload.destination).bindMapLeft {
                if (it is BlobStorageError.NotFound) {
                    logger.warn(
                        "Uploaded app draft icon {} was deleted before it could be copied, so " +
                                "leaving its upload pending. Make sure the app draft icon upload " +
                                "bucket retains objects long enough to process them.",
                        version,
                    )
                    return@either
                }
                toServerError(it)
            }
        }

        val uploadResult = when (parseResult) {
            is Either.Left -> when (val error = parseResult.value) {
                is AppIconParseError.Io -> raise(toServerError(error))
                is AppIconParseError.InvalidPng -> AppDraftIconUploadResult.InvalidPng
                is AppIconParseError.InvalidDimensions ->
                    AppDraftIconUploadResult.InvalidImageDimensions
            }

            is Either.Right -> AppDraftIconUploadResult.Succeeded(parseResult.value.sha256)
        }
        dataStore
            .runInTransaction { tx ->
                tx
                    .completeAppDraftIconUpload(pendingUpload.id, uploadResult)
                    .bindMapLeft(::toServerError)
            }
            .bindMapLeft(::toServerError)
            .bind()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(UploadEventProcessorImpl::class.java)
    }
}
