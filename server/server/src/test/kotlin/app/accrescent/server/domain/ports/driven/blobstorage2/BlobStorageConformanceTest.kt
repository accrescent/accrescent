// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driven.blobstorage2

import app.accrescent.server.CLIENT_ERROR_STATUSES
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.NonNegativeLong
import app.accrescent.server.core.unwrap
import app.accrescent.server.core.unwrapErr
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.downloadContents
import app.accrescent.server.httpGet
import app.accrescent.server.httpPut
import arrow.core.None
import arrow.core.Option
import arrow.core.Some
import kotlinx.coroutines.delay
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * Conformance test suite for [BlobStorage] implementations.
 *
 * @param S the type of blob storage under test.
 */
abstract class BlobStorageConformanceTest<S : BlobStorage> {
    /**
     * Runs a lambda with a [BlobStorage] instance.
     *
     * Instances may be shared with other tests and share bucket state with each other. Attempts to
     * call any methods on the [BlobStorage] outside of [block] result in undefined behavior.
     *
     * @param block the lambda to run with access to a [BlobStorage] instance.
     * @return the return value of [block].
     */
    protected abstract suspend fun <T> withBlobStorage(block: suspend (S) -> T): T

    /**
     * Creates an object in a blob storage service.
     *
     * @param storage the blob storage to create the object in.
     * @param location the location to create the object, which must not have an object yet.
     * @param contents the contents of the object.
     * @return the version of the created object.
     */
    protected abstract suspend fun createObject(
        storage: S,
        location: BlobLocation,
        contents: Bytes,
    ): BlobVersion

    /**
     * The name of the bucket tests store objects in.
     */
    protected abstract val bucketName: String

    @Test
    suspend fun `signUploadUri returns URI accepting upload with correct headers and under max size`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            (val uri, val headers) = storage.signUploadUri(location, MAX_SIZE_BYTES).unwrap()

            val status = httpPut(uri, CONTENTS, headers)
            val contents = downloadViaUri(storage, location)

            assertTrue(status in SUCCESS_STATUSES, "unexpected status $status")
            assertEquals(CONTENTS, contents)
        }
    }

    @Test
    suspend fun `signUploadUri returns URI rejecting upload larger than maxSizeBytes`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            (val uri, val headers) = storage.signUploadUri(location, MAX_SIZE_BYTES).unwrap()

            val status = httpPut(
                uri,
                Bytes(ByteArray(Math.toIntExact(MAX_SIZE_BYTES.value) + 1)),
                headers,
            )

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
            assertObjectDoesNotExist(storage, location)
        }
    }

    @Test
    suspend fun `signUploadUri returns URI rejecting upload without its headers`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            val uploadUri = storage.signUploadUri(location, MAX_SIZE_BYTES).unwrap()

            val status = httpPut(uploadUri.uri, CONTENTS)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
            assertObjectDoesNotExist(storage, location)
        }
    }

    @Test
    suspend fun `signUploadUri returns URI rejecting upload with altered headers`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            (val uri, val headers) = storage.signUploadUri(location, MAX_SIZE_BYTES).unwrap()
            val alteredHeaders = headers.mapValues { [_, value] -> "$value-altered" }

            val status = httpPut(uri, CONTENTS, alteredHeaders)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
            assertObjectDoesNotExist(storage, location)
        }
    }

    @Test
    suspend fun `signUploadUri returns URI rejecting all uploads after the first`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            (val uri, val headers) = storage.signUploadUri(location, MAX_SIZE_BYTES).unwrap()
            httpPut(uri, CONTENTS, headers)

            val status = httpPut(uri, OTHER_CONTENTS, headers)
            val contents = downloadViaUri(storage, location)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
            assertEquals(CONTENTS, contents)
        }
    }

    @Test
    suspend fun `signUploadUri returns URI rejecting upload after lifetime elapses`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            (val uri, val headers) =
                storage.signUploadUri(location, MAX_SIZE_BYTES, SHORT_LIFETIME).unwrap()
            delay(EXPIRATION_WAIT)

            val status = httpPut(uri, CONTENTS, headers)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
            assertObjectDoesNotExist(storage, location)
        }
    }

    @Test
    suspend fun `signUploadUri returns UnsupportedService for location in other service`() {
        withBlobStorage { storage ->
            val error = storage.signUploadUri(otherServiceLocation(storage), MAX_SIZE_BYTES)

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `signDownloadUri returns URI permitting download of existing object`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            createObject(storage, location, CONTENTS)
            val downloadUri = storage.signDownloadUri(location).unwrap()

            (val first, val second) = httpGet(downloadUri)

            assertTrue(first in SUCCESS_STATUSES, "unexpected status $first")
            assertEquals(CONTENTS, second)
        }
    }

    @Test
    suspend fun `signDownloadUri returns URI failing for non-existent object`() {
        withBlobStorage { storage ->
            val downloadUri = storage.signDownloadUri(newLocation(storage)).unwrap()

            val [status, _] = httpGet(downloadUri)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
        }
    }

    @Test
    suspend fun `signDownloadUri returns URI rejecting download after lifetime elapses`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            createObject(storage, location, CONTENTS)
            val downloadUri = storage.signDownloadUri(location, SHORT_LIFETIME).unwrap()
            delay(EXPIRATION_WAIT)

            val [status, _] = httpGet(downloadUri)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
        }
    }

    @Test
    suspend fun `signDownloadUri returns UnsupportedService for location in other service`() {
        withBlobStorage { storage ->
            val error = storage.signDownloadUri(otherServiceLocation(storage))

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `download writes contents of live version to destination`(@TempDir tempDir: Path) {
        withBlobStorage { storage ->
            val version = createObject(storage, newLocation(storage), CONTENTS)

            val contents = storage.downloadContents(version, tempDir)

            assertEquals(CONTENTS, contents.unwrap())
        }
    }

    @Test
    suspend fun `download returns NotFound for non-existent object`(@TempDir tempDir: Path) {
        withBlobStorage { storage ->
            val version = BlobVersion(newLocation(storage), 1)

            val error = storage.downloadContents(version, tempDir)

            assertInstanceOf<BlobStorageError.NotFound>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `download returns UnsupportedService for location in other service`(
        @TempDir tempDir: Path,
    ) {
        withBlobStorage { storage ->
            val version = BlobVersion(otherServiceLocation(storage), 1)

            val error = storage.downloadContents(version, tempDir)

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `copy returns version of copy with source's contents`(@TempDir tempDir: Path) {
        withBlobStorage { storage ->
            val source = createObject(storage, newLocation(storage), CONTENTS)
            val destination = newLocation(storage)

            val copy = storage.copy(source, destination).unwrap()
            val contents = storage.downloadContents(copy, tempDir).unwrap()

            assertEquals(destination to CONTENTS, copy.location to contents)
        }
    }

    @Test
    suspend fun `copy stores copy at destination`() {
        withBlobStorage { storage ->
            val source = createObject(storage, newLocation(storage), CONTENTS)
            val destination = newLocation(storage)

            storage.copy(source, destination).unwrap()
            val contents = downloadViaUri(storage, destination)

            assertEquals(CONTENTS, contents)
        }
    }

    @Test
    suspend fun `copy replaces object at destination`() {
        withBlobStorage { storage ->
            val source = createObject(storage, newLocation(storage), CONTENTS)
            val destination = newLocation(storage)
            createObject(storage, destination, OTHER_CONTENTS)

            storage.copy(source, destination).unwrap()
            val contents = downloadViaUri(storage, destination)

            assertEquals(CONTENTS, contents)
        }
    }

    @Test
    suspend fun `copy returns NotFound and copies nothing for non-existent source`() {
        withBlobStorage { storage ->
            val destination = newLocation(storage)

            val error = storage.copy(BlobVersion(newLocation(storage), 1), destination)

            assertInstanceOf<BlobStorageError.NotFound>(error.unwrapErr())
            assertObjectDoesNotExist(storage, destination)
        }
    }

    @Test
    suspend fun `copy returns NotFound and copies nothing for replaced source version`() {
        withBlobStorage { storage ->
            val sourceLocation = newLocation(storage)
            val replacedVersion = createObject(storage, sourceLocation, CONTENTS)
            val otherVersion = createObject(storage, newLocation(storage), OTHER_CONTENTS)
            storage.copy(otherVersion, sourceLocation).unwrap()
            val destination = newLocation(storage)

            val error = storage.copy(replacedVersion, destination)

            assertInstanceOf<BlobStorageError.NotFound>(error.unwrapErr())
            assertObjectDoesNotExist(storage, destination)
        }
    }

    @Test
    suspend fun `copy returns UnsupportedService for source in other service`() {
        withBlobStorage { storage ->
            val source = BlobVersion(otherServiceLocation(storage), 1)

            val error = storage.copy(source, newLocation(storage))

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `copy returns UnsupportedService for destination in other service`() {
        withBlobStorage { storage ->
            val source = createObject(storage, newLocation(storage), CONTENTS)

            val error = storage.copy(source, otherServiceLocation(storage))

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `delete deletes given version`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            val version = createObject(storage, location, CONTENTS)

            storage.delete(version).unwrap()

            assertObjectDoesNotExist(storage, location)
        }
    }

    @Test
    suspend fun `delete returns NotFound for non-existent object`() {
        withBlobStorage { storage ->
            val error = storage.delete(BlobVersion(newLocation(storage), 1))

            assertInstanceOf<BlobStorageError.NotFound>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `delete returns NotFound and leaves object for replaced version`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            val replacedVersion = createObject(storage, location, CONTENTS)
            val otherVersion = createObject(storage, newLocation(storage), OTHER_CONTENTS)
            storage.copy(otherVersion, location).unwrap()

            val error = storage.delete(replacedVersion)
            val contents = downloadViaUri(storage, location)

            assertInstanceOf<BlobStorageError.NotFound>(error.unwrapErr())
            assertEquals(OTHER_CONTENTS, contents)
        }
    }

    @Test
    suspend fun `delete returns UnsupportedService for location in other service`() {
        withBlobStorage { storage ->
            val version = BlobVersion(otherServiceLocation(storage), 1)

            val error = storage.delete(version)

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `exists returns true for existing object`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            createObject(storage, location, CONTENTS)

            val exists = storage.exists(location)

            assertEquals(true, exists.unwrap())
        }
    }

    @Test
    suspend fun `exists returns false for non-existent object`() {
        withBlobStorage { storage ->
            val exists = storage.exists(newLocation(storage))

            assertEquals(false, exists.unwrap())
        }
    }

    @Test
    suspend fun `exists returns false for deleted object`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            storage.delete(createObject(storage, location, CONTENTS)).unwrap()

            val exists = storage.exists(location)

            assertEquals(false, exists.unwrap())
        }
    }

    @Test
    suspend fun `exists returns UnsupportedService for location in other service`() {
        withBlobStorage { storage ->
            val error = storage.exists(otherServiceLocation(storage))

            assertInstanceOf<BlobStorageError.UnsupportedService>(error.unwrapErr())
        }
    }

    @Test
    suspend fun `list includes live version of every object in bucket`() {
        withBlobStorage { storage ->
            val versions = setOf(
                createObject(storage, newLocation(storage), CONTENTS),
                createObject(storage, newLocation(storage), OTHER_CONTENTS),
            )

            val listed = listAll(storage)

            assertTrue(listed.containsAll(versions), "listing is missing objects")
        }
    }

    @Test
    suspend fun `list includes only live version of replaced object`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            createObject(storage, location, CONTENTS)
            val otherVersion = createObject(storage, newLocation(storage), OTHER_CONTENTS)
            val liveVersion = storage.copy(otherVersion, location).unwrap()

            val listed = listAll(storage).filter { it.location == location }

            assertEquals(listOf(liveVersion), listed)
        }
    }

    @Test
    suspend fun `list excludes deleted object`() {
        withBlobStorage { storage ->
            val location = newLocation(storage)
            storage.delete(createObject(storage, location, CONTENTS)).unwrap()

            val listed = listAll(storage).filter { it.location == location }

            assertEquals(emptyList<BlobVersion>(), listed)
        }
    }

    private fun newLocation(storage: BlobStorage): BlobLocation {
        return BlobLocation(storage.service, bucketName, "test-${Uuid.random()}")
    }

    private fun otherServiceLocation(storage: BlobStorage): BlobLocation {
        val otherService = BlobService.entries.first { it != storage.service }

        return BlobLocation(otherService, bucketName, "test-${Uuid.random()}")
    }

    private suspend fun listAll(storage: BlobStorage): List<BlobVersion> {
        val versions = mutableListOf<BlobVersion>()
        var pageToken: Option<String> = None
        do {
            (val pageVersions = versions, val nextPageToken) =
                storage.list(bucketName, pageToken).unwrap()
            versions.addAll(pageVersions)
            pageToken = nextPageToken
        } while (pageToken is Some)

        return versions
    }

    private companion object {
        private val MAX_SIZE_BYTES = NonNegativeLong.new(100).unwrap()
        private val CONTENTS = Bytes("abcd".repeat(25).encodeToByteArray())
        private val OTHER_CONTENTS = Bytes("other contents".encodeToByteArray())
        private val SUCCESS_STATUSES = 200..299

        // Expiration tests wait several seconds past the lifetime before using a URI so that clock
        // skew between this machine and a remote service checking expiration doesn't affect results
        private val SHORT_LIFETIME = UriLifetime.new(1u).unwrap()
        private val EXPIRATION_WAIT = 5.seconds

        private suspend fun downloadViaUri(storage: BlobStorage, location: BlobLocation): Bytes {
            val [status, contents] = httpGet(storage.signDownloadUri(location).unwrap())
            assertTrue(status in SUCCESS_STATUSES, "unexpected download status $status")

            return contents
        }

        private suspend fun assertObjectDoesNotExist(storage: BlobStorage, location: BlobLocation) {
            val [status, _] = httpGet(storage.signDownloadUri(location).unwrap())

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected download status $status")
        }
    }
}
