// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.statesync

import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorageError
import app.accrescent.server.domain.ports.driven.datastore2.DataStore
import app.accrescent.server.domain.ports.driving.statesync.StateSynchronizer
import arrow.core.None
import arrow.core.Option
import arrow.core.Some
import arrow.core.flatten
import arrow.core.getOrElse
import org.slf4j.LoggerFactory

/**
 * Primary implementation of [StateSynchronizer].
 *
 * @param dataStore the data store blobs are stored in.
 * @param blobStorage the blob storage the target bucket is in.
 * @param bucketName the name of the bucket to sync state with. Every object in it which isn't
 * referenced in the data store is considered orphaned and deleted, so it must not store objects for
 * anything else.
 */
class StateSynchronizerImpl(
    private val dataStore: DataStore,
    private val blobStorage: BlobStorage,
    private val bucketName: String,
) : StateSynchronizer {
    override suspend fun deleteOrphanedObjects() {
        var pageToken: Option<String> = None
        do {
            // Fetch a list of objects in object storage
            (val versions, val nextPageToken) = blobStorage.list(bucketName, pageToken).getOrElse {
                logger.error("Failed to list objects in bucket {}: {}", bucketName, it)
                return
            }

            // Determine which blob locations are unreferenced in the data store and thus orphans
            val unreferenced = dataStore
                .runInTransaction { tx ->
                    tx.findUnreferencedBlobLocations(versions.map { it.location }).bind()
                }
                .flatten()
                .getOrElse {
                    logger.error("Failed to find unreferenced blob locations: {}", it)
                    return
                }
            val orphans = versions.filter { it.location in unreferenced }

            // Delete the orphans from object storage
            for (orphan in orphans) {
                blobStorage.delete(orphan).fold(
                    {
                        // The version no longer existing means there's nothing left to delete
                        // because, e.g., a concurrent deleteOrphanedObjects() call already deleted
                        // it, so don't treat that case as an error
                        if (it !is BlobStorageError.NotFound) {
                            logger.error("Failed to delete orphaned object {}: {}", orphan, it)
                        }
                    },
                    { logger.info("Deleted orphaned object {}", orphan) },
                )
            }

            pageToken = nextPageToken
        } while (pageToken is Some)
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(StateSynchronizerImpl::class.java)
    }
}
