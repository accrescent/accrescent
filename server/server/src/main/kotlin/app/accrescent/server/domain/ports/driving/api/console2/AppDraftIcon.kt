// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.ports.driving.api.console2

import app.accrescent.server.domain.uri.HttpUri

/**
 * The icon of an app draft.
 *
 * @property uri a URI to download the icon from.
 * @property etag the etag of the icon.
 */
data class AppDraftIcon(val uri: HttpUri, val etag: String)
