// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.blob

/**
 * The location of an object in an object storage service.
 *
 * @property service the object storage service the object is stored in.
 * @property bucketName the name of the bucket containing the object.
 * @property objectKey the object's unique key within its bucket.
 */
data class BlobLocation(val service: BlobService, val bucketName: String, val objectKey: String)

/**
 * An object storage service.
 */
enum class BlobService {
    /**
     * [Google Cloud Storage](https://docs.cloud.google.com/storage/docs).
     */
    GCS,

    /**
     * The local filesystem-backed storage service intended for development and testing.
     */
    LOCAL,
}
