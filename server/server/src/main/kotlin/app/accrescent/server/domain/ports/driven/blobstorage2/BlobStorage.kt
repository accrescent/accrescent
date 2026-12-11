// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driven.blobstorage2

import app.accrescent.server.core.Error
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.uri.HttpUri
import arrow.core.Either
import arrow.core.None
import arrow.core.Option
import java.nio.file.Path

/**
 * A storage service for blobs of arbitrary binary data.
 *
 * Implementations support objects stored in exactly one service, [service], and reject operations
 * on objects in other services with [BlobStorageError.UnsupportedService].
 */
interface BlobStorage {
    /**
     * The service this blob storage stores objects in.
     */
    val service: BlobService

    /**
     * Signs an upload URI for a given object.
     *
     * Uploads must occur with an HTTP PUT and include all of the returned headers in the request.
     * They are rejected with an HTTP client error status code if any of the following are true:
     *
     * - the URI has expired
     * - the object uploaded is larger than [maxSizeBytes]
     * - an object was already uploaded to the URI
     *
     * @param location the location of the object to sign a URI for.
     * @param maxSizeBytes the maximum size in bytes of the object to permit uploading.
     * @param lifetime the lifetime of the URI.
     * @return the signed upload URI.
     */
    suspend fun signUploadUri(
        location: BlobLocation,
        maxSizeBytes: NonNegativeLong,
        lifetime: UriLifetime = UriLifetime.DEFAULT,
    ): BlobStorageResult<SignedUploadUri>

    /**
     * Signs a download URI for a given object.
     *
     * Downloads must occur with an HTTP GET request. Requests are rejected with an HTTP client
     * error status code if the URI has expired.
     *
     * @param location the location of the object to sign a URI for.
     * @param lifetime the lifetime of the URI.
     * @return the signed download URI.
     */
    suspend fun signDownloadUri(
        location: BlobLocation,
        lifetime: UriLifetime = UriLifetime.DEFAULT,
    ): BlobStorageResult<HttpUri>

    /**
     * Downloads a specific version of an object to a file.
     *
     * The contents of [destination] are unspecified if it is not an existing, empty file or if the
     * download fails.
     *
     * @param version the version of the object to download.
     * @param destination the path to download the object to.
     * @return [BlobStorageError.NotFound] if the requested object version does not exist.
     */
    suspend fun download(version: BlobVersion, destination: Path): BlobStorageResult<Unit>

    /**
     * Copies a specific object version to another location.
     *
     * Copies are atomic and replace any existing object at the destination, so they can safely be
     * repeated.
     *
     * @param source the version of the object to copy.
     * @param destination the location to copy the object to.
     * @return the object version of the new copy, or [BlobStorageError.NotFound] if [source] does
     * not exist.
     */
    suspend fun copy(source: BlobVersion, destination: BlobLocation): BlobStorageResult<BlobVersion>

    /**
     * Deletes a specific object version.
     *
     * @param version the object version to delete.
     * @return [BlobStorageError.NotFound] if the requested object version does not exist.
     */
    suspend fun delete(version: BlobVersion): BlobStorageResult<Unit>

    /**
     * Checks whether an object exists.
     *
     * @param location the location of the object to check.
     * @return whether an object exists at [location].
     */
    suspend fun exists(location: BlobLocation): BlobStorageResult<Boolean>

    /**
     * Lists the objects in a bucket.
     *
     * @param bucketName the name of the bucket in [service] to list the objects of.
     * @param pageToken the [BlobListPage.nextPageToken] of the previous page, or [None] to list the
     * first page.
     * @return the next page of objects in the bucket.
     */
    suspend fun list(bucketName: String, pageToken: Option<String>): BlobStorageResult<BlobListPage>
}

/**
 * A signed upload URI.
 *
 * @property uri the URI to upload the object to via an HTTP PUT request.
 * @property headers the HTTP headers which must be sent in the request for it to be accepted.
 */
data class SignedUploadUri(val uri: HttpUri, val headers: Map<String, String>)

/**
 * A page of objects in a bucket.
 *
 * @property versions the live versions of the objects in the page.
 * @property nextPageToken the token to list the next page with, or [None] if this is the last page.
 */
data class BlobListPage(val versions: List<BlobVersion>, val nextPageToken: Option<String>)

/**
 * A specialized [Either] type for [BlobStorage] operations.
 */
typealias BlobStorageResult<T> = Either<BlobStorageError, T>

/**
 * An error which can occur when interacting with a [BlobStorage].
 */
sealed class BlobStorageError : Error() {
    /**
     * The requested object or object version doesn't exist.
     */
    class NotFound : BlobStorageError() {
        override val message = "blob not found"
    }

    /**
     * The blob storage is temporarily unable to complete the operation.
     */
    class Unavailable : BlobStorageError() {
        override val message = "blob storage unavailable"
    }

    /**
     * The blob storage implementation doesn't support the service required to complete the request.
     *
     * @param service the service required to complete the request.
     */
    class UnsupportedService(service: BlobService) : BlobStorageError() {
        override val message = "unsupported blob service $service"
    }

    /**
     * An unknown error occurred.
     */
    class Unknown : BlobStorageError() {
        override val message = "unknown error"
    }
}
