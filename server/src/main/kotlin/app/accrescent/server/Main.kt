// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server

import app.accrescent.server.adapters.driven.blobstorage2.GcsBlobStorage
import app.accrescent.server.adapters.driven.blobstorage2.LocalBlobStorage
import app.accrescent.server.adapters.driven.cfgloader.SmallRyeConfigLoader
import app.accrescent.server.adapters.driven.datastore2.vertx.MemoryDataStore
import app.accrescent.server.adapters.driven.datastore2.vertx.PostgresqlDataStore
import app.accrescent.server.adapters.driven.randomsource.SecureRandomSource
import app.accrescent.server.adapters.driven.secretvault.SecretManagerSecretVault
import app.accrescent.server.adapters.driven.timestampsource.SystemTimestampSource
import app.accrescent.server.adapters.driving.api.vertx.ApiVerticle
import app.accrescent.server.adapters.driving.task.PeriodicTask
import app.accrescent.server.adapters.driving.uploadevent.LocalUploadEventProcessor
import app.accrescent.server.adapters.driving.uploadevent.pubsub.PubSubUploadEventProcessor
import app.accrescent.server.domain.IdGenerator
import app.accrescent.server.domain.api.authn.AuthenticationApiImpl
import app.accrescent.server.domain.api.console2.ConsoleApiImpl
import app.accrescent.server.domain.config.BlobStorageConfig
import app.accrescent.server.domain.config.DataStoreConfig
import app.accrescent.server.domain.file.TempFileFactory
import app.accrescent.server.domain.statesync.StateSynchronizerImpl
import app.accrescent.server.domain.uploadevent.UploadEventProcessorImpl
import arrow.core.getOrElse
import arrow.core.right
import io.netty.util.NetUtil
import io.vertx.core.DeploymentOptions
import io.vertx.core.Vertx
import io.vertx.core.VertxOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.lang.invoke.MethodHandles
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.util.function.Supplier
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val LOCAL_APP_DRAFT_ICON_UPLOAD_BUCKET_NAME = "app-draft-icon-uploads"
private const val LOCAL_PRIVATE_BUCKET_NAME = "private"
private const val SECRET_MANAGER_VAULT_NAME = "secret-manager"
private const val VERSION = "0.16.0"

private val BLOB_SYNC_INTERVAL = 4.hours
private val LOCAL_UPLOAD_EVENT_RETRY_DELAY = 1.seconds

// Declared at the top level so that log messages show the correct class
private val logger = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass())

// Use runBlocking rather than a `suspend main` so that main() resumes on the main thread instead of
// whichever thread ran the last suspending call, e.g., a virtual thread from runOnVirtualThread
fun main() = runBlocking {
    // Load configuration
    val config = SecretManagerSecretVault()
        .use { SmallRyeConfigLoader(mapOf(SECRET_MANAGER_VAULT_NAME to it)).loadConfig() }
        .getOrElse {
            logger.error("Failed to load configuration: {}", it)
            exitProcess(1)
        }

    // Set up the data store
    val vertx = Vertx.vertx()
    val [dataStore, closeDataStore] = when (val dataStoreConfig = config.dataStore) {
        DataStoreConfig.Memory -> MemoryDataStore(vertx).let { it to it::close }
        is DataStoreConfig.Postgresql ->
            PostgresqlDataStore(vertx, dataStoreConfig).let { it to it::close }
    }
    dataStore.migrateToHead().getOrElse {
        logger.error("Failed migrating database to latest schema: {}", it)
        exitProcess(1)
    }

    // Set up blob storage and start receiving its upload events
    val randomSource = SecureRandomSource()
    val timestampSource = SystemTimestampSource()
    val tempFileFactory = TempFileFactory(config.tempFiles.directory)
    val [appDraftIconUploadBucketName, privateBucketName] =
        when (val blobStorageConfig = config.blobStorage) {
            BlobStorageConfig.Local ->
                LOCAL_APP_DRAFT_ICON_UPLOAD_BUCKET_NAME to LOCAL_PRIVATE_BUCKET_NAME

            is BlobStorageConfig.Gcs ->
                blobStorageConfig.appDraftIconUploadBucket.value to
                        blobStorageConfig.privateBucket.value
        }
    val [blobStorage, closeBlobStorage, stopUploadEventReceiver] =
        when (val blobStorageConfig = config.blobStorage) {
            BlobStorageConfig.Local -> {
                val blobStorage = LocalBlobStorage.start(randomSource, timestampSource).getOrElse {
                    logger.error("Failed to set up local blob storage: {}", it)
                    exitProcess(1)
                }
                val processor = LocalUploadEventProcessor.start(
                    dispatcher = Dispatchers.Default,
                    blobStorage = blobStorage,
                    uploadEventProcessor =
                        UploadEventProcessorImpl(dataStore, blobStorage, tempFileFactory),
                    appDraftIconUploadBucketName = appDraftIconUploadBucketName,
                    retryDelay = LOCAL_UPLOAD_EVENT_RETRY_DELAY,
                )
                Triple(blobStorage, blobStorage::close, suspend { processor.stop().right() })
            }

            is BlobStorageConfig.Gcs -> {
                val blobStorage = GcsBlobStorage.new().getOrElse {
                    logger.error("Failed to set up Cloud Storage: {}", it)
                    exitProcess(1)
                }
                val processor = PubSubUploadEventProcessor.start(
                    uploadEventProcessor =
                        UploadEventProcessorImpl(dataStore, blobStorage, tempFileFactory),
                    appDraftIconUploadSubscription =
                        blobStorageConfig.appDraftIconUploadSubscription.value,
                )
                    .getOrElse {
                        logger.error("Failed to start receiving upload events: {}", it)
                        exitProcess(1)
                    }
                Triple(blobStorage, blobStorage::close, processor::stop)
            }
        }

    // Set up the domain APIs
    val authenticationApi = AuthenticationApiImpl(
        dataStore = dataStore,
        idGenerator = IdGenerator(randomSource),
        sessionLifetime = config.authn.session.lifetime,
        timestampSource = timestampSource,
    )
    val consoleApi = ConsoleApiImpl(
        dataStore = dataStore,
        blobStorage = blobStorage,
        idGenerator = IdGenerator(randomSource),
        timestampSource = timestampSource,
        adminExternalUserId = config.authz.adminExternalUserId,
        appDraftIconUploadBucketName = appDraftIconUploadBucketName,
        privateBucketName = privateBucketName,
    )

    // Start deleting orphaned objects periodically
    val stateSynchronizer = StateSynchronizerImpl(
        dataStore = dataStore,
        blobStorage = blobStorage,
        bucketName = privateBucketName,
    )
    val blobSyncScheduler = PeriodicTask.start(
        dispatcher = Dispatchers.Default,
        period = BLOB_SYNC_INTERVAL,
        task = stateSynchronizer::deleteOrphanedObjects,
    )

    // Start the HTTP server
    val deployment = vertx.deployVerticle(
        Supplier {
            ApiVerticle(
                serverConfig = config.server,
                authnConfig = config.authn,
                authenticationApi = authenticationApi,
                consoleApi = consoleApi,
                randomSource = randomSource,
            )
        },
        // The default is to use only one of the event loops, so ensure we use all of them
        DeploymentOptions().setInstances(VertxOptions.DEFAULT_EVENT_LOOP_POOL_SIZE),
    )
    val deploymentId = deployment.otherwiseEmpty().await() ?: run {
        logger.error("Failed to start the server", deployment.cause())
        exitProcess(1)
    }

    // Register a shutdown hook for graceful shutdown
    try {
        Runtime.getRuntime().addShutdownHook(
            Thread {
                logger.info("Shutting down the server")

                val undeploy = vertx.undeploy(deploymentId)
                undeploy.otherwiseEmpty().await()
                if (undeploy.failed()) {
                    logger.error("Failed to stop the HTTP server cleanly", undeploy.cause())
                }

                runBlocking {
                    blobSyncScheduler.stop()
                    stopUploadEventReceiver().getOrElse {
                        logger.error("Failed to stop receiving upload events cleanly: {}", it)
                    }
                }

                closeBlobStorage()

                closeDataStore().getOrElse {
                    logger.error("Failed to close the data store cleanly: {}", it)
                }

                val close = vertx.close()
                close.otherwiseEmpty().await()
                if (close.failed()) {
                    logger.error("Failed to close Vert.x cleanly", close.cause())
                }

                logger.info("Server shut down")
            },
        )
    } catch (_: IllegalStateException) {
        // The JVM is already shutting down, so there's nothing for us to do
        return@runBlocking
    }

    logger.info(
        "Accrescent server {} started on {} in {}",
        VERSION,
        InetSocketAddress(config.server.address, config.server.port.value.toInt())
            .let(NetUtil::toSocketAddressString),
        ManagementFactory.getRuntimeMXBean().uptime.milliseconds,
    )
}
