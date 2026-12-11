// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.api.console2

import app.accrescent.server.CLIENT_ERROR_STATUSES
import app.accrescent.server.UNIX_EPOCH
import app.accrescent.server.adapters.driven.blobstorage2.LocalBlobStorage
import app.accrescent.server.adapters.driven.datastore2.vertx.MemoryDataStore
import app.accrescent.server.adapters.driven.randomsource.DeterministicRandomSource
import app.accrescent.server.adapters.driven.timestampsource.FixedTimestampSource
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.NonNegativeInt
import app.accrescent.server.core.PositiveInt
import app.accrescent.server.core.unwrap
import app.accrescent.server.core.unwrap2
import app.accrescent.server.core.unwrapErr
import app.accrescent.server.domain.IdGenerator
import app.accrescent.server.domain.api.authn.AuthenticationApiImpl
import app.accrescent.server.domain.appstore.AppName
import app.accrescent.server.domain.appstore.AppShortDescription
import app.accrescent.server.domain.authn.ExternalUserId
import app.accrescent.server.domain.config.SessionLifetime
import app.accrescent.server.domain.file.TempFileFactory
import app.accrescent.server.domain.ports.driven.blobstorage2.BlobStorage
import app.accrescent.server.domain.ports.driven.datastore2.DataStore
import app.accrescent.server.domain.ports.driven.timestampsource.TimestampSource
import app.accrescent.server.domain.ports.driving.api.console2.ActiveAppDraftLimitExceededError
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftIconAlreadyExistsError
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftListingText
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftListingTextAlreadyExistsError
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftSummary
import app.accrescent.server.domain.ports.driving.api.console2.CallContext
import app.accrescent.server.domain.ports.driving.api.console2.ConsoleApi
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftListingTextRequest
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftRequest
import app.accrescent.server.domain.ports.driving.api.console2.DeleteAppDraftRequest
import app.accrescent.server.domain.ports.driving.api.console2.EtagMismatchError
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftDetailsRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftDetailsResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftIconUploadRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetAppDraftIconUploadResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetMyOrganizationResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetOrganizationRequest
import app.accrescent.server.domain.ports.driving.api.console2.GetOrganizationResponse
import app.accrescent.server.domain.ports.driving.api.console2.GetSelfResponse
import app.accrescent.server.domain.ports.driving.api.console2.InsufficientPermissionError
import app.accrescent.server.domain.ports.driving.api.console2.InvalidImageDimensionsError
import app.accrescent.server.domain.ports.driving.api.console2.InvalidPageTokenError
import app.accrescent.server.domain.ports.driving.api.console2.InvalidPngError
import app.accrescent.server.domain.ports.driving.api.console2.ListAppDraftSummariesRequest
import app.accrescent.server.domain.ports.driving.api.console2.ListAppDraftSummariesResponse
import app.accrescent.server.domain.ports.driving.api.console2.Organization
import app.accrescent.server.domain.ports.driving.api.console2.UnauthenticatedError
import app.accrescent.server.domain.ports.driving.api.console2.UpdateAppDraftListingTextRequest
import app.accrescent.server.domain.ports.driving.api.console2.UploadAppDraftIconRequest
import app.accrescent.server.domain.ports.driving.api.console2.User
import app.accrescent.server.domain.ports.driving.api.console2.UserRole
import app.accrescent.server.domain.uploadevent.UploadEventProcessorImpl
import app.accrescent.server.httpGet
import app.accrescent.server.httpPut
import app.accrescent.server.impl.v1.ListAppDraftSummariesPageToken
import app.accrescent.server.impl.v1.listAppDraftSummariesPageToken
import app.accrescent.server.pngImage
import arrow.core.None
import arrow.core.Some
import com.google.protobuf.timestamp
import io.vertx.core.Vertx
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertInstanceOf
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.net.HttpURLConnection
import java.nio.file.Path
import kotlin.io.encoding.Base64

class ConsoleApiImplTest {
    @TempDir
    private lateinit var tempDir: Path

    @AutoClose
    private val blobStorage =
        LocalBlobStorage.start(DeterministicRandomSource(), FixedTimestampSource()).unwrap()

    @Test
    suspend fun `createAppDraft returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.createAppDraft(
                CallContext(None),
                CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `createAppDraft returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
            }
                .unwrap2()
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.createAppDraft(context, CreateAppDraftRequest("org2"))

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `createAppDraft returns ActiveAppDraftLimitExceeded when attempting to create more than 3 app drafts in org`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val request = CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU")
            repeat(3) { consoleApi.createAppDraft(context, request).unwrap() }

            val response = consoleApi.createAppDraft(context, request)

            assertInstanceOf<ActiveAppDraftLimitExceededError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `createAppDraftListingText returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.createAppDraftListingText(
                CallContext(None),
                CreateAppDraftListingTextRequest("draft1", APP_NAME, SHORT_DESCRIPTION),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `createAppDraftListingText returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val idGenerator = IdGenerator(DeterministicRandomSource())
            val context = signIn(dataStore, idGenerator = idGenerator)
            val otherContext = signIn(
                dataStore = dataStore,
                externalUserId = ExternalUserId.Github(2),
                idGenerator = idGenerator,
            )
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val otherOrganizationId = consoleApi
                .getMyOrganization(otherContext)
                .unwrap()
                .organizationId
            val otherAppDraftId = consoleApi
                .createAppDraft(otherContext, CreateAppDraftRequest(otherOrganizationId))
                .unwrap()
                .appDraftId

            val response = consoleApi.createAppDraftListingText(
                context,
                CreateAppDraftListingTextRequest(otherAppDraftId, APP_NAME, SHORT_DESCRIPTION),
            )

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `createAppDraftListingText returns AppDraftListingTextAlreadyExists when app draft already has listing text`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val request = CreateAppDraftListingTextRequest(appDraftId, APP_NAME, SHORT_DESCRIPTION)
            consoleApi.createAppDraftListingText(context, request).unwrap()

            val response = consoleApi.createAppDraftListingText(context, request)

            assertInstanceOf<AppDraftListingTextAlreadyExistsError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `deleteAppDraft returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.deleteAppDraft(
                CallContext(None),
                DeleteAppDraftRequest("draft_1uMy9o9BqyoxomLjIEbctU"),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `deleteAppDraft returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
                tx.createAppDraft("draft2", "org2", UNIX_EPOCH).bind()
            }
                .unwrap2()
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.deleteAppDraft(context, DeleteAppDraftRequest("draft2"))

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `deleteAppDraft deletes app draft for authorized request`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val organizationId = "org_1uMy9o9BqyoxomLjIEbctU"
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest(organizationId))
                .unwrap()
                .appDraftId

            consoleApi.deleteAppDraft(context, DeleteAppDraftRequest(appDraftId)).unwrap()
            val response = consoleApi.getOrganization(context, GetOrganizationRequest(organizationId))

            assertEquals(
                NonNegativeInt.MIN_VALUE,
                response.unwrap().organization.activeAppDraftCount,
            )
        }
    }

    @Test
    suspend fun `getAppDraftDetails returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getAppDraftDetails(
                CallContext(None),
                GetAppDraftDetailsRequest("draft1"),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getAppDraftDetails returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val idGenerator = IdGenerator(DeterministicRandomSource())
            val context = signIn(dataStore, idGenerator = idGenerator)
            val otherContext = signIn(
                dataStore = dataStore,
                externalUserId = ExternalUserId.Github(2),
                idGenerator = idGenerator,
            )
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val otherOrganizationId = consoleApi
                .getMyOrganization(otherContext)
                .unwrap()
                .organizationId
            val otherAppDraftId = consoleApi
                .createAppDraft(otherContext, CreateAppDraftRequest(otherOrganizationId))
                .unwrap()
                .appDraftId

            val response = consoleApi.getAppDraftDetails(
                context,
                GetAppDraftDetailsRequest(otherAppDraftId),
            )

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getAppDraftDetails returns no listing text for app draft without listing text`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId

            val response = consoleApi.getAppDraftDetails(
                context,
                GetAppDraftDetailsRequest(appDraftId),
            )

            assertEquals(GetAppDraftDetailsResponse(None), response.unwrap())
        }
    }

    @Test
    suspend fun `getAppDraftDetails returns listing text for app draft with listing text`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val etag = consoleApi
                .createAppDraftListingText(
                    context,
                    CreateAppDraftListingTextRequest(appDraftId, APP_NAME, SHORT_DESCRIPTION),
                )
                .unwrap()
                .etag

            val response =
                consoleApi.getAppDraftDetails(context, GetAppDraftDetailsRequest(appDraftId))

            assertEquals(
                GetAppDraftDetailsResponse(
                    Some(AppDraftListingText(APP_NAME.value, SHORT_DESCRIPTION.value, etag)),
                ),
                response.unwrap(),
            )
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getAppDraftIconUpload(
                CallContext(None),
                GetAppDraftIconUploadRequest("upload1"),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val idGenerator = IdGenerator(DeterministicRandomSource())
            val context = signIn(dataStore, idGenerator = idGenerator)
            val otherContext = signIn(
                dataStore = dataStore,
                externalUserId = ExternalUserId.Github(2),
                idGenerator = idGenerator,
            )
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val otherOrganizationId = consoleApi
                .getMyOrganization(otherContext)
                .unwrap()
                .organizationId
            val otherAppDraftId = consoleApi
                .createAppDraft(otherContext, CreateAppDraftRequest(otherOrganizationId))
                .unwrap()
                .appDraftId
            val otherUploadId = consoleApi
                .uploadAppDraftIcon(otherContext, UploadAppDraftIconRequest(otherAppDraftId))
                .unwrap()
                .appDraftIconUploadId

            val response = consoleApi.getAppDraftIconUpload(
                context,
                GetAppDraftIconUploadRequest(otherUploadId),
            )

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns InsufficientPermission for non-existent upload`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response =
                consoleApi.getAppDraftIconUpload(context, GetAppDraftIconUploadRequest("upload1"))

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns AwaitingUpload when icon has not been uploaded`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val uploadId = consoleApi
                .uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))
                .unwrap()
                .appDraftIconUploadId

            val response =
                consoleApi.getAppDraftIconUpload(context, GetAppDraftIconUploadRequest(uploadId))

            assertEquals(GetAppDraftIconUploadResponse.AwaitingUpload, response.unwrap())
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns Processing when uploaded icon has not been processed`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            (val appDraftIconUploadId, val uploadUri, val uploadHeaders) = consoleApi
                .uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))
                .unwrap()
            httpPut(uploadUri, pngImage(), uploadHeaders)

            val response = consoleApi.getAppDraftIconUpload(
                context,
                GetAppDraftIconUploadRequest(appDraftIconUploadId),
            )

            assertEquals(GetAppDraftIconUploadResponse.Processing, response.unwrap())
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns icon URI of successful upload`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val png = pngImage()
            val uploadId =
                setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, png)

            val response =
                consoleApi.getAppDraftIconUpload(context, GetAppDraftIconUploadRequest(uploadId))
            val succeeded =
                assertInstanceOf<GetAppDraftIconUploadResponse.Succeeded>(response.unwrap())
            val [_, icon] = httpGet(succeeded.icon.uri)

            assertEquals(png, icon)
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns same icon etag for icons with same content`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val [first, second] = List(2) {
                val appDraftId = consoleApi
                    .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                    .unwrap()
                    .appDraftId
                val png = pngImage()
                val uploadId =
                    setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, png)

                getIconEtag(consoleApi, context, uploadId)
            }

            assertEquals(first, second)
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns different icon etags for icons with different content`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val [first, second] = List(2) { seed ->
                val appDraftId = consoleApi
                    .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                    .unwrap()
                    .appDraftId
                val png = pngImage(seed = seed)
                val uploadId =
                    setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, png)

                getIconEtag(consoleApi, context, uploadId)
            }

            assertNotEquals(first, second)
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns InvalidPng for upload which is not a PNG`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val notPng = Bytes("not a PNG".encodeToByteArray())
            val uploadId =
                setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, notPng)

            val response =
                consoleApi.getAppDraftIconUpload(context, GetAppDraftIconUploadRequest(uploadId))

            val failed = assertInstanceOf<GetAppDraftIconUploadResponse.Failed>(response.unwrap())
            assertInstanceOf<InvalidPngError>(failed.error)
        }
    }

    @Test
    suspend fun `getAppDraftIconUpload returns InvalidImageDimensions for PNG with incorrect dimensions`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val png = pngImage(width = 256, height = 256)
            val uploadId =
                setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, png)

            val response =
                consoleApi.getAppDraftIconUpload(context, GetAppDraftIconUploadRequest(uploadId))

            val failed = assertInstanceOf<GetAppDraftIconUploadResponse.Failed>(response.unwrap())
            assertInstanceOf<InvalidImageDimensionsError>(failed.error)
        }
    }

    @Test
    suspend fun `getMyOrganization returns Unauthenticated when not given a session ID`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getMyOrganization(CallContext(None))

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getMyOrganization returns Unauthenticated when session does not exist`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getMyOrganization(CallContext(Some("session1")))

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getMyOrganization returns Unauthenticated when session is expired`() {
        withMigratedDataStore { dataStore ->
            val signInTime = FixedTimestampSource().now()
            val context = signIn(dataStore, timestampSource = FixedTimestampSource(signInTime))
            val consoleApi = makeConsoleApi(
                dataStore = dataStore,
                blobStorage = blobStorage,
                timestampSource = FixedTimestampSource(signInTime.plusDays(2)),
            )

            val response = consoleApi.getMyOrganization(context)

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getMyOrganization returns user's organization when authenticated`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getMyOrganization(context)

            assertEquals(
                GetMyOrganizationResponse("org_1uMy9o9BqyoxomLjIEbctU"),
                response.unwrap(),
            )
        }
    }

    @Test
    suspend fun `getOrganization returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
            }
                .unwrap2()
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getOrganization(context, GetOrganizationRequest("org2"))

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getOrganization returns organization for authorized request`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getOrganization(
                context,
                GetOrganizationRequest("org_1uMy9o9BqyoxomLjIEbctU"),
            )

            assertEquals(
                GetOrganizationResponse(
                    Organization(
                        id = "org_1uMy9o9BqyoxomLjIEbctU",
                        publishedAppLimit = NonNegativeInt.new(1).unwrap(),
                        publishedAppCount = NonNegativeInt.MIN_VALUE,
                        activeAppDraftLimit = NonNegativeInt.new(3).unwrap(),
                        activeAppDraftCount = NonNegativeInt.MIN_VALUE,
                    ),
                ),
                response.unwrap(),
            )
        }
    }

    @Test
    suspend fun `getOrganization returns organization's accurate active app draft count`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val organizationId = "org_1uMy9o9BqyoxomLjIEbctU"
            repeat(2) {
                consoleApi.createAppDraft(context, CreateAppDraftRequest(organizationId)).unwrap()
            }

            val response = consoleApi.getOrganization(context, GetOrganizationRequest(organizationId))

            assertEquals(
                NonNegativeInt.new(2).unwrap(),
                response.unwrap().organization.activeAppDraftCount,
            )
        }
    }

    @Test
    suspend fun `getSelf returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getSelf(CallContext(None))

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `getSelf returns user with no roles when user is not the admin`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            dataStore.runInTransaction { tx ->
                tx.createOrgWithOwner("org2", "user2", ExternalUserId.Github(2), UNIX_EPOCH).bind()
            }
                .unwrap2()
            val consoleApi = makeConsoleApi(dataStore, blobStorage, admin = ExternalUserId.Github(2))

            val response = consoleApi.getSelf(context)

            assertEquals(
                GetSelfResponse(User("u_7Vg3AgHSuhCI6g3btbAESz", emptySet())),
                response.unwrap(),
            )
        }
    }

    @Test
    suspend fun `getSelf returns user with reviewer and publisher roles when user is the admin`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.getSelf(context)

            assertEquals(
                GetSelfResponse(
                    User(
                        id = "u_7Vg3AgHSuhCI6g3btbAESz",
                        roles = setOf(UserRole.REVIEWER, UserRole.PUBLISHER),
                    ),
                ),
                response.unwrap(),
            )
        }
    }

    @Test
    suspend fun `listAppDraftSummaries returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.listAppDraftSummaries(
                CallContext(None),
                ListAppDraftSummariesRequest("org_1uMy9o9BqyoxomLjIEbctU", None, None),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `listAppDraftSummaries returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val idGenerator = IdGenerator(DeterministicRandomSource())
            val context = signIn(dataStore, idGenerator = idGenerator)
            val otherContext = signIn(
                dataStore = dataStore,
                externalUserId = ExternalUserId.Github(2),
                idGenerator = idGenerator,
            )
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val otherOrganizationId = consoleApi
                .getMyOrganization(otherContext)
                .unwrap()
                .organizationId

            val response = consoleApi.listAppDraftSummaries(
                context,
                ListAppDraftSummariesRequest(otherOrganizationId, None, None),
            )

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @ParameterizedTest
    @MethodSource("invalidListAppDraftSummariesPageTokens")
    suspend fun `listAppDraftSummaries returns InvalidPageToken for invalid page token`(
        pageToken: String,
    ) {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.listAppDraftSummaries(
                context,
                ListAppDraftSummariesRequest("org_1uMy9o9BqyoxomLjIEbctU", None, Some(pageToken)),
            )

            assertInstanceOf<InvalidPageTokenError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `listAppDraftSummaries returns icon URI of app draft with icon`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val organizationId = "org_1uMy9o9BqyoxomLjIEbctU"
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest(organizationId))
                .unwrap()
                .appDraftId
            val png = pngImage()
            setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, png)

            val response = consoleApi.listAppDraftSummaries(
                context,
                ListAppDraftSummariesRequest(organizationId, None, None),
            )
            val iconUri = response.unwrap().appDraftSummaries.single().iconUri
            val [_, icon] = httpGet(iconUri.unwrap())

            assertEquals(png, icon)
        }
    }

    @Test
    suspend fun `listAppDraftSummaries returns next page token when page is full`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val organizationId = "org_1uMy9o9BqyoxomLjIEbctU"
            consoleApi.createAppDraft(context, CreateAppDraftRequest(organizationId)).unwrap()

            val response = consoleApi.listAppDraftSummaries(
                context,
                ListAppDraftSummariesRequest(
                    organizationId = organizationId,
                    pageSize = Some(PositiveInt.new(1).unwrap()),
                    pageToken = None,
                ),
            )

            assertTrue(response.unwrap().nextPageToken.isSome())
        }
    }

    @Test
    suspend fun `listAppDraftSummaries returns next page when given valid page token`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val organizationId = "org_1uMy9o9BqyoxomLjIEbctU"
            val appDraftIds = List(3) {
                consoleApi
                    .createAppDraft(context, CreateAppDraftRequest(organizationId))
                    .unwrap()
                    .appDraftId
            }
            val pageSize = Some(PositiveInt.new(2).unwrap())
            val firstPage = consoleApi
                .listAppDraftSummaries(
                    context,
                    ListAppDraftSummariesRequest(organizationId, pageSize, None),
                )
                .unwrap()
            val remainingAppDraftId =
                (appDraftIds - firstPage.appDraftSummaries.map { it.id }.toSet()).single()

            val response = consoleApi.listAppDraftSummaries(
                context,
                ListAppDraftSummariesRequest(organizationId, pageSize, firstPage.nextPageToken),
            )

            assertEquals(
                ListAppDraftSummariesResponse(
                    appDraftSummaries = listOf(
                        AppDraftSummary(remainingAppDraftId, None, None, None),
                    ),
                    nextPageToken = None,
                ),
                response.unwrap(),
            )
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.updateAppDraftListingText(
                CallContext(None),
                UpdateAppDraftListingTextRequest("draft1", "etag1", Some(NEW_APP_NAME), None),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val idGenerator = IdGenerator(DeterministicRandomSource())
            val context = signIn(dataStore, idGenerator = idGenerator)
            val otherContext = signIn(
                dataStore = dataStore,
                externalUserId = ExternalUserId.Github(2),
                idGenerator = idGenerator,
            )
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val otherOrganizationId = consoleApi
                .getMyOrganization(otherContext)
                .unwrap()
                .organizationId
            val otherAppDraftId = consoleApi
                .createAppDraft(otherContext, CreateAppDraftRequest(otherOrganizationId))
                .unwrap()
                .appDraftId
            val etag = consoleApi
                .createAppDraftListingText(
                    otherContext,
                    CreateAppDraftListingTextRequest(otherAppDraftId, APP_NAME, SHORT_DESCRIPTION),
                )
                .unwrap()
                .etag

            val response = consoleApi.updateAppDraftListingText(
                context,
                UpdateAppDraftListingTextRequest(otherAppDraftId, etag, Some(NEW_APP_NAME), None),
            )

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns EtagMismatch when etag is not current`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val staleEtag = consoleApi
                .createAppDraftListingText(
                    context,
                    CreateAppDraftListingTextRequest(appDraftId, APP_NAME, SHORT_DESCRIPTION),
                )
                .unwrap()
                .etag
            consoleApi
                .updateAppDraftListingText(
                    context,
                    UpdateAppDraftListingTextRequest(appDraftId, staleEtag, Some(NEW_APP_NAME), None),
                )
                .unwrap()

            val response = consoleApi.updateAppDraftListingText(
                context,
                UpdateAppDraftListingTextRequest(
                    appDraftId = appDraftId,
                    etag = staleEtag,
                    name = None,
                    shortDescription = Some(NEW_SHORT_DESCRIPTION),
                ),
            )

            assertInstanceOf<EtagMismatchError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `updateAppDraftListingText returns EtagMismatch for app draft without listing text`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId

            val response = consoleApi.updateAppDraftListingText(
                context,
                UpdateAppDraftListingTextRequest(appDraftId, "etag1", Some(NEW_APP_NAME), None),
            )

            assertInstanceOf<EtagMismatchError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `updateAppDraftListingText updates listing text for authorized request with current etag`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val etag = consoleApi
                .createAppDraftListingText(
                    context,
                    CreateAppDraftListingTextRequest(appDraftId, APP_NAME, SHORT_DESCRIPTION),
                )
                .unwrap()
                .etag

            val newEtag = consoleApi
                .updateAppDraftListingText(
                    context,
                    UpdateAppDraftListingTextRequest(appDraftId, etag, Some(NEW_APP_NAME), None),
                )
                .unwrap()
                .etag
            val details = consoleApi
                .getAppDraftDetails(context, GetAppDraftDetailsRequest(appDraftId))
                .unwrap()

            assertEquals(
                GetAppDraftDetailsResponse(
                    Some(AppDraftListingText(NEW_APP_NAME.value, SHORT_DESCRIPTION.value, newEtag)),
                ),
                details,
            )
        }
    }


    @Test
    suspend fun `uploadAppDraftIcon returns Unauthenticated for unauthenticated request`() {
        withMigratedDataStore { dataStore ->
            val consoleApi = makeConsoleApi(dataStore, blobStorage)

            val response = consoleApi.uploadAppDraftIcon(
                CallContext(None),
                UploadAppDraftIconRequest("draft1"),
            )

            assertInstanceOf<UnauthenticatedError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `uploadAppDraftIcon returns InsufficientPermission for unauthorized request`() {
        withMigratedDataStore { dataStore ->
            val idGenerator = IdGenerator(DeterministicRandomSource())
            val context = signIn(dataStore, idGenerator = idGenerator)
            val otherContext = signIn(
                dataStore = dataStore,
                externalUserId = ExternalUserId.Github(2),
                idGenerator = idGenerator,
            )
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val otherOrganizationId = consoleApi
                .getMyOrganization(otherContext)
                .unwrap()
                .organizationId
            val otherAppDraftId = consoleApi
                .createAppDraft(otherContext, CreateAppDraftRequest(otherOrganizationId))
                .unwrap()
                .appDraftId

            val response =
                consoleApi.uploadAppDraftIcon(context, UploadAppDraftIconRequest(otherAppDraftId))

            assertInstanceOf<InsufficientPermissionError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `uploadAppDraftIcon returns AppDraftIconAlreadyExists when app draft already has icon`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId
            val png = pngImage()
            setIcon(dataStore, blobStorage, consoleApi, context, appDraftId, tempDir, png)

            val response =
                consoleApi.uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))

            assertInstanceOf<AppDraftIconAlreadyExistsError>(response.unwrapErr())
        }
    }

    @Test
    suspend fun `uploadAppDraftIcon returns upload URI accepting icon upload with upload headers`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId

            (val uploadUri, val uploadHeaders) = consoleApi
                .uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))
                .unwrap()
            val status = httpPut(uploadUri, pngImage(), uploadHeaders)

            assertEquals(HttpURLConnection.HTTP_OK, status)
        }
    }

    @Test
    suspend fun `uploadAppDraftIcon returns upload URI rejecting upload larger than 1 MiB`() {
        withMigratedDataStore { dataStore ->
            val context = signIn(dataStore)
            val consoleApi = makeConsoleApi(dataStore, blobStorage)
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest("org_1uMy9o9BqyoxomLjIEbctU"))
                .unwrap()
                .appDraftId

            (val uploadUri, val uploadHeaders) = consoleApi
                .uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))
                .unwrap()
            val status = httpPut(uploadUri, Bytes(ByteArray(1_048_577)), uploadHeaders)

            assertTrue(status in CLIENT_ERROR_STATUSES, "unexpected status $status")
        }
    }

    private companion object {
        private const val ICON_UPLOAD_BUCKET_NAME = "icon-uploads"
        private const val PRIVATE_BUCKET_NAME = "private"

        private val vertx = Vertx.vertx()
        private val APP_NAME = AppName.fromString("SecureChat").unwrap()
        private val SHORT_DESCRIPTION = AppShortDescription.fromString("Secure texting").unwrap()
        private val NEW_APP_NAME = AppName.fromString("SecureChat Pro").unwrap()
        private val NEW_SHORT_DESCRIPTION =
            AppShortDescription.fromString("Secure texting for everyone").unwrap()

        @JvmStatic
        private fun invalidListAppDraftSummariesPageTokens(): List<String> {
            val validCreateTime = timestamp { seconds = 0 }

            return listOf(
                // Invalid base64
                "!",
                // Invalid protobuf
                Base64.UrlSafe.encode(byteArrayOf(-1)),
                // Missing create time
                encodePageToken(listAppDraftSummariesPageToken { lastAppDraftId = "draft1" }),
                // Missing app draft ID
                encodePageToken(
                    listAppDraftSummariesPageToken { lastAppDraftCreateTime = validCreateTime },
                ),
                // Create time before 0001-01-01T00:00:00Z
                encodePageToken(
                    listAppDraftSummariesPageToken {
                        lastAppDraftCreateTime = timestamp { seconds = -62_135_596_801 }
                        lastAppDraftId = "draft1"
                    },
                ),
                // Create time after 9999-12-31T23:59:59.999999999Z
                encodePageToken(
                    listAppDraftSummariesPageToken {
                        lastAppDraftCreateTime = timestamp { seconds = 253_402_300_800 }
                        lastAppDraftId = "draft1"
                    },
                ),
                // Negative nanos
                encodePageToken(
                    listAppDraftSummariesPageToken {
                        lastAppDraftCreateTime = timestamp { nanos = -1 }
                        lastAppDraftId = "draft1"
                    },
                ),
                // Nanos more than 999,999,999
                encodePageToken(
                    listAppDraftSummariesPageToken {
                        lastAppDraftCreateTime = timestamp { nanos = 1_000_000_000 }
                        lastAppDraftId = "draft1"
                    }
                ),
            )
        }

        private fun encodePageToken(token: ListAppDraftSummariesPageToken): String {
            return Base64.UrlSafe.encode(token.toByteArray())
        }

        @AfterAll
        @JvmStatic
        fun closeVertx() {
            vertx.close().await()
        }

        /**
         * Uploads an icon for an app draft and processes it, making it the app draft's icon if
         * it's valid.
         *
         * @return the ID of the icon upload.
         */
        private suspend fun setIcon(
            dataStore: DataStore,
            blobStorage: LocalBlobStorage,
            consoleApi: ConsoleApi,
            context: CallContext,
            appDraftId: String,
            tempDirectory: Path,
            png: Bytes,
        ): String {
            (val appDraftIconUploadId, val uploadUri, val uploadHeaders) = consoleApi
                .uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))
                .unwrap()
            httpPut(uploadUri, png, uploadHeaders)
            UploadEventProcessorImpl(
                dataStore = dataStore,
                blobStorage = blobStorage,
                tempFileFactory = TempFileFactory(tempDirectory),
            )
                .processAppDraftIconUpload(blobStorage.uploadEvents.receive())
                .unwrap()

            return appDraftIconUploadId
        }

        /**
         * Gets the etag of the icon produced by a successful icon upload.
         */
        private suspend fun getIconEtag(
            consoleApi: ConsoleApi,
            context: CallContext,
            uploadId: String,
        ): String {
            val response = consoleApi
                .getAppDraftIconUpload(context, GetAppDraftIconUploadRequest(uploadId))
                .unwrap()

            return assertInstanceOf<GetAppDraftIconUploadResponse.Succeeded>(response).icon.etag
        }

        private suspend fun withMigratedDataStore(block: suspend (DataStore) -> Unit) {
            val dataStore = MemoryDataStore(vertx)
            try {
                dataStore.migrateToHead().unwrap()
                block(dataStore)
            } finally {
                dataStore.close().unwrap()
            }
        }

        private fun makeConsoleApi(
            dataStore: DataStore,
            blobStorage: BlobStorage,
            timestampSource: TimestampSource = FixedTimestampSource(),
            admin: ExternalUserId = ExternalUserId.Github(1),
        ): ConsoleApi {
            return ConsoleApiImpl(
                dataStore = dataStore,
                blobStorage = blobStorage,
                idGenerator = IdGenerator(DeterministicRandomSource()),
                timestampSource = timestampSource,
                adminExternalUserId = admin,
                appDraftIconUploadBucketName = ICON_UPLOAD_BUCKET_NAME,
                privateBucketName = PRIVATE_BUCKET_NAME,
            )
        }

        /**
         * Signs a new user up, creates a login session, and returns the necessary context to make
         * calls as the new user.
         */
        private suspend fun signIn(
            dataStore: DataStore,
            timestampSource: TimestampSource = FixedTimestampSource(),
            externalUserId: ExternalUserId = ExternalUserId.Github(1),
            idGenerator: IdGenerator = IdGenerator(DeterministicRandomSource()),
        ): CallContext {
            val authenticationApi = AuthenticationApiImpl(
                dataStore = dataStore,
                idGenerator = idGenerator,
                sessionLifetime = SessionLifetime.parse("24h").unwrap(),
                timestampSource = timestampSource,
            )
            val sessionId = authenticationApi.createSession(externalUserId).unwrap().sessionId

            return CallContext(Some(sessionId))
        }
    }
}