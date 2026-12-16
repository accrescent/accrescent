// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driven.datastore2

import app.accrescent.server.domain.blob.BlobLocation

/**
 * The view of a pending app draft icon upload needed to process it.
 *
 * @property id the upload's unique ID.
 * @property destination the location the icon is stored at if processing succeeds.
 */
data class PendingAppDraftIconUploadView(
    val id: String,
    val destination: BlobLocation,
)
