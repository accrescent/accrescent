// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.uploadevent

import app.accrescent.server.core.causedBy
import app.accrescent.server.domain.appstore.AppIconParseError
import app.accrescent.server.domain.file.TempFileError
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageError
import app.accrescent.server.domain.ports.driven.datastore2.DataStoreError
import app.accrescent.server.domain.ports.driving.uploadevent.ServerError

/**
 * Converts an [AppIconParseError.Io] into its corresponding [ServerError].
 *
 * @param error the icon I/O error to convert.
 * @return the corresponding server error, caused by [error].
 */
fun toServerError(error: AppIconParseError.Io): ServerError {
    return ServerError.InternalServerError().causedBy(error)
}

/**
 * Converts a [BlobStorageError] into its corresponding [ServerError].
 *
 * @param error the blob storage error to convert.
 * @return the corresponding server error, caused by [error].
 */
fun toServerError(error: BlobStorageError): ServerError {
    val serverError = when (error) {
        is BlobStorageError.NotFound,
        is BlobStorageError.UnsupportedService,
        is BlobStorageError.Unknown -> ServerError.InternalServerError()

        is BlobStorageError.Unavailable -> ServerError.ServiceUnavailableError()
    }

    return serverError.causedBy(error)
}

/**
 * Converts a [DataStoreError] into its corresponding [ServerError].
 *
 * @param error the data store error to convert.
 * @return the corresponding server error, caused by [error].
 */
fun toServerError(error: DataStoreError): ServerError {
    val serverError = when (error) {
        is DataStoreError.ConsistencyViolation,
        is DataStoreError.EntityNotFound,
        is DataStoreError.IllegalState,
        is DataStoreError.Unknown -> ServerError.InternalServerError()

        is DataStoreError.SerializationFailure -> ServerError.ServiceUnavailableError()
    }

    return serverError.causedBy(error)
}

/**
 * Converts a [TempFileError] into its corresponding [ServerError].
 *
 * @param error the temporary file error to convert.
 * @return the corresponding server error, caused by [error].
 */
fun toServerError(error: TempFileError): ServerError {
    return ServerError.InternalServerError().causedBy(error)
}
