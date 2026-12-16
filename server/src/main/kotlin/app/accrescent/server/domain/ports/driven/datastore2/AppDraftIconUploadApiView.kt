// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driven.datastore2

import app.accrescent.server.domain.blob.BlobLocation

/**
 * The view of an app draft icon upload exposed through the API.
 */
sealed interface AppDraftIconUploadApiView {
    /**
     * The upload hasn't been completed yet.
     *
     * @property source the location the icon is to be uploaded to.
     */
    data class Pending(val source: BlobLocation) : AppDraftIconUploadApiView

    /**
     * The upload was a valid icon and became the app draft's icon.
     *
     * @property iconLocation the location of the icon produced by the upload.
     * @property iconEtag a content-based ETag of the icon produced by the upload.
     */
    data class Succeeded(
        val iconLocation: BlobLocation,
        val iconEtag: String,
    ) : AppDraftIconUploadApiView

    /**
     * The upload was not a valid PNG image.
     */
    data object InvalidPng : AppDraftIconUploadApiView

    /**
     * The upload was a valid PNG image without the required dimensions.
     */
    data object InvalidImageDimensions : AppDraftIconUploadApiView
}
