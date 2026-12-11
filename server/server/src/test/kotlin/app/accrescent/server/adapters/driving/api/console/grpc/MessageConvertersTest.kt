// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driving.api.console.grpc

import app.accrescent.server.core.NonNegativeInt
import app.accrescent.server.core.PositiveInt
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.android.ApplicationId
import app.accrescent.server.domain.android.VersionName
import app.accrescent.server.domain.appstore.AppName
import app.accrescent.server.domain.appstore.AppShortDescription
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftIcon
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftListingText
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftSummary
import app.accrescent.server.domain.ports.driving.api.console2.AppPackageSummary
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftListingTextRequest
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftListingTextResponse
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftRequest
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftResponse
import app.accrescent.server.domain.ports.driving.api.console2.DeleteAppDraftRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftDetailsRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftDetailsResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftIconUploadRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftIconUploadResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetMyOrganizationResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetOrganizationRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetOrganizationResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetSelfResponse
import app.accrescent.server.domain.ports.driving.api.console2.InvalidPngError
import app.accrescent.server.domain.ports.driving.api.console2.ListAppDraftSummariesRequest
import app.accrescent.server.domain.ports.driving.api.console2.ListAppDraftSummariesResponse
import app.accrescent.server.domain.ports.driving.api.console2.Organization
import app.accrescent.server.domain.ports.driving.api.console2.UpdateAppDraftListingTextRequest
import app.accrescent.server.domain.ports.driving.api.console2.UpdateAppDraftListingTextResponse
import app.accrescent.server.domain.ports.driving.api.console2.UploadAppDraftIconRequest
import app.accrescent.server.domain.ports.driving.api.console2.UploadAppDraftIconResponse
import app.accrescent.server.domain.ports.driving.api.console2.User
import app.accrescent.server.domain.ports.driving.api.console2.UserRole
import app.accrescent.server.domain.uri.HttpUri
import arrow.core.None
import arrow.core.Some
import build.buf.gen.accrescent.console.v1.ErrorReason
import build.buf.gen.accrescent.console.v1.appDraftIcon
import build.buf.gen.accrescent.console.v1.appDraftListingText
import build.buf.gen.accrescent.console.v1.appDraftSummary
import build.buf.gen.accrescent.console.v1.createAppDraftListingTextRequest
import build.buf.gen.accrescent.console.v1.createAppDraftListingTextResponse
import build.buf.gen.accrescent.console.v1.createAppDraftRequest
import build.buf.gen.accrescent.console.v1.createAppDraftResponse
import build.buf.gen.accrescent.console.v1.deleteAppDraftRequest
import build.buf.gen.accrescent.console.v1.getAppDraftDetailsRequest
import build.buf.gen.accrescent.console.v1.getAppDraftDetailsResponse
import build.buf.gen.accrescent.console.v1.getAppDraftIconUploadRequest
import build.buf.gen.accrescent.console.v1.getAppDraftIconUploadResponse
import build.buf.gen.accrescent.console.v1.getMyOrganizationResponse
import build.buf.gen.accrescent.console.v1.getOrganizationRequest
import build.buf.gen.accrescent.console.v1.getOrganizationResponse
import build.buf.gen.accrescent.console.v1.getSelfResponse
import build.buf.gen.accrescent.console.v1.listAppDraftSummariesRequest
import build.buf.gen.accrescent.console.v1.listAppDraftSummariesResponse
import build.buf.gen.accrescent.console.v1.organization
import build.buf.gen.accrescent.console.v1.updateAppDraftListingTextRequest
import build.buf.gen.accrescent.console.v1.updateAppDraftListingTextResponse
import build.buf.gen.accrescent.console.v1.uploadAppDraftIconRequest
import build.buf.gen.accrescent.console.v1.uploadAppDraftIconResponse
import build.buf.gen.accrescent.console.v1.user
import com.google.protobuf.Empty
import com.google.protobuf.fieldMask
import com.google.rpc.Code
import com.google.rpc.ErrorInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import build.buf.gen.accrescent.console.v1.UserRole as UserRoleProto

class MessageConvertersTest {
    @Test
    fun `toDomain correctly converts CreateAppDraftRequest`() {
        val proto = createAppDraftRequest { organizationId = "org1" }
        val domain = CreateAppDraftRequest("org1")

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts CreateAppDraftListingTextRequest`() {
        val proto = createAppDraftListingTextRequest {
            appDraftId = "draft1"
            name = "Example"
            shortDescription = "An example app"
        }
        val domain = CreateAppDraftListingTextRequest(
            appDraftId = "draft1",
            name = AppName.fromString("Example").unwrap(),
            shortDescription = AppShortDescription.fromString("An example app").unwrap(),
        )

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts DeleteAppDraftRequest`() {
        val proto = deleteAppDraftRequest { appDraftId = "draft1" }
        val domain = DeleteAppDraftRequest("draft1")

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts GetAppDraftDetailsRequest`() {
        val proto = getAppDraftDetailsRequest { appDraftId = "draft1" }
        val domain = GetAppDraftDetailsRequest("draft1")

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts GetAppDraftIconUploadRequest`() {
        val proto = getAppDraftIconUploadRequest { appDraftIconUploadId = "upload1" }
        val domain = GetAppDraftIconUploadRequest("upload1")

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts GetOrganizationRequest`() {
        val proto = getOrganizationRequest { organizationId = "org1" }
        val domain = GetOrganizationRequest("org1")

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts ListAppDraftSummariesRequest`() {
        val proto = listAppDraftSummariesRequest {
            organizationId = "org1"
            pageSize = 10
            pageToken = "token1"
        }
        val domain = ListAppDraftSummariesRequest(
            organizationId = "org1",
            pageSize = Some(PositiveInt.new(10).unwrap()),
            pageToken = Some("token1"),
        )

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts UpdateAppDraftListingTextRequest with all fields`() {
        val proto = updateAppDraftListingTextRequest {
            appDraftId = "draft1"
            name = "Example"
            shortDescription = "An example app"
            etag = "etag1"
            updateMask = fieldMask { paths += listOf("name", "short_description") }
        }
        val domain = UpdateAppDraftListingTextRequest(
            appDraftId = "draft1",
            etag = "etag1",
            name = Some(AppName.fromString("Example").unwrap()),
            shortDescription = Some(AppShortDescription.fromString("An example app").unwrap()),
        )

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts UpdateAppDraftListingTextRequest with only name`() {
        val proto = updateAppDraftListingTextRequest {
            appDraftId = "draft1"
            name = "Example"
            etag = "etag1"
            updateMask = fieldMask { paths += "name" }
        }
        val domain = UpdateAppDraftListingTextRequest(
            appDraftId = "draft1",
            etag = "etag1",
            name = Some(AppName.fromString("Example").unwrap()),
            shortDescription = None,
        )

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts UpdateAppDraftListingTextRequest with only short description`() {
        val proto = updateAppDraftListingTextRequest {
            appDraftId = "draft1"
            shortDescription = "An example app"
            etag = "etag1"
            updateMask = fieldMask { paths += "short_description" }
        }
        val domain = UpdateAppDraftListingTextRequest(
            appDraftId = "draft1",
            etag = "etag1",
            name = None,
            shortDescription = Some(AppShortDescription.fromString("An example app").unwrap()),
        )

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toDomain correctly converts UploadAppDraftIconRequest`() {
        val proto = uploadAppDraftIconRequest { appDraftId = "draft1" }
        val domain = UploadAppDraftIconRequest("draft1")

        assertEquals(domain, toDomain(proto))
    }

    @Test
    fun `toProto correctly converts CreateAppDraftResponse`() {
        val domain = CreateAppDraftResponse("draft1")
        val proto = createAppDraftResponse { appDraftId = "draft1" }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts CreateAppDraftListingTextResponse`() {
        val domain = CreateAppDraftListingTextResponse("etag1")
        val proto = createAppDraftListingTextResponse { etag = "etag1" }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts GetAppDraftDetailsResponse with listing text`() {
        val domain = GetAppDraftDetailsResponse(
            Some(AppDraftListingText("Example", "An example app", "etag1")),
        )
        val proto = getAppDraftDetailsResponse {
            listingText = appDraftListingText {
                name = "Example"
                shortDescription = "An example app"
                etag = "etag1"
            }
        }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts GetAppDraftDetailsResponse without listing text`() {
        val domain = GetAppDraftDetailsResponse(None)
        val proto = getAppDraftDetailsResponse {}

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts AwaitingUpload GetAppDraftIconUploadResponse`() {
        val domain = GetAppDraftIconUploadResponse.AwaitingUpload
        val proto = getAppDraftIconUploadResponse { awaitingUpload = Empty.getDefaultInstance() }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts Processing GetAppDraftIconUploadResponse`() {
        val domain = GetAppDraftIconUploadResponse.Processing
        val proto = getAppDraftIconUploadResponse { processing = Empty.getDefaultInstance() }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts Succeeded GetAppDraftIconUploadResponse`() {
        val domain = GetAppDraftIconUploadResponse.Succeeded(
            AppDraftIcon(
                uri = HttpUri.fromString("https://example.com/icon.png").unwrap(),
                etag = "etag1",
            ),
        )
        val proto = getAppDraftIconUploadResponse {
            icon = appDraftIcon {
                uri = "https://example.com/icon.png"
                etag = "etag1"
            }
        }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts Failed GetAppDraftIconUploadResponse`() {
        val domain = GetAppDraftIconUploadResponse.Failed(InvalidPngError())
        val expectedErrorInfo = ErrorInfo.newBuilder()
            .setReason(ErrorReason.ERROR_REASON_INVALID_PNG.name)
            .setDomain("console.accrescent.app")
            .build()

        val proto = toProto(domain)
        val errorInfo = proto.error.detailsList.single().unpack(ErrorInfo::class.java)

        assertEquals(
            Code.INVALID_ARGUMENT to expectedErrorInfo,
            Code.forNumber(proto.error.code) to errorInfo,
        )
    }

    @Test
    fun `toProto correctly converts GetMyOrganizationResponse`() {
        val domain = GetMyOrganizationResponse("org1")
        val proto = getMyOrganizationResponse { organizationId = "org1" }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts GetOrganizationResponse`() {
        val domain = GetOrganizationResponse(
            Organization(
                id = "org1",
                publishedAppLimit = NonNegativeInt.new(2).unwrap(),
                publishedAppCount = NonNegativeInt.new(1).unwrap(),
                activeAppDraftLimit = NonNegativeInt.new(4).unwrap(),
                activeAppDraftCount = NonNegativeInt.new(3).unwrap(),
            )
        )
        val proto = getOrganizationResponse {
            organization = organization {
                id = "org1"
                publishedAppLimit = 2
                publishedAppCount = 1
                activeAppDraftLimit = 4
                activeAppDraftCount = 3
            }
        }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts GetSelfResponse`() {
        val domain = GetSelfResponse(User("user1", setOf(UserRole.REVIEWER, UserRole.PUBLISHER)))
        val proto = getSelfResponse {
            user = user {
                id = "user1"
                roles += listOf(UserRoleProto.USER_ROLE_REVIEWER, UserRoleProto.USER_ROLE_PUBLISHER)
            }
        }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts ListAppDraftSummariesResponse`() {
        val domain = ListAppDraftSummariesResponse(
            appDraftSummaries = listOf(
                AppDraftSummary(
                    id = "draft1",
                    name = Some("Example"),
                    iconUri = Some(HttpUri.fromString("https://example.com/icon.png").unwrap()),
                    appPackage = Some(
                        AppPackageSummary(
                            androidApplicationId = ApplicationId
                                .fromString("com.example.app")
                                .unwrap(),
                            versionName = VersionName.fromString("1.0.0").unwrap(),
                        ),
                    ),
                ),
            ),
            nextPageToken = Some("token1"),
        )
        val proto = listAppDraftSummariesResponse {
            appDraftSummaries += appDraftSummary {
                id = "draft1"
                name = "Example"
                iconUri = "https://example.com/icon.png"
                versionName = "1.0.0"
                androidApplicationId = "com.example.app"
            }
            nextPageToken = "token1"
        }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts UpdateAppDraftListingTextResponse`() {
        val domain = UpdateAppDraftListingTextResponse("etag1")
        val proto = updateAppDraftListingTextResponse { etag = "etag1" }

        assertEquals(proto, toProto(domain))
    }

    @Test
    fun `toProto correctly converts UploadAppDraftIconResponse`() {
        val domain = UploadAppDraftIconResponse(
            appDraftIconUploadId = "upload1",
            uploadUri = HttpUri.fromString("https://example.com/upload").unwrap(),
            uploadHeaders = mapOf("header1" to "value1", "header2" to "value2"),
        )
        val proto = uploadAppDraftIconResponse {
            appDraftIconUploadId = "upload1"
            uploadUri = "https://example.com/upload"
            uploadHeaders["header1"] = "value1"
            uploadHeaders["header2"] = "value2"
        }

        assertEquals(proto, toProto(domain))
    }
}
