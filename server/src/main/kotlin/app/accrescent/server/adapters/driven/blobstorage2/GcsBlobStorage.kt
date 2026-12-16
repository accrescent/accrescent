// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.blobstorage2

import app.accrescent.server.core.Error
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.ThrowableError
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.runOnVirtualThread
import app.accrescent.server.core.toEitherBind
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobListPage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageError
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageResult
import app.accrescent.server.domain.ports.driven.blobstorage2.SignedUploadUri
import app.accrescent.server.domain.ports.driven.blobstorage2.UriLifetime
import app.accrescent.server.domain.uri.HttpUri
import arrow.core.Either
import arrow.core.None
import arrow.core.Option
import arrow.core.Some
import arrow.core.left
import arrow.core.raise.Raise
import arrow.core.raise.context.bind
import arrow.core.raise.context.ensure
import arrow.core.raise.either
import arrow.core.right
import com.google.auth.ServiceAccountSigner
import com.google.auth.oauth2.ExternalAccountCredentials
import com.google.auth.oauth2.GoogleCredentials
import com.google.auth.oauth2.ImpersonatedCredentials
import com.google.cloud.BaseServiceException
import com.google.cloud.storage.Blob
import com.google.cloud.storage.BlobId
import com.google.cloud.storage.BlobInfo
import com.google.cloud.storage.HttpMethod
import com.google.cloud.storage.Storage
import com.google.cloud.storage.StorageOptions
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A [BlobStorage] backed by [Google Cloud Storage](https://docs.cloud.google.com/storage/docs).
 *
 * Authentication to Google Cloud occurs via
 * [application default credentials](https://docs.cloud.google.com/docs/authentication/application-default-credentials)
 * when [new] is called. The credentials must authenticate as a service account either directly or
 * via service account impersonation.
 */
class GcsBlobStorage private constructor(
    private val storage: Storage,
    private val signer: ServiceAccountSigner,
) : AutoCloseable, BlobStorage {
    override val service = BlobService.GCS

    override suspend fun signUploadUri(
        location: BlobLocation,
        maxSizeBytes: NonNegativeLong,
        lifetime: UriLifetime,
    ): BlobStorageResult<SignedUploadUri> = either {
        val blobId = toBlobId(location)
        val headers = mapOf(
            // Limit uploaded file size in bytes to maxSizeBytes. See
            // https://docs.cloud.google.com/storage/docs/xml-api/reference-headers#xgoogcontentlengthrange.
            "x-goog-content-length-range" to "0,${maxSizeBytes.value}",
            // Reject all uploads after the first. See
            // https://docs.cloud.google.com/storage/docs/xml-api/reference-headers#xgoogifgenerationmatch.
            "x-goog-if-generation-match" to "0",
        )

        val url = callStorage {
            signUrl(
                BlobInfo.newBuilder(blobId).build(),
                lifetime.seconds.toLong(),
                TimeUnit.SECONDS,
                Storage.SignUrlOption.httpMethod(HttpMethod.PUT),
                Storage.SignUrlOption.signWith(signer),
                // Use V4 signatures instead of the default V2 for better security
                Storage.SignUrlOption.withV4Signature(),
                Storage.SignUrlOption.withExtHeaders(headers),
            )
        }

        SignedUploadUri(toHttpUri(url), headers)
    }

    override suspend fun signDownloadUri(
        location: BlobLocation,
        lifetime: UriLifetime,
    ): BlobStorageResult<HttpUri> = either {
        val blobId = toBlobId(location)

        val url = callStorage {
            signUrl(
                BlobInfo.newBuilder(blobId).build(),
                lifetime.seconds.toLong(),
                TimeUnit.SECONDS,
                Storage.SignUrlOption.httpMethod(HttpMethod.GET),
                Storage.SignUrlOption.signWith(signer),
                // Use V4 signatures instead of the default V2 for better security
                Storage.SignUrlOption.withV4Signature(),
            )
        }

        toHttpUri(url)
    }

    override suspend fun download(
        version: BlobVersion,
        destination: Path,
    ): BlobStorageResult<Unit> = either {
        val blobId = toBlobId(version.location)

        callStorage {
            downloadTo(
                blobId,
                destination,
                // Reject the download if the specific object generation doesn't exist
                Storage.BlobSourceOption.generationMatch(version.generation),
            )
        }
    }

    override suspend fun copy(
        source: BlobVersion,
        destination: BlobLocation,
    ): BlobStorageResult<BlobVersion> = either {
        val sourceBlobId = toBlobId(source.location)
        val destinationBlobId = toBlobId(destination)

        val copy = callStorage {
            copy(
                Storage.CopyRequest.newBuilder()
                    .setSource(sourceBlobId)
                    // Reject the copy if the specific source object generation doesn't exist
                    .setSourceOptions(Storage.BlobSourceOption.generationMatch(source.generation))
                    .setTarget(destinationBlobId)
                    .build(),
            )
                .result
        }

        BlobVersion(destination, copy.generation)
    }

    override suspend fun delete(version: BlobVersion): BlobStorageResult<Unit> = either {
        val blobId = toBlobId(version.location)

        val deleted = callStorage {
            delete(
                blobId,
                // Reject the deletion if the specific object generation doesn't exist
                Storage.BlobSourceOption.generationMatch(version.generation),
            )
        }

        ensure(deleted, BlobStorageError::NotFound)
    }

    override suspend fun exists(location: BlobLocation): BlobStorageResult<Boolean> = either {
        val blobId = toBlobId(location)

        // Request the minimum possible number of fields since we need only the object's existence
        val blob: Blob? = callStorage { get(blobId, Storage.BlobGetOption.fields()) }

        blob != null
    }

    override suspend fun list(
        bucketName: String,
        pageToken: Option<String>,
    ): BlobStorageResult<BlobListPage> = either {
        val options = pageToken.fold(::emptyArray) { arrayOf(Storage.BlobListOption.pageToken(it)) }

        val page = callStorage { list(bucketName, *options) }

        BlobListPage(
            versions = page.values.map {
                BlobVersion(BlobLocation(service, it.bucket, it.name), it.generation)
            },
            nextPageToken = if (page.hasNextPage()) Some(page.nextPageToken) else None,
        )
    }

    override fun close() {
        storage.close()
    }

    /**
     * Runs a blocking Cloud Storage client call on a virtual thread.
     *
     * Raises the [BlobStorageError] corresponding to the exception the call threw, if any.
     *
     * @param call the call to run.
     * @return the call's return value.
     */
    context(_: Raise<BlobStorageError>)
    private suspend fun <T> callStorage(call: Storage.() -> T): T {
        // Raise within the virtual thread's own scope and bind afterward so that raising never
        // crosses the coroutine context switch
        return runOnVirtualThread {
            either {
                try {
                    storage.call()
                } catch (e: BaseServiceException) {
                    val error = when (e.code) {
                        // Every precondition this class sends requires a requested version to be
                        // live, so a failed precondition means the version doesn't exist
                        HttpURLConnection.HTTP_NOT_FOUND,
                        HttpURLConnection.HTTP_PRECON_FAILED -> BlobStorageError.NotFound()

                        else -> if (e.isRetryable) {
                            BlobStorageError.Unavailable()
                        } else {
                            BlobStorageError.Unknown()
                        }
                    }

                    raise(error.causedBy(ThrowableError(e)))
                } catch (e: ServiceAccountSigner.SigningException) {
                    raise(BlobStorageError.Unknown().causedBy(ThrowableError(e)))
                }
            }
        }
            .bind()
    }

    /**
     * Converts a [BlobLocation] to a Cloud Storage [BlobId].
     *
     * Raises [BlobStorageError.UnsupportedService] if [location] isn't in Cloud Storage.
     */
    context(_: Raise<BlobStorageError>)
    private fun toBlobId(location: BlobLocation): BlobId {
        ensure(location.service == service) {
            BlobStorageError.UnsupportedService(location.service)
        }

        return BlobId.of(location.bucketName, location.objectKey)
    }

    companion object {
        /**
         * Creates a [GcsBlobStorage], suspending while resolving application default credentials.
         *
         * @return the new [GcsBlobStorage], or [GcsBlobStorageCreateError] if application default
         * credentials couldn't be resolved or can't sign URLs.
         */
        suspend fun new(): Either<GcsBlobStorageCreateError, GcsBlobStorage> {
            // Resolve credentials explicitly since StorageOptions silently falls back to sending
            // unauthenticated requests if it can't resolve them
            val credentials = try {
                runOnVirtualThread(GoogleCredentials::getApplicationDefault)
            } catch (e: IOException) {
                return GcsBlobStorageCreateError.CredentialsUnresolved()
                    .causedBy(ThrowableError(e))
                    .left()
            }
            // Storage.signUrl() requires the credentials to be a ServiceAccountSigner, so check
            // them here instead of failing on every signing attempt
            val signer = when (credentials) {
                is ServiceAccountSigner -> credentials
                // Identity federation credentials which impersonate a service account authenticate
                // as that account but don't implement ServiceAccountSigner, so we need to wrap them
                // in ImpersonatedCredentials
                is ExternalAccountCredentials -> credentials.serviceAccountEmail?.let { email ->
                    ImpersonatedCredentials.newBuilder()
                        .setSourceCredentials(credentials)
                        .setTargetPrincipal(email)
                        // Scopes apply only to access tokens, which we don't need, but they must be
                        // set to avoid a NullPointerException
                        .setScopes(emptyList())
                        .build()
                }

                else -> null
            }
                ?: return GcsBlobStorageCreateError.CredentialsCannotSign(credentials).left()

            // Building the options may query the metadata server for the default project ID
            val options = runOnVirtualThread {
                StorageOptions.newBuilder().setCredentials(credentials).build()
            }
            // Create the client only after the last suspension point so that cancellation can't
            // discard it without closing it
            val storage = options.service

            return GcsBlobStorage(storage, signer).right()
        }
    }
}

/**
 * Converts a signed URL returned by Cloud Storage to an [HttpUri].
 *
 * Raises [BlobStorageError.Unknown] if [url] isn't a valid HTTP(S) URI.
 */
context(_: Raise<BlobStorageError>)
private fun toHttpUri(url: URL): HttpUri {
    return HttpUri.fromString(url.toString()).toEitherBind {
        BlobStorageError.Unknown().causedBy(InvalidSignedUrlError())
    }
}

/**
 * An error which can occur while creating a [GcsBlobStorage].
 */
sealed class GcsBlobStorageCreateError : Error() {
    /**
     * Application default credentials couldn't be resolved.
     */
    class CredentialsUnresolved : GcsBlobStorageCreateError() {
        override val message = "failed to resolve application default credentials"
    }

    /**
     * Application default credentials were resolved but can't sign URLs.
     *
     * @param credentials the resolved credentials.
     */
    class CredentialsCannotSign(credentials: GoogleCredentials) : GcsBlobStorageCreateError() {
        override val message = "application default credentials of type " +
                "${credentials::class.simpleName} can't sign URLs"
    }
}

/**
 * Cloud Storage returned a signed URL which isn't a valid HTTP(S) URI.
 */
private class InvalidSignedUrlError : Error() {
    // Don't include the signed URL itself in the message since it's a bearer credential
    override val message = "Cloud Storage signed URL is not a valid HTTP(S) URI"
}
