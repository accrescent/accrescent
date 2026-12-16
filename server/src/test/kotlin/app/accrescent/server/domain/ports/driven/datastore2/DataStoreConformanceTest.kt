// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driven.datastore2

import app.accrescent.server.UNIX_EPOCH
import app.accrescent.server.core.NonNegativeInt
import app.accrescent.server.core.PositiveInt
import app.accrescent.server.core.unwrap
import app.accrescent.server.core.unwrap2
import app.accrescent.server.core.unwrapErr
import app.accrescent.server.domain.appstore.AppName
import app.accrescent.server.domain.appstore.AppShortDescription
import app.accrescent.server.domain.authn.ExternalUserId
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.crypto.Sha256Hash
import arrow.core.None
import arrow.core.Some
import arrow.core.flatten
import arrow.core.raise.either
import arrow.core.right
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource

/**
 * Conformance test suite for [DataStore] implementations.
 */
abstract class DataStoreConformanceTest {
    /**
     * Runs a lambda with a new [DataStore] instance.
     *
     * Each call creates a new data store instance which shares no state with any other instance.
     * Attempts to call any methods on the [DataStore] outside of [block] result in undefined
     * behavior.
     *
     * @param block the lambda to run with access to a new [DataStore] instance.
     * @return the return value of [block].
     */
    protected abstract suspend fun <T> withDataStore(block: suspend (DataStore) -> T): T

    /**
     * Whether the data store under test can run multiple transactions concurrently.
     *
     * Tests which require concurrent transactions to interleave are skipped when this is `false`
     * since waiting for such an interleaving would deadlock a data store which runs transactions
     * one at a time.
     */
    protected open val runsTransactionsConcurrently = true

    /**
     * Convenience method for running a lambda with a new, migrated [DataStore] instance.
     *
     * This method has almost the same behavior as [withDataStore], but migrates the [DataStore] to
     * head before running [block]. If migrating fails, this method will throw.
     *
     * @param block the lambda to run with access to a new, migrated [DataStore] instance.
     * @return the return value of [block].
     * @throws Throwable if migrating the data store fails.
     */
    suspend fun <T> withMigratedDataStore(block: suspend (DataStore) -> T): T {
        return withDataStore { dataStore ->
            dataStore.migrateToHead().unwrap()
            block(dataStore)
        }
    }

    @Test
    suspend fun `migrateToHead returns successfully if migrations are up-to-date`() {
        withDataStore { dataStore ->
            dataStore.migrateToHead().unwrap()
            dataStore.migrateToHead().unwrap()
        }
    }

    @Test
    suspend fun `runInTransaction returns the value returned by block`() {
        withMigratedDataStore { dataStore ->
            val result = dataStore.runInTransaction<_, Nothing> { "result" }.unwrap2()

            assertEquals("result", result)
        }
    }

    @Test
    suspend fun `runInTransaction propagates exception thrown by block`() {
        class TestException : Exception()

        withMigratedDataStore { dataStore ->
            assertThrows<TestException> {
                dataStore.runInTransaction<_, Nothing> { throw TestException() }.unwrap2()
            }
        }
    }

    @Test
    suspend fun `runInTransaction rolls back write when block throws`() {
        withMigratedDataStore { dataStore ->
            assertThrows<Exception> {
                dataStore.runInTransaction { tx ->
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                    throw Exception()
                }
                    .unwrap2()
            }

            // Creating this data again can succeed only if the previous transaction rolled back
            // since organization IDs, user IDs, and external user IDs must be unique
            val result = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }

            assertEquals(Unit.right().right(), result)
        }
    }

    @Test
    suspend fun `runInTransaction rolls back write when block raises an error`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                raise(DataStoreError.Unknown())
            }
                .unwrap()
                .unwrapErr()

            // Creating this data again can succeed only if the previous transaction rolled back
            // since organization IDs, user IDs, and external user IDs must be unique
            val result = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }

            assertEquals(Unit.right().right(), result)
        }
    }

    @Test
    suspend fun `runInTransaction commits write when block completes successfully`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            // Creating this data again will fail with a consistency violation only if the previous
            // transaction committed since organization IDs, user IDs, and external user IDs must be
            // unique
            val error = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `runInTransaction prevents write skew`() {
        assumeTrue(runsTransactionsConcurrently, "data store runs transactions one at a time")

        withMigratedDataStore { dataStore ->
            val readsDone = List(2) { CompletableDeferred<Unit>() }

            // Each transaction creates its user only if the other transaction's user doesn't exist,
            // so no serial execution of the two transactions can create both users. Snapshot
            // isolation, however, allows creating both users since both reads precede both writes.
            suspend fun createUserIfOtherAbsent(n: Int, other: Int) = try {
                dataStore.runInTransaction { tx ->
                    val otherUserId =
                        tx.findUserIdByExternalUserId(ExternalUserId.Github(other.toLong())).bind()

                    // Wait for the other transaction's read so that both reads precede both writes
                    readsDone[n - 1].complete(Unit)
                    readsDone.awaitAll()

                    if (otherUserId.isNone()) {
                        tx.createOrgWithOwner(
                            "org$n",
                            "user$n",
                            ExternalUserId.Github(n.toLong()),
                            UNIX_EPOCH,
                        )
                            .bind()
                    }
                }
            } finally {
                // Don't leave the other transaction waiting forever if this one failed to read
                readsDone[n - 1].complete(Unit)
            }

            val results = coroutineScope {
                listOf(
                    async { createUserIfOtherAbsent(1, 2) },
                    async { createUserIfOtherAbsent(2, 1) },
                )
                    .awaitAll()
            }

            // The data store may abort a transaction with a serialization error, but not for any
            // other reason
            results
                .mapNotNull { it.flatten().leftOrNull() }
                .forEach { assertInstanceOf<DataStoreError.SerializationFailure>(it) }
            val userIds = dataStore.runInTransaction { tx ->
                (1L..2L).map { tx.findUserIdByExternalUserId(ExternalUserId.Github(it)).bind() }
            }
                .unwrap2()
            assertTrue(userIds.count { it.isSome() } <= 1, "both users were created: $userIds")
        }
    }

    @Test
    suspend fun `appDraftHasIcon returns false for app draft without icon`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val hasIcon =
                dataStore.runInTransaction { tx -> tx.appDraftHasIcon("draft1").bind() }.unwrap2()

            assertFalse(hasIcon)
        }
    }

    @Test
    suspend fun `appDraftHasIcon returns false for non-existent app draft`() {
        withMigratedDataStore { dataStore ->
            val hasIcon =
                dataStore.runInTransaction { tx -> tx.appDraftHasIcon("draft1").bind() }.unwrap2()

            assertFalse(hasIcon)
        }
    }

    @Test
    suspend fun `appDraftHasIcon returns true for app draft whose icon upload succeeded`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx
                    .completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT)
                    .bind()
            }
                .unwrap2()

            val hasIcon =
                dataStore.runInTransaction { tx -> tx.appDraftHasIcon("draft1").bind() }.unwrap2()

            assertTrue(hasIcon)
        }
    }

    @ParameterizedTest
    @MethodSource("appDraftIconUploadResults")
    suspend fun `completeAppDraftIconUpload succeeds for already completed upload`(
        firstResult: AppDraftIconUploadResult,
    ) {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.completeAppDraftIconUpload("upload1", firstResult).bind()
            }
                .unwrap2()

            val result = dataStore.runInTransaction { tx ->
                tx
                    .completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT)
                    .bind()
            }
                .unwrap()

            assertEquals(Unit.right(), result)
        }
    }

    @Test
    suspend fun `completeAppDraftIconUpload succeeds for non-existent upload`() {
        withMigratedDataStore { dataStore ->
            val result = dataStore.runInTransaction { tx ->
                tx
                    .completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT)
                    .bind()
            }
                .unwrap()

            assertEquals(Unit.right(), result)
        }
    }

    @ParameterizedTest
    @MethodSource("appDraftIconUploadResults")
    suspend fun `completeAppDraftIconUpload makes upload no longer found as pending`(
        result: AppDraftIconUploadResult,
    ) {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            dataStore
                .runInTransaction { tx -> tx.completeAppDraftIconUpload("upload1", result).bind() }
                .unwrap2()
            val upload = dataStore
                .runInTransaction { tx ->
                    tx.findPendingAppDraftIconUploadBySource(ICON_UPLOAD_SOURCE).bind()
                }
                .unwrap2()

            assertEquals(None, upload)
        }
    }

    @Test
    suspend fun `completeAppDraftIconUpload returns ConsistencyViolation for successful result when app draft already has icon`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx
                    .completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT)
                    .bind()
                tx.deleteAppDraftIconUploadByAppDraftId("draft1").bind()
                createAppDraftIconUpload(
                    tx = tx,
                    uploadId = "upload2",
                    source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                    destinationBlobId = "blob2",
                    destination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2"),
                )
                    .bind()
            }
                .unwrap2()

            val error = dataStore
                .runInTransaction { tx ->
                    tx
                        .completeAppDraftIconUpload("upload2", SUCCEEDED_RESULT)
                        .bind()
                }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `countAppDraftsInOrg returns number of app drafts in organization`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft3", "org2", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val count = dataStore
                .runInTransaction { tx -> tx.countAppDraftsInOrg("org1").bind() }
                .unwrap2()

            assertEquals(2, count.value)
        }
    }

    @Test
    suspend fun `countAppDraftsInOrg returns zero for non-existent organization`() {
        withMigratedDataStore { dataStore ->
            val count = dataStore
                .runInTransaction { tx -> tx.countAppDraftsInOrg("org1").bind() }
                .unwrap2()

            assertEquals(NonNegativeInt.MIN_VALUE, count)
        }
    }

    @Test
    suspend fun `createAppDraft returns ConsistencyViolation if app draft with same ID already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val error = dataStore.runInTransaction { tx ->
                tx.createAppDraft("draft1", "org2", UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraft returns ConsistencyViolation if organization does not exist`() {
        withMigratedDataStore { dataStore ->
            val error = dataStore.runInTransaction { tx ->
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftIconUpload returns ConsistencyViolation if app draft already has icon upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val error = dataStore
                .runInTransaction { tx ->
                    createAppDraftIconUpload(
                        tx = tx,
                        uploadId = "upload2",
                        source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                        destinationBlobId = "blob2",
                        destination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2"),
                    )
                        .bind()
                }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftIconUpload returns ConsistencyViolation if app draft does not exist`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()
            val error = dataStore
                .runInTransaction { tx -> createAppDraftIconUpload(tx).bind() }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftIconUpload returns ConsistencyViolation if upload with same ID already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val error = dataStore
                .runInTransaction { tx ->
                    createAppDraftIconUpload(
                        tx = tx,
                        appDraftId = "draft2",
                        source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                        destinationBlobId = "blob2",
                        destination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2"),
                    )
                        .bind()
                }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftIconUpload returns ConsistencyViolation if blob with same ID already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val error = dataStore
                .runInTransaction { tx ->
                    createAppDraftIconUpload(
                        tx = tx,
                        uploadId = "upload2",
                        appDraftId = "draft2",
                        source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                        destination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2"),
                    )
                        .bind()
                }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftIconUpload returns ConsistencyViolation if upload with same source already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val error = dataStore
                .runInTransaction { tx ->
                    createAppDraftIconUpload(
                        tx = tx,
                        uploadId = "upload2",
                        appDraftId = "draft2",
                        destinationBlobId = "blob2",
                        destination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2"),
                    )
                        .bind()
                }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftIconUpload returns ConsistencyViolation if blob with destination location already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val error = dataStore
                .runInTransaction { tx ->
                    createAppDraftIconUpload(
                        tx = tx,
                        uploadId = "upload2",
                        appDraftId = "draft2",
                        source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                        destinationBlobId = "blob2",
                    )
                        .bind()
                }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftListingText returns None if app draft already has listing text`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
            }
                .unwrap2()

            val etag = dataStore.runInTransaction { tx ->
                tx.createAppDraftListingText("draft1", appName("Other"), shortDescription("Other"))
                    .bind()
            }
                .unwrap2()

            assertEquals(None, etag)
        }
    }

    @Test
    suspend fun `createAppDraftListingText returns ConsistencyViolation if app draft does not exist`() {
        withMigratedDataStore { dataStore ->
            val error = dataStore.runInTransaction { tx ->
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createAppDraftListingText returns same etag for same content`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val etags = dataStore.runInTransaction { tx ->
                listOf("draft1", "draft2").map {
                    tx.createAppDraftListingText(it, appName("Name"), shortDescription("Desc"))
                        .bind()
                        .unwrap()
                }
            }
                .unwrap2()

            assertEquals(etags[0], etags[1])
        }
    }

    @Test
    suspend fun `createOrgWithOwner returns ConsistencyViolation if org with same ID already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val error = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createOrgWithOwner returns ConsistencyViolation if user with same ID already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val error = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org2", "user1", ExternalUserId.Github(2), UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createOrgWithOwner returns ConsistencyViolation if user with same external user ID already exists`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val error = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createSession returns ConsistencyViolation if session with same ID already exists`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            val error = dataStore.runInTransaction { tx ->
                tx.createSession(idHash, "user2", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createSession returns ConsistencyViolation if user does not exist`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())

            val error = dataStore.runInTransaction { tx ->
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `createSession returns ConsistencyViolation if expireTime is not later than createTime`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val error = dataStore.runInTransaction { tx ->
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH).bind()
            }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.ConsistencyViolation>(error)
        }
    }

    @Test
    suspend fun `deleteActiveSession deletes active session with given ID hash`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            dataStore.runInTransaction { tx ->
                tx.deleteActiveSession(idHash, UNIX_EPOCH).bind()
            }
                .unwrap2()
            val userId = dataStore.runInTransaction { tx ->
                tx.findUserIdByActiveSessionIdHash(idHash, UNIX_EPOCH).bind()
            }
                .unwrap2()

            assertEquals(None, userId)
        }
    }

    @Test
    suspend fun `deleteActiveSession returns true when given ID hash of active session`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            val deleted = dataStore.runInTransaction { tx ->
                tx.deleteActiveSession(idHash, UNIX_EPOCH).bind()
            }
                .unwrap2()

            assertTrue(deleted)
        }
    }

    @Test
    suspend fun `deleteActiveSession returns false for non-existent session`() {
        withMigratedDataStore { dataStore ->
            val deleted = dataStore.runInTransaction { tx ->
                tx.deleteActiveSession(Sha256Hash.hash("session1".toByteArray()), UNIX_EPOCH).bind()
            }
                .unwrap2()

            assertFalse(deleted)
        }
    }

    @Test
    suspend fun `deleteActiveSession returns false for expired session`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            val deleted = dataStore.runInTransaction { tx ->
                tx.deleteActiveSession(idHash, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            assertFalse(deleted)
        }
    }

    @Test
    suspend fun `deleteAppDraft deletes app draft with given ID`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            dataStore.runInTransaction { tx -> tx.deleteAppDraft("draft1").bind() }.unwrap2()
            val count = dataStore
                .runInTransaction { tx -> tx.countAppDraftsInOrg("org1").bind() }
                .unwrap2()

            assertEquals(NonNegativeInt.MIN_VALUE, count)
        }
    }

    @Test
    suspend fun `deleteAppDraft deletes app draft with pending icon upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            dataStore
                .runInTransaction { tx -> tx.deleteAppDraft("draft1").bind() }
                .unwrap2()
            val [count, upload] = dataStore
                .runInTransaction { tx ->
                    tx.countAppDraftsInOrg("org1").bind() to
                            tx.findPendingAppDraftIconUploadBySource(ICON_UPLOAD_SOURCE).bind()
                }
                .unwrap2()

            assertEquals(NonNegativeInt.MIN_VALUE to None, count to upload)
        }
    }

    @Test
    suspend fun `deleteAppDraft deletes app draft with icon`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx
                    .completeAppDraftIconUpload(
                        "upload1",
                        SUCCEEDED_RESULT,
                    )
                    .bind()
            }
                .unwrap2()

            dataStore
                .runInTransaction { tx -> tx.deleteAppDraft("draft1").bind() }
                .unwrap2()
            val [count, hasIcon] = dataStore
                .runInTransaction { tx ->
                    tx.countAppDraftsInOrg("org1").bind() to tx.appDraftHasIcon("draft1").bind()
                }
                .unwrap2()

            assertEquals(NonNegativeInt.MIN_VALUE to false, count to hasIcon)
        }
    }

    @Test
    suspend fun `deleteAppDraft returns EntityNotFound for non-existent app draft`() {
        withMigratedDataStore { dataStore ->
            val error = dataStore.runInTransaction { tx -> tx.deleteAppDraft("draft1").bind() }
                .unwrap()
                .unwrapErr()

            assertInstanceOf<DataStoreError.EntityNotFound>(error)
        }
    }

    @Test
    suspend fun `deleteAppDraftIconUploadByAppDraftId deletes pending icon upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            dataStore
                .runInTransaction { tx -> tx.deleteAppDraftIconUploadByAppDraftId("draft1").bind() }
                .unwrap2()
            val upload = dataStore
                .runInTransaction { tx ->
                    tx.findPendingAppDraftIconUploadBySource(ICON_UPLOAD_SOURCE).bind()
                }
                .unwrap2()

            assertEquals(None, upload)
        }
    }

    @Test
    suspend fun `deleteAppDraftIconUploadByAppDraftId succeeds for app draft without icon upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val result = dataStore
                .runInTransaction { tx -> tx.deleteAppDraftIconUploadByAppDraftId("draft1").bind() }
                .unwrap()

            assertEquals(Unit.right(), result)
        }
    }

    @Test
    suspend fun `findAppDraftIconUploadApiViewById returns None for non-existent upload`() {
        withMigratedDataStore { dataStore ->
            val upload = dataStore
                .runInTransaction { tx -> tx.findAppDraftIconUploadApiViewById("upload1").bind() }
                .unwrap2()

            assertEquals(None, upload)
        }
    }

    @Test
    suspend fun `findAppDraftIconUploadApiViewById returns None for deleted upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.deleteAppDraftIconUploadByAppDraftId("draft1").bind()
            }
                .unwrap2()

            val upload = dataStore
                .runInTransaction { tx -> tx.findAppDraftIconUploadApiViewById("upload1").bind() }
                .unwrap2()

            assertEquals(None, upload)
        }
    }

    @Test
    suspend fun `findAppDraftIconUploadApiViewById returns source of pending upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val upload = dataStore
                .runInTransaction { tx -> tx.findAppDraftIconUploadApiViewById("upload1").bind() }
                .unwrap2()

            assertEquals(Some(AppDraftIconUploadApiView.Pending(ICON_UPLOAD_SOURCE)), upload)
        }
    }

    @Test
    suspend fun `findAppDraftIconUploadApiViewById returns icon location of successful upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT).bind()
            }
                .unwrap2()

            val upload = dataStore
                .runInTransaction { tx -> tx.findAppDraftIconUploadApiViewById("upload1").bind() }
                .unwrap2()

            val succeeded = assertInstanceOf<AppDraftIconUploadApiView.Succeeded>(upload.unwrap())
            assertEquals(ICON_UPLOAD_DESTINATION, succeeded.iconLocation)
        }
    }

    @ParameterizedTest
    @MethodSource("findAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCases")
    suspend fun `findAppDraftIconUploadApiViewById returns failure of unsuccessful upload`(
        testCase: FindAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCase,
    ) {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.completeAppDraftIconUpload("upload1", testCase.result).bind()
            }
                .unwrap2()

            val upload = dataStore
                .runInTransaction { tx -> tx.findAppDraftIconUploadApiViewById("upload1").bind() }
                .unwrap2()

            assertEquals(Some(testCase.expectedView), upload)
        }
    }

    @Test
    suspend fun `findAppDraftIconUploadApiViewById returns same icon etag for icons with same hash`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                createSuccessfulAppDraftIconUploads(tx, ICON_SHA256, ICON_SHA256).bind()
            }
                .unwrap2()

            val [first, second] = dataStore
                .runInTransaction { tx ->
                    listOf("upload1", "upload2").map {
                        tx.requireAppDraftIconUploadApiViewById(it).bind()
                    }
                }
                .unwrap2()

            assertEquals(
                assertInstanceOf<AppDraftIconUploadApiView.Succeeded>(first).iconEtag,
                assertInstanceOf<AppDraftIconUploadApiView.Succeeded>(second).iconEtag,
            )
        }
    }

    @Test
    suspend fun `findAppDraftIconUploadApiViewById returns different icon etags for icons with different hashes`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                createSuccessfulAppDraftIconUploads(tx, ICON_SHA256, OTHER_ICON_SHA256).bind()
            }
                .unwrap2()

            val [first, second] = dataStore
                .runInTransaction { tx ->
                    listOf("upload1", "upload2").map {
                        tx.requireAppDraftIconUploadApiViewById(it).bind()
                    }
                }
                .unwrap2()

            assertNotEquals(
                assertInstanceOf<AppDraftIconUploadApiView.Succeeded>(first).iconEtag,
                assertInstanceOf<AppDraftIconUploadApiView.Succeeded>(second).iconEtag,
            )
        }
    }

    @Test
    suspend fun `findAppDraftListingTextApiViewByAppDraftId returns None for non-existent app draft`() {
        withMigratedDataStore { dataStore ->
            val listingText = dataStore.runInTransaction { tx ->
                tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
            }
                .unwrap2()

            assertEquals(None, listingText)
        }
    }

    @Test
    suspend fun `findAppDraftListingTextApiViewByAppDraftId returns None for app draft without listing text`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val listingText = dataStore.runInTransaction { tx ->
                tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
            }
                .unwrap2()

            assertEquals(None, listingText)
        }
    }

    @Test
    suspend fun `findAppDraftListingTextApiViewByAppDraftId returns API view of listing text of existing app draft`() {
        withMigratedDataStore { dataStore ->
            val etag = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
            }
                .unwrap2()

            val listingText = dataStore.runInTransaction { tx ->
                tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
            }
                .unwrap2()

            assertEquals(Some(AppDraftListingTextApiView("Name", "Desc", etag)), listingText)
        }
    }

    @Test
    suspend fun `findOrgApiViewById returns API view of organization with given ID`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val organization = dataStore
                .runInTransaction { tx -> tx.findOrgApiViewById("org1").bind() }
                .unwrap2()

            assertEquals(
                Some(OrgApiView("org1", NonNegativeInt.MIN_VALUE, NonNegativeInt.new(1).unwrap())),
                organization,
            )
        }
    }

    @Test
    suspend fun `findOrgApiViewById returns None for non-existent organization`() {
        withMigratedDataStore { dataStore ->
            val organization = dataStore
                .runInTransaction { tx -> tx.findOrgApiViewById("org1").bind() }
                .unwrap2()

            assertEquals(None, organization)
        }
    }

    @Test
    suspend fun `findOrgIdByOwnerUserId returns ID of organization owned by given user`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val organizationId = dataStore.runInTransaction { tx ->
                tx.findOrgIdByOwnerUserId("user1").bind()
            }
                .unwrap2()

            assertEquals(Some("org1"), organizationId)
        }
    }

    @Test
    suspend fun `findOrgIdByOwnerUserId returns None for non-existent user`() {
        withMigratedDataStore { dataStore ->
            val organizationId = dataStore.runInTransaction { tx ->
                tx.findOrgIdByOwnerUserId("user2").bind()
            }
                .unwrap2()

            assertEquals(None, organizationId)
        }
    }

    @Test
    suspend fun `findPendingAppDraftIconUploadBySource returns pending upload with given source`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val upload = dataStore
                .runInTransaction { tx ->
                    tx.findPendingAppDraftIconUploadBySource(ICON_UPLOAD_SOURCE).bind()
                }
                .unwrap2()

            assertEquals(
                Some(PendingAppDraftIconUploadView("upload1", ICON_UPLOAD_DESTINATION)),
                upload,
            )
        }
    }

    @Test
    suspend fun `findPendingAppDraftIconUploadBySource returns None for non-existent source`() {
        withMigratedDataStore { dataStore ->
            val upload = dataStore
                .runInTransaction { tx ->
                    tx.findPendingAppDraftIconUploadBySource(ICON_UPLOAD_SOURCE).bind()
                }
                .unwrap2()

            assertEquals(None, upload)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations excludes location of existing blob`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
            }
                .unwrap2()

            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(listOf(ICON_UPLOAD_DESTINATION)).bind()
                }
                .unwrap2()

            assertEquals(emptySet<BlobLocation>(), unreferenced)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations includes location of blob of deleted icon upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.deleteAppDraftIconUploadByAppDraftId("draft1").bind()
            }
                .unwrap2()

            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(listOf(ICON_UPLOAD_DESTINATION)).bind()
                }
                .unwrap2()

            assertEquals(setOf(ICON_UPLOAD_DESTINATION), unreferenced)
        }
    }

    @ParameterizedTest
    @MethodSource("unsuccessfulAppDraftIconUploadResults")
    suspend fun `findUnreferencedBlobLocations includes location of blob of unsuccessful icon upload`(
        result: AppDraftIconUploadResult,
    ) {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.completeAppDraftIconUpload("upload1", result).bind()
            }
                .unwrap2()

            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(listOf(ICON_UPLOAD_DESTINATION)).bind()
                }
                .unwrap2()

            assertEquals(setOf(ICON_UPLOAD_DESTINATION), unreferenced)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations includes location of blob of deleted app draft's icon upload`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.deleteAppDraft("draft1").bind()
            }
                .unwrap2()

            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(listOf(ICON_UPLOAD_DESTINATION)).bind()
                }
                .unwrap2()

            assertEquals(setOf(ICON_UPLOAD_DESTINATION), unreferenced)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations includes location of blob of deleted app draft's icon`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx.completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT).bind()
                tx.deleteAppDraft("draft1").bind()
            }
                .unwrap2()

            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(listOf(ICON_UPLOAD_DESTINATION)).bind()
                }
                .unwrap2()

            assertEquals(setOf(ICON_UPLOAD_DESTINATION), unreferenced)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations includes location not referenced by any blob`() {
        withMigratedDataStore { dataStore ->
            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(listOf(ICON_UPLOAD_DESTINATION)).bind()
                }
                .unwrap2()

            assertEquals(setOf(ICON_UPLOAD_DESTINATION), unreferenced)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations returns exactly the unreferenced locations`() {
        withMigratedDataStore { dataStore ->
            val otherDestination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2")
            val nonexistent = ICON_UPLOAD_DESTINATION.copy(objectKey = "nonexistent")
            val otherBucket = ICON_UPLOAD_DESTINATION.copy(bucketName = "other")
            val otherService = ICON_UPLOAD_DESTINATION.copy(service = BlobService.GCS)
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                createAppDraftIconUpload(
                    tx = tx,
                    uploadId = "upload2",
                    appDraftId = "draft2",
                    source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                    destinationBlobId = "blob2",
                    destination = otherDestination,
                )
                    .bind()
            }
                .unwrap2()

            val unreferenced = dataStore.runInTransaction { tx ->
                tx.findUnreferencedBlobLocations(
                    listOf(
                        ICON_UPLOAD_DESTINATION,
                        nonexistent,
                        otherBucket,
                        otherDestination,
                        otherService,
                    ),
                )
                    .bind()
            }
                .unwrap2()

            assertEquals(setOf(nonexistent, otherBucket, otherService), unreferenced)
        }
    }

    @Test
    suspend fun `findUnreferencedBlobLocations returns empty set for no locations`() {
        withMigratedDataStore { dataStore ->
            val unreferenced = dataStore
                .runInTransaction { tx -> tx.findUnreferencedBlobLocations(emptyList()).bind() }
                .unwrap2()

            assertEquals(emptySet<BlobLocation>(), unreferenced)
        }
    }

    @Test
    suspend fun `findUserIdByActiveSessionIdHash returns ID of user associated with given session ID hash`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            val userId = dataStore.runInTransaction { tx ->
                tx.findUserIdByActiveSessionIdHash(idHash, UNIX_EPOCH).bind()
            }
                .unwrap2()

            assertEquals(Some("user1"), userId)
        }
    }

    @Test
    suspend fun `findUserIdByActiveSessionIdHash returns None for non-existent session`() {
        withMigratedDataStore { dataStore ->
            val userId = dataStore.runInTransaction { tx ->
                tx.findUserIdByActiveSessionIdHash(
                    Sha256Hash.hash("session1".toByteArray()),
                    UNIX_EPOCH,
                )
                    .bind()
            }
                .unwrap2()

            assertEquals(None, userId)
        }
    }

    @Test
    suspend fun `findUserIdByActiveSessionIdHash returns None for expired session`() {
        withMigratedDataStore { dataStore ->
            val idHash = Sha256Hash.hash("session1".toByteArray())
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createSession(idHash, "user1", UNIX_EPOCH, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            val userId = dataStore.runInTransaction { tx ->
                tx.findUserIdByActiveSessionIdHash(idHash, UNIX_EPOCH.plusDays(1)).bind()
            }
                .unwrap2()

            assertEquals(None, userId)
        }
    }

    @Test
    suspend fun `findUserIdByExternalUserId returns ID of user associated with given external user ID`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val userId = dataStore.runInTransaction { tx ->
                tx.findUserIdByExternalUserId(ExternalUserId.Github(1)).bind()
            }
                .unwrap2()

            assertEquals(Some("user1"), userId)
        }
    }

    @Test
    suspend fun `findUserIdByExternalUserId returns None for non-existent user`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            }
                .unwrap2()

            val userId = dataStore.runInTransaction { tx ->
                tx.findUserIdByExternalUserId(ExternalUserId.Github(2)).bind()
            }
                .unwrap2()

            assertEquals(None, userId)
        }
    }

    @ParameterizedTest
    @MethodSource("hasPermissionReturnsTrueWithMinimalRelationshipsTestCases")
    suspend fun `hasPermission returns true with minimal relationships`(
        testCase: HasPermissionReturnsTrueWithMinimalRelationships,
    ) {
        withMigratedDataStore { dataStore ->
            val result = dataStore.runInTransaction { tx ->
                testCase.saveRelationships(tx).bind()

                tx.hasPermission(testCase.hasPermissionRequest).bind()
            }
                .unwrap2()

            assertTrue(result)
        }
    }

    @Test
    suspend fun `listAppDraftSummaryApiViewsInOrg includes icon location of app draft with icon`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                createAppDraftIconUpload(tx).bind()
                tx
                    .completeAppDraftIconUpload("upload1", SUCCEEDED_RESULT)
                    .bind()
            }
                .unwrap2()

            val appDraftSummaries = dataStore
                .runInTransaction { tx ->
                    tx
                        .listAppDraftSummaryApiViewsInOrg("org1", PositiveInt.new(1).unwrap(), None)
                        .bind()
                }
                .unwrap2()

            assertEquals(
                listOf(
                    AppDraftSummaryApiView(
                        id = "draft1",
                        name = None,
                        iconLocation = Some(ICON_UPLOAD_DESTINATION),
                        createTime = UNIX_EPOCH,
                    ),
                ),
                appDraftSummaries,
            )
        }
    }

    @Test
    suspend fun `listAppDraftSummaryApiViewsInOrg lists app draft summaries in org from newest to oldest tied by ID`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH.plusSeconds(1)).bind()
                tx.createAppDraft("draft3", "org1", UNIX_EPOCH.plusSeconds(1)).bind()
                tx.createAppDraft("draft4", "org2", UNIX_EPOCH.plusSeconds(2)).bind()
            }
                .unwrap2()

            val appDraftSummaries = dataStore
                .runInTransaction { tx ->
                    tx
                        .listAppDraftSummaryApiViewsInOrg("org1", PositiveInt.new(3).unwrap(), None)
                        .bind()
                }
                .unwrap2()

            assertEquals(
                listOf(
                    AppDraftSummaryApiView("draft3", None, None, UNIX_EPOCH.plusSeconds(1)),
                    AppDraftSummaryApiView("draft2", None, None, UNIX_EPOCH.plusSeconds(1)),
                    AppDraftSummaryApiView("draft1", None, None, UNIX_EPOCH),
                ),
                appDraftSummaries,
            )
        }
    }

    @Test
    suspend fun `listAppDraftSummaryApiViewsInOrg returns max results when more items match`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH.plusSeconds(1)).bind()
                tx.createAppDraft("draft3", "org1", UNIX_EPOCH.plusSeconds(2)).bind()
            }
                .unwrap2()

            val appDraftSummaries = dataStore
                .runInTransaction { tx ->
                    tx
                        .listAppDraftSummaryApiViewsInOrg("org1", PositiveInt.new(2).unwrap(), None)
                        .bind()
                }
                .unwrap2()

            assertEquals(
                listOf(
                    AppDraftSummaryApiView("draft3", None, None, UNIX_EPOCH.plusSeconds(2)),
                    AppDraftSummaryApiView("draft2", None, None, UNIX_EPOCH.plusSeconds(1)),
                ),
                appDraftSummaries,
            )
        }
    }

    @Test
    suspend fun `listAppDraftSummaryApiViewsInOrg lists only summaries after sort key`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH.plusSeconds(1)).bind()
                tx.createAppDraft("draft3", "org1", UNIX_EPOCH.plusSeconds(1)).bind()
                tx.createAppDraft("draft4", "org1", UNIX_EPOCH.plusSeconds(2)).bind()
            }
                .unwrap2()

            val appDraftSummaries = dataStore
                .runInTransaction { tx ->
                    tx
                        .listAppDraftSummaryApiViewsInOrg(
                            organizationId = "org1",
                            maxResults = PositiveInt.new(3).unwrap(),
                            after = Some(
                                AppDraftSummarySortKey(UNIX_EPOCH.plusSeconds(1), "draft3"),
                            ),
                        )
                        .bind()
                }
                .unwrap2()

            assertEquals(
                listOf(
                    AppDraftSummaryApiView("draft2", None, None, UNIX_EPOCH.plusSeconds(1)),
                    AppDraftSummaryApiView("draft1", None, None, UNIX_EPOCH),
                ),
                appDraftSummaries,
            )
        }
    }

    @Test
    suspend fun `listAppDraftSummaryApiViewsInOrg returns no items for non-existent organization`() {
        withMigratedDataStore { dataStore ->
            val appDraftSummaries = dataStore
                .runInTransaction { tx ->
                    tx
                        .listAppDraftSummaryApiViewsInOrg("org1", PositiveInt.new(1).unwrap(), None)
                        .bind()
                }
                .unwrap2()

            assertEquals(emptyList<AppDraftSummaryApiView>(), appDraftSummaries)
        }
    }

    @Test
    suspend fun `updateAppDraftListingText updates all given fields`() {
        withMigratedDataStore { dataStore ->
            val etag = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
            }
                .unwrap2()

            val (newEtag, listingText) = dataStore.runInTransaction { tx ->
                val newEtag = tx
                    .updateAppDraftListingText(
                        appDraftId = "draft1",
                        etag = etag,
                        name = Some(appName("New name")),
                        shortDescription = Some(shortDescription("New desc")),
                    )
                    .bind()
                    .unwrap()
                val listingText = tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
                newEtag to listingText
            }
                .unwrap2()

            assertEquals(
                Some(AppDraftListingTextApiView("New name", "New desc", newEtag)),
                listingText,
            )
        }
    }

    @Test
    suspend fun `updateAppDraftListingText leaves name unchanged when not given`() {
        withMigratedDataStore { dataStore ->
            val etag = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
            }
                .unwrap2()

            val (newEtag, listingText) = dataStore.runInTransaction { tx ->
                val newEtag = tx
                    .updateAppDraftListingText(
                        appDraftId = "draft1",
                        etag = etag,
                        name = None,
                        shortDescription = Some(shortDescription("New desc")),
                    )
                    .bind()
                    .unwrap()
                val listingText = tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
                newEtag to listingText
            }
                .unwrap2()

            assertEquals(
                Some(AppDraftListingTextApiView("Name", "New desc", newEtag)),
                listingText,
            )
        }
    }

    @Test
    suspend fun `updateAppDraftListingText leaves short description unchanged when not given`() {
        withMigratedDataStore { dataStore ->
            val etag = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
            }
                .unwrap2()

            val (newEtag, listingText) = dataStore.runInTransaction { tx ->
                val newEtag = tx
                    .updateAppDraftListingText(
                        appDraftId = "draft1",
                        etag = etag,
                        name = Some(appName("New name")),
                        shortDescription = None,
                    )
                    .bind()
                    .unwrap()
                val listingText = tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
                newEtag to listingText
            }
                .unwrap2()

            assertEquals(
                Some(AppDraftListingTextApiView("New name", "Desc", newEtag)),
                listingText,
            )
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns same etag as creating listing text with same content`() {
        withMigratedDataStore { dataStore ->
            val (etag, createdEtag) = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
                val etag = tx
                    .createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
                val createdEtag = tx
                    .createAppDraftListingText("draft2", appName("Other"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
                etag to createdEtag
            }
                .unwrap2()

            val updatedEtag = dataStore.runInTransaction { tx ->
                tx.updateAppDraftListingText("draft1", etag, Some(appName("Other")), None)
                    .bind()
                    .unwrap()
            }
                .unwrap2()

            assertEquals(createdEtag, updatedEtag)
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns None and leaves listing text unchanged on etag mismatch`() {
        withMigratedDataStore { dataStore ->
            val etag = dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                tx.createAppDraftListingText("draft1", appName("Name"), shortDescription("Desc"))
                    .bind()
                    .unwrap()
            }
                .unwrap2()

            val (newEtag, listingText) = dataStore.runInTransaction { tx ->
                val newEtag = tx
                    .updateAppDraftListingText(
                        appDraftId = "draft1",
                        etag = "wrong-etag",
                        name = Some(appName("New name")),
                        shortDescription = Some(shortDescription("New desc")),
                    )
                    .bind()
                val listingText = tx.findAppDraftListingTextApiViewByAppDraftId("draft1").bind()
                newEtag to listingText
            }
                .unwrap2()

            assertEquals(None, newEtag)
            assertEquals(Some(AppDraftListingTextApiView("Name", "Desc", etag)), listingText)
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns None for app draft without listing text`() {
        withMigratedDataStore { dataStore ->
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            }
                .unwrap2()

            val etag = dataStore.runInTransaction { tx ->
                tx.updateAppDraftListingText("draft1", "etag", Some(appName("Name")), None).bind()
            }
                .unwrap2()

            assertEquals(None, etag)
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns None for non-existent app draft`() {
        withMigratedDataStore { dataStore ->
            val etag = dataStore.runInTransaction { tx ->
                tx.updateAppDraftListingText("draft1", "etag", Some(appName("Name")), None).bind()
            }
                .unwrap2()

            assertEquals(None, etag)
        }
    }

    companion object {
        data class FindAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCase(
            val result: AppDraftIconUploadResult,
            val expectedView: AppDraftIconUploadApiView,
        )

        data class HasPermissionReturnsTrueWithMinimalRelationships(
            val hasPermissionRequest: HasPermissionRequest,
            val saveRelationships: suspend (DataStore.Transaction) -> DataStoreResult<Unit>,
        )

        @JvmStatic
        private fun hasPermissionReturnsTrueWithMinimalRelationshipsTestCases()
                : List<HasPermissionReturnsTrueWithMinimalRelationships> = listOf(
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.CreateAppDraft("org1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                }
            },
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.DeleteAppDraft("draft1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                    tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                }
            },
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.EditAppDraftListing("draft1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                    tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                }
            },
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.ViewAppDraft("draft1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                    tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                }
            },
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.ViewAppDraftIconUpload("upload1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                    tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
                    createAppDraftIconUpload(tx).bind()
                }
            },
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.ViewAppDrafts("org1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                }
            },
            HasPermissionReturnsTrueWithMinimalRelationships(
                HasPermissionRequest.ViewOrganization("org1", "user1"),
            ) { tx ->
                either {
                    tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
                }
            },
        )

        private val ICON_UPLOAD_SOURCE = BlobLocation(BlobService.LOCAL, "uploads", "source1")
        private val ICON_UPLOAD_DESTINATION =
            BlobLocation(BlobService.LOCAL, "private", "destination1")
        private val ICON_SHA256 = Sha256Hash.hash("icon1".toByteArray())
        private val OTHER_ICON_SHA256 = Sha256Hash.hash("icon2".toByteArray())
        private val SUCCEEDED_RESULT = AppDraftIconUploadResult.Succeeded(ICON_SHA256)

        @JvmStatic
        private fun appDraftIconUploadResults(): List<AppDraftIconUploadResult> {
            return listOf(SUCCEEDED_RESULT) + unsuccessfulAppDraftIconUploadResults()
        }

        @JvmStatic
        private fun unsuccessfulAppDraftIconUploadResults(): List<AppDraftIconUploadResult> {
            return listOf(
                AppDraftIconUploadResult.InvalidPng,
                AppDraftIconUploadResult.InvalidImageDimensions,
            )
        }

        @JvmStatic
        private fun findAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCases()
                : List<FindAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCase> =
            listOf(
                FindAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCase(
                    AppDraftIconUploadResult.InvalidPng,
                    AppDraftIconUploadApiView.InvalidPng,
                ),
                FindAppDraftIconUploadApiViewByIdReturnsFailureOfUnsuccessfulUploadTestCase(
                    AppDraftIconUploadResult.InvalidImageDimensions,
                    AppDraftIconUploadApiView.InvalidImageDimensions,
                ),
            )

        private suspend fun createAppDraftIconUpload(
            tx: DataStore.Transaction,
            uploadId: String = "upload1",
            appDraftId: String = "draft1",
            source: BlobLocation = ICON_UPLOAD_SOURCE,
            destinationBlobId: String = "blob1",
            destination: BlobLocation = ICON_UPLOAD_DESTINATION,
        ): DataStoreResult<Unit> {
            return tx.createAppDraftIconUpload(
                uploadId = uploadId,
                appDraftId = appDraftId,
                source = source,
                destinationBlobId = destinationBlobId,
                destination = destination,
                createTime = UNIX_EPOCH,
            )
        }

        /**
         * Creates an organization with two app drafts whose icon uploads, "upload1" and "upload2",
         * succeeded with icons with the given hashes.
         */
        private suspend fun createSuccessfulAppDraftIconUploads(
            tx: DataStore.Transaction,
            firstIconSha256: Sha256Hash,
            secondIconSha256: Sha256Hash,
        ): DataStoreResult<Unit> = either {
            tx.createOrgWithOwner("org1", "user1", ExternalUserId.Github(1), UNIX_EPOCH).bind()
            tx.createAppDraft("draft1", "org1", UNIX_EPOCH).bind()
            tx.createAppDraft("draft2", "org1", UNIX_EPOCH).bind()
            createAppDraftIconUpload(tx).bind()
            createAppDraftIconUpload(
                tx = tx,
                uploadId = "upload2",
                appDraftId = "draft2",
                source = ICON_UPLOAD_SOURCE.copy(objectKey = "source2"),
                destinationBlobId = "blob2",
                destination = ICON_UPLOAD_DESTINATION.copy(objectKey = "destination2"),
            )
                .bind()
            tx
                .completeAppDraftIconUpload(
                    "upload1",
                    AppDraftIconUploadResult.Succeeded(firstIconSha256),
                )
                .bind()
            tx
                .completeAppDraftIconUpload(
                    "upload2",
                    AppDraftIconUploadResult.Succeeded(secondIconSha256),
                )
                .bind()
        }

        private fun appName(value: String): AppName {
            return AppName.fromString(value).unwrap()
        }

        private fun shortDescription(value: String): AppShortDescription {
            return AppShortDescription.fromString(value).unwrap()
        }
    }
}
