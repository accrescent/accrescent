// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.blob

/**
 * A specific version of an object storage object which uniquely identifies its contents.
 *
 * @property location the location of the object.
 * @property generation the opaque generation of the object which uniquely identifies the object
 * contents at [location]. For Google Cloud Storage, this is the object's
 * [generation](https://docs.cloud.google.com/storage/docs/metadata#generation-number).
 */
data class BlobVersion(val location: BlobLocation, val generation: Long)
