// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.domain.uploadevent

import app.accrescent.server.adapters.driven.blobstorage2.LocalBlobStorage
import app.accrescent.server.adapters.driven.datastore2.vertx.MemoryDataStore
import app.accrescent.server.adapters.driven.randomsource.DeterministicRandomSource
import app.accrescent.server.adapters.driven.timestampsource.FixedTimestampSource
import app.accrescent.server.core.Bytes
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.IdGenerator
import app.accrescent.server.domain.api.authn.AuthenticationApiImpl
import app.accrescent.server.domain.api.console2.ConsoleApiImpl
import app.accrescent.server.domain.authn.ExternalUserId
import app.accrescent.server.domain.blob.BlobVersion
import app.accrescent.server.domain.config.SessionLifetime
import app.accrescent.server.domain.file.TempFileFactory
import app.accrescent.server.domain.ports.driven.datastore2.DataStore
import app.accrescent.server.domain.ports.driving.api.console2.AppDraftSummary
import app.accrescent.server.domain.ports.driving.api.console2.CallContext
import app.accrescent.server.domain.ports.driving.api.console2.ConsoleApi
import app.accrescent.server.domain.ports.driving.api.console2.CreateAppDraftRequest
import app.accrescent.server.domain.ports.driving.api.console2.ListAppDraftSummariesRequest
import app.accrescent.server.domain.ports.driving.api.console2.UploadAppDraftIconRequest
import app.accrescent.server.domain.ports.driving.uploadevent.UploadEventProcessor
import app.accrescent.server.httpGet
import app.accrescent.server.httpPut
import app.accrescent.server.pngImage
import arrow.core.None
import arrow.core.Some
import arrow.core.right
import io.vertx.core.Vertx
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.AutoClose
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class UploadEventProcessorImplTest {
    @TempDir
    private lateinit var tempDir: Path

    @AutoClose
    private val blobStorage =
        LocalBlobStorage.start(DeterministicRandomSource(), FixedTimestampSource()).unwrap()

    @Test
    suspend fun `processAppDraftIconUpload sets valid icon as app draft's icon`() {
        withMigratedDataStore { dataStore ->
            val env = createTestEnvironment(dataStore, blobStorage, tempDir)
            val png = pngImage()
            env.uploadIcon(png)

            env.processor.processAppDraftIconUpload(env.awaitUploadEvent()).unwrap()
            val iconUri = env.appDraftSummary().iconUri.unwrap()
            val [_, icon] = httpGet(iconUri)

            assertEquals(png, icon)
        }
    }

    @Test
    suspend fun `processAppDraftIconUpload does not set invalid icon as app draft's icon`() {
        withMigratedDataStore { dataStore ->
            val env = createTestEnvironment(dataStore, blobStorage, tempDir)
            env.uploadIcon(Bytes("not a PNG".encodeToByteArray()))

            env.processor.processAppDraftIconUpload(env.awaitUploadEvent()).unwrap()
            val summary = env.appDraftSummary()

            assertEquals(None, summary.iconUri)
        }
    }

    @Test
    suspend fun `processAppDraftIconUpload is idempotent`() {
        withMigratedDataStore { dataStore ->
            val env = createTestEnvironment(dataStore, blobStorage, tempDir)
            val png = pngImage()
            env.uploadIcon(png)
            val version = env.awaitUploadEvent()
            env.processor.processAppDraftIconUpload(version).unwrap()

            val result = env.processor.processAppDraftIconUpload(version)
            val [_, icon] = httpGet(env.appDraftSummary().iconUri.unwrap())

            assertEquals(Unit.right() to png, result to icon)
        }
    }

    @Test
    suspend fun `processAppDraftIconUpload ignores upload replaced by newer upload`() {
        withMigratedDataStore { dataStore ->
            val env = createTestEnvironment(dataStore, blobStorage, tempDir)
            env.uploadIcon(pngImage())
            val replacedVersion = env.awaitUploadEvent()
            env.consoleApi
                .uploadAppDraftIcon(env.context, UploadAppDraftIconRequest(env.appDraftId))
                .unwrap()

            val result = env.processor.processAppDraftIconUpload(replacedVersion)
            val summary = env.appDraftSummary()

            assertEquals(Unit.right() to None, result to summary.iconUri)
        }
    }

    @Test
    suspend fun `processAppDraftIconUpload leaves upload pending when uploaded version is missing`() {
        withMigratedDataStore { dataStore ->
            val env = createTestEnvironment(dataStore, blobStorage, tempDir)
            env.uploadIcon(pngImage())
            val uploaded = env.awaitUploadEvent()
            env.processor
                .processAppDraftIconUpload(uploaded.copy(generation = uploaded.generation + 1))
                .unwrap()

            env.processor.processAppDraftIconUpload(uploaded).unwrap()
            val iconUri = env.appDraftSummary().iconUri

            assertTrue(iconUri.isSome())
        }
    }

    private companion object {
        private const val ICON_UPLOAD_BUCKET_NAME = "icon-uploads"
        private const val PRIVATE_BUCKET_NAME = "private"

        private val vertx = Vertx.vertx()

        @AfterAll
        @JvmStatic
        fun closeVertx() {
            vertx.close().await()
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

        /**
         * Creates a test environment with a console API, an upload event processor, and a
         * signed-in user who owns an app draft.
         *
         * @param tempDirectory the directory the upload event processor creates temporary files in.
         */
        private suspend fun createTestEnvironment(
            dataStore: DataStore,
            blobStorage: LocalBlobStorage,
            tempDirectory: Path,
        ): TestEnvironment {
            val consoleApi = ConsoleApiImpl(
                dataStore = dataStore,
                blobStorage = blobStorage,
                idGenerator = IdGenerator(DeterministicRandomSource()),
                timestampSource = FixedTimestampSource(),
                adminExternalUserId = ExternalUserId.Github(1),
                appDraftIconUploadBucketName = ICON_UPLOAD_BUCKET_NAME,
                privateBucketName = PRIVATE_BUCKET_NAME,
            )
            val context = signIn(dataStore)
            val organizationId = consoleApi.getMyOrganization(context).unwrap().organizationId
            val appDraftId = consoleApi
                .createAppDraft(context, CreateAppDraftRequest(organizationId))
                .unwrap()
                .appDraftId

            return TestEnvironment(
                blobStorage = blobStorage,
                consoleApi = consoleApi,
                processor = UploadEventProcessorImpl(
                    dataStore = dataStore,
                    blobStorage = blobStorage,
                    tempFileFactory = TempFileFactory(tempDirectory),
                ),
                context = context,
                organizationId = organizationId,
                appDraftId = appDraftId,
            )
        }

        /**
         * Signs a new user up, creates a login session, and returns the necessary context to make
         * calls as the new user.
         */
        private suspend fun signIn(dataStore: DataStore): CallContext {
            val authenticationApi = AuthenticationApiImpl(
                dataStore = dataStore,
                idGenerator = IdGenerator(DeterministicRandomSource()),
                sessionLifetime = SessionLifetime.parse("24h").unwrap(),
                timestampSource = FixedTimestampSource(),
            )
            val sessionId =
                authenticationApi.createSession(ExternalUserId.Github(1)).unwrap().sessionId

            return CallContext(Some(sessionId))
        }
    }

    private class TestEnvironment(
        val blobStorage: LocalBlobStorage,
        val consoleApi: ConsoleApi,
        val processor: UploadEventProcessor,
        val context: CallContext,
        val organizationId: String,
        val appDraftId: String,
    ) {
        suspend fun uploadIcon(png: Bytes) {
            (val uploadUri, val uploadHeaders) = consoleApi
                .uploadAppDraftIcon(context, UploadAppDraftIconRequest(appDraftId))
                .unwrap()
            httpPut(uploadUri, png, uploadHeaders)
        }

        suspend fun awaitUploadEvent(): BlobVersion {
            return blobStorage.uploadEvents.receive()
        }

        suspend fun appDraftSummary(): AppDraftSummary {
            return consoleApi
                .listAppDraftSummaries(
                    context,
                    ListAppDraftSummariesRequest(organizationId, None, None),
                )
                .unwrap()
                .appDraftSummaries
                .single()
        }
    }
}
