// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.blobstorage2

import app.accrescent.server.core.Error
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.ThrowableError
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.runOnVirtualThread
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobListPage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageError
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageResult
import app.accrescent.server.domain.ports.driven.blobstorage2.SignedUploadUri
import app.accrescent.server.domain.ports.driven.blobstorage2.UriLifetime
import app.accrescent.server.domain.ports.driven.randomsource.RandomSource
import app.accrescent.server.domain.ports.driven.timestampsource.TimestampSource
import app.accrescent.server.domain.uri.HttpUri
import arrow.core.Either
import arrow.core.None
import arrow.core.Option
import arrow.core.Some
import arrow.core.getOrElse
import arrow.core.left
import arrow.core.raise.Raise
import arrow.core.raise.context.bind
import arrow.core.raise.context.ensure
import arrow.core.raise.either
import arrow.core.right
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.encoding.Base64
import kotlin.io.path.createTempDirectory

/**
 * A [BlobStorage] which stores objects on the local filesystem and serves signed URIs from an
 * HTTP server on the loopback interface.
 *
 * This blob storage implementation is intended only for development and testing. Created objects
 * are stored in a temporary directory which is deleted when it is closed. Successful uploads are
 * published to [uploadEvents], and the server permits cross-origin requests from any origin to make
 * development easier.
 */
class LocalBlobStorage private constructor(
    private val randomSource: RandomSource,
    private val timestampSource: TimestampSource,
    private val rootDirectory: Path,
    private val server: HttpServer,
) : AutoCloseable, BlobStorage {
    private val grants = ConcurrentHashMap<String, Grant>()
    private val liveGenerations = ConcurrentHashMap<BlobLocation, Long>()
    private val nextGeneration = AtomicLong(1)
    private val uploadEventChannel = Channel<BlobVersion>(Channel.UNLIMITED)
    private val executor: ExecutorService = Executors.newVirtualThreadPerTaskExecutor()

    override val service = BlobService.LOCAL

    /**
     * The versions of objects uploaded via signed upload URIs in the order the uploads completed.
     */
    val uploadEvents: ReceiveChannel<BlobVersion> = uploadEventChannel

    override suspend fun signUploadUri(
        location: BlobLocation,
        maxSizeBytes: NonNegativeLong,
        lifetime: UriLifetime,
    ): BlobStorageResult<SignedUploadUri> = either {
        ensureSupported(location)

        val uri = issueUri(Grant.Upload(location, expireTime(lifetime), maxSizeBytes))

        SignedUploadUri(uri, REQUIRED_UPLOAD_HEADERS)
    }

    override suspend fun signDownloadUri(
        location: BlobLocation,
        lifetime: UriLifetime,
    ): BlobStorageResult<HttpUri> = either {
        ensureSupported(location)

        issueUri(Grant.Download(location, expireTime(lifetime)))
    }

    override suspend fun download(
        version: BlobVersion,
        destination: Path,
    ): BlobStorageResult<Unit> = either {
        ensureLive(version)

        callFilesystem {
            Files.newOutputStream(destination).use { Files.copy(versionPath(version), it) }
        }
    }

    override suspend fun copy(
        source: BlobVersion,
        destination: BlobLocation,
    ): BlobStorageResult<BlobVersion> = either {
        ensureSupported(destination)
        ensureLive(source)

        val copy = BlobVersion(destination, nextGeneration.getAndIncrement())
        // Version files are immutable, so the copy can share the source's file
        callFilesystem { Files.createLink(versionPath(copy), versionPath(source)) }
        liveGenerations[destination] = copy.generation

        copy
    }

    override suspend fun delete(version: BlobVersion): BlobStorageResult<Unit> = either {
        ensureSupported(version.location)

        val removed = liveGenerations.remove(version.location, version.generation)
        ensure(removed, BlobStorageError::NotFound)
    }

    override suspend fun exists(location: BlobLocation): BlobStorageResult<Boolean> = either {
        ensureSupported(location)

        liveGenerations.containsKey(location)
    }

    override suspend fun list(
        bucketName: String,
        pageToken: Option<String>,
    ): BlobStorageResult<BlobListPage> {
        // Page through objects in object key order, using the last object key of each page as the
        // token of the next so that objects which exist throughout the listing are never skipped
        val remainingVersions = liveGenerations
            .entries
            .map { [location, generation] -> BlobVersion(location, generation) }
            .filter { it.location.bucketName == bucketName }
            .filter { version -> pageToken.fold({ true }) { version.location.objectKey > it } }
            .sortedBy { it.location.objectKey }
        val versions = remainingVersions.take(LIST_PAGE_SIZE)
        val nextPageToken = if (remainingVersions.size > versions.size) {
            Some(versions.last().location.objectKey)
        } else {
            None
        }

        return BlobListPage(versions, nextPageToken).right()
    }

    /**
     * Stops the HTTP server, closes [uploadEvents], and deletes all stored objects.
     */
    override fun close() {
        server.stop(0)
        executor.close()
        uploadEventChannel.close()
        rootDirectory.toFile().deleteRecursively()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
            val method = exchange.requestMethod
            val grant = grants[exchange.requestURI.rawPath.removePrefix("/")]
                ?.takeIf { timestampSource.now().isBefore(it.expireTime) }
            val status = when {
                method == "OPTIONS" -> {
                    exchange.responseHeaders.add("Access-Control-Allow-Methods", "GET, PUT")
                    exchange.responseHeaders.add(
                        "Access-Control-Allow-Headers",
                        REQUIRED_UPLOAD_HEADERS.keys.joinToString(),
                    )
                    HttpURLConnection.HTTP_NO_CONTENT
                }

                grant is Grant.Upload && method == "PUT" -> handleUpload(exchange, grant)
                grant is Grant.Download && method == "GET" -> handleDownload(exchange, grant)
                else -> HttpURLConnection.HTTP_FORBIDDEN
            }
            // A null status means the handler already sent the response headers
            if (status != null) {
                exchange.sendResponseHeaders(status, NO_RESPONSE_BODY)
            }
        } catch (_: IOException) {
            // Report the failure if the response hasn't started yet. Otherwise, the client went
            // away or the response broke off midway, so there's nothing more to do than close the
            // exchange.
            try {
                exchange.sendResponseHeaders(
                    HttpURLConnection.HTTP_INTERNAL_ERROR,
                    NO_RESPONSE_BODY,
                )
            } catch (_: IOException) {
                // The response already started
            }
        } finally {
            exchange.close()
        }
    }

    /**
     * Handles an upload request.
     *
     * @return the response status to send.
     */
    private fun handleUpload(exchange: HttpExchange, grant: Grant.Upload): Int {
        val headersMatch = REQUIRED_UPLOAD_HEADERS.all { [name, value] ->
            exchange.requestHeaders[name] == listOf(value)
        }
        if (!headersMatch) {
            return HttpURLConnection.HTTP_FORBIDDEN
        }
        // Reject uploads which declare their size up front without storing them
        val contentLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (contentLength != null && contentLength > grant.maxSizeBytes.value) {
            return HttpURLConnection.HTTP_ENTITY_TOO_LARGE
        }

        val version = BlobVersion(grant.location, nextGeneration.getAndIncrement())
        Files.copy(exchange.requestBody, versionPath(version))
        if (Files.size(versionPath(version)) > grant.maxSizeBytes.value) {
            return HttpURLConnection.HTTP_ENTITY_TOO_LARGE
        }
        // Making the version live is the upload's single atomic commit point, so at most one
        // upload ever creates an object at a given location
        if (liveGenerations.putIfAbsent(grant.location, version.generation) != null) {
            return HttpURLConnection.HTTP_PRECON_FAILED
        }

        uploadEventChannel.trySend(version)
        return HttpURLConnection.HTTP_OK
    }

    /**
     * Handles a download request.
     *
     * @return the response status to send, or null if the response headers were already sent.
     */
    private fun handleDownload(exchange: HttpExchange, grant: Grant.Download): Int? {
        val generation = liveGenerations[grant.location] ?: return HttpURLConnection.HTTP_NOT_FOUND
        val path = versionPath(BlobVersion(grant.location, generation))

        exchange.sendResponseHeaders(HttpURLConnection.HTTP_OK, Files.size(path))
        exchange.responseBody.use { Files.copy(path, it) }

        return null
    }

    context(_: Raise<BlobStorageError>)
    private fun ensureSupported(location: BlobLocation) {
        ensure(location.service == service) {
            BlobStorageError.UnsupportedService(location.service)
        }
    }

    /**
     * Raises [BlobStorageError.NotFound] if [version] isn't the live version of its object.
     */
    context(_: Raise<BlobStorageError>)
    private fun ensureLive(version: BlobVersion) {
        ensureSupported(version.location)
        ensure(liveGenerations[version.location] == version.generation, BlobStorageError::NotFound)
    }

    /**
     * Runs a blocking filesystem call on a virtual thread.
     *
     * Raises [BlobStorageError.Unknown] if the call throws an [IOException].
     */
    context(_: Raise<BlobStorageError>)
    private suspend fun <T> callFilesystem(call: () -> T): T {
        // Raise within the virtual thread's own scope and bind afterward so that raising never
        // crosses the coroutine context switch
        return runOnVirtualThread { Either.catchOrThrow<IOException, T>(call) }
            .mapLeft { BlobStorageError.Unknown().causedBy(ThrowableError(it)) }
            .bind()
    }

    /**
     * Stores [grant] under a new random token and returns the signed URI for it.
     */
    context(_: Raise<BlobStorageError>)
    private fun issueUri(grant: Grant): HttpUri {
        val tokenBytes = ByteArray(TOKEN_BYTE_LENGTH)
        randomSource
            .fillRandomBytes(tokenBytes)
            .mapLeft { BlobStorageError.Unknown().causedBy(it) }
            .bind()
        val token = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(tokenBytes)
        grants[token] = grant

        val address = server.address
        val host = address.address.hostAddress
        val uri = URI("http", null, host, address.port, "/$token", null, null)
        // The URI is built from a valid host, port, and URL-safe path, so it should always valid
        return HttpUri.fromString(uri.toASCIIString()).getOrElse { error("invalid URI $uri") }
    }

    private fun expireTime(lifetime: UriLifetime): OffsetDateTime {
        return timestampSource.now().plusSeconds(lifetime.seconds.toLong())
    }

    /**
     * Gets the path a version of an object is stored at.
     *
     * Generations are unique across all objects, so each version's file is named after its
     * generation.
     */
    private fun versionPath(version: BlobVersion): Path {
        return rootDirectory.resolve(version.generation.toString())
    }

    companion object {
        private val REQUIRED_UPLOAD_HEADERS = mapOf("If-None-Match" to "*")

        /**
         * Creates a [LocalBlobStorage] and starts its HTTP server on an ephemeral port on the
         * loopback interface.
         *
         * @param randomSource the source of randomness to generate signed URI tokens with.
         * @param timestampSource the source of timestamps to check signed URI expiration with.
         * @return the new [LocalBlobStorage], or [LocalBlobStorageCreateError] if it couldn't be
         * created.
         */
        fun start(
            randomSource: RandomSource,
            timestampSource: TimestampSource,
        ): Either<LocalBlobStorageCreateError, LocalBlobStorage> {
            val rootDirectory = try {
                createTempDirectory("accrescent-blobs")
            } catch (e: IOException) {
                return LocalBlobStorageCreateError.DirectoryCreateFailed()
                    .causedBy(ThrowableError(e))
                    .left()
            }
            val server = try {
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            } catch (e: IOException) {
                rootDirectory.toFile().deleteRecursively()
                return LocalBlobStorageCreateError.ServerBindFailed()
                    .causedBy(ThrowableError(e))
                    .left()
            }

            val storage = LocalBlobStorage(randomSource, timestampSource, rootDirectory, server)
            server.createContext("/", storage::handle)
            server.executor = storage.executor
            server.start()

            return storage.right()
        }
    }
}

/**
 * An error which can occur while creating a [LocalBlobStorage].
 */
sealed class LocalBlobStorageCreateError : Error() {
    /**
     * The temporary directory to store objects in couldn't be created.
     */
    class DirectoryCreateFailed : LocalBlobStorageCreateError() {
        override val message = "failed to create temporary blob storage directory"
    }

    /**
     * The HTTP server serving signed URIs couldn't be bound to a port.
     */
    class ServerBindFailed : LocalBlobStorageCreateError() {
        override val message = "failed to bind local blob storage HTTP server"
    }
}

/**
 * Permission to access an object via a signed URI.
 */
private sealed interface Grant {
    /**
     * The location of the object.
     */
    val location: BlobLocation

    /**
     * The time at which the permission expires.
     */
    val expireTime: OffsetDateTime

    /**
     * Permission to upload an object via HTTP PUT.
     *
     * @property maxSizeBytes the maximum size of the object.
     */
    data class Upload(
        override val location: BlobLocation,
        override val expireTime: OffsetDateTime,
        val maxSizeBytes: NonNegativeLong,
    ) : Grant

    /**
     * Permission to download an object via HTTP GET.
     */
    data class Download(
        override val location: BlobLocation,
        override val expireTime: OffsetDateTime,
    ) : Grant
}

private const val LIST_PAGE_SIZE = 1000
private const val NO_RESPONSE_BODY = -1L
private const val TOKEN_BYTE_LENGTH = 32
