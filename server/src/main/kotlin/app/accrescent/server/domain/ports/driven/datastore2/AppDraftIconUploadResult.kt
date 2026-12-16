// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driven.datastore2

import app.accrescent.server.domain.crypto.Sha256Hash

/**
 * The result of processing an app draft icon upload.
 */
sealed interface AppDraftIconUploadResult {
    /**
     * The upload was a valid icon and became the app draft's icon.
     *
     * @property iconSha256 the SHA-256 hash of the icon's contents.
     */
    data class Succeeded(val iconSha256: Sha256Hash) : AppDraftIconUploadResult

    /**
     * The upload was not a valid PNG image.
     */
    data object InvalidPng : AppDraftIconUploadResult

    /**
     * The upload was a valid PNG image without the required dimensions.
     */
    data object InvalidImageDimensions : AppDraftIconUploadResult
}
