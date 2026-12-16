// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.datastore2.vertx

import app.accrescent.server.core.NonEmptyString
import app.accrescent.server.core.NonNegativeInt
import app.accrescent.server.core.PositiveInt
import app.accrescent.server.core.ThrowableError
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.runOnVirtualThread
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.appstore.AppName
import app.accrescent.server.domain.appstore.AppShortDescription
import app.accrescent.server.domain.authn.ExternalUserId
import app.accrescent.server.domain.blob.BlobLocation
import app.accrescent.server.domain.blob.BlobService
import app.accrescent.server.domain.config.CloudSqlAuthn
import app.accrescent.server.domain.config.DataStoreConfig
import app.accrescent.server.domain.config.PostgresqlEndpoint
import app.accrescent.server.domain.config.PostgresqlPasswordCredentials
import app.accrescent.server.domain.crypto.Sha256Hash
import app.accrescent.server.domain.ports.driven.datastore2.AppDraftIconUploadApiView
import app.accrescent.server.domain.ports.driven.datastore2.AppDraftIconUploadResult
import app.accrescent.server.domain.ports.driven.datastore2.AppDraftListingTextApiView
import app.accrescent.server.domain.ports.driven.datastore2.AppDraftSummaryApiView
import app.accrescent.server.domain.ports.driven.datastore2.AppDraftSummarySortKey
import app.accrescent.server.domain.ports.driven.datastore2.DataStore
import app.accrescent.server.domain.ports.driven.datastore2.DataStoreError
import app.accrescent.server.domain.ports.driven.datastore2.DataStoreResult
import app.accrescent.server.domain.ports.driven.datastore2.HasPermissionRequest
import app.accrescent.server.domain.ports.driven.datastore2.OrgApiView
import app.accrescent.server.domain.ports.driven.datastore2.PendingAppDraftIconUploadView
import arrow.core.Either
import arrow.core.None
import arrow.core.Option
import arrow.core.Some
import arrow.core.left
import arrow.core.raise.Raise
import arrow.core.raise.either
import arrow.core.right
import io.vertx.core.Vertx
import io.vertx.jdbcclient.JDBCConnectOptions
import io.vertx.jdbcclient.JDBCPool
import io.vertx.sqlclient.Pool
import io.vertx.sqlclient.PoolOptions
import io.vertx.sqlclient.Row
import io.vertx.sqlclient.SqlConnection
import io.vertx.sqlclient.Tuple
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.FlywayException
import org.postgresql.util.PSQLState
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.sql.SQLException
import java.time.OffsetDateTime

/**
 * A PostgreSQL-backed application data store.
 *
 * @param vertx the Vert.x object to attach the database pool to.
 * @param config the configuration for connecting to the PostgreSQL database.
 */
class PostgresqlDataStore(vertx: Vertx, config: DataStoreConfig.Postgresql) : DataStore {
    private val jdbcUrl = run {
        val database = URLEncoder.encode(config.database.value, StandardCharsets.UTF_8)
        // Make SERIALIZABLE the default isolation level so that we don't need to set it in a
        // separate statement on each connection
        //
        // https://www.postgresql.org/docs/current/runtime-config-client.html#GUC-DEFAULT-TRANSACTION-ISOLATION
        val options = URLEncoder.encode(
            "-c default_transaction_isolation=serializable",
            StandardCharsets.UTF_8,
        )

        when (val endpoint = config.endpoint) {
            is PostgresqlEndpoint.Direct ->
                "jdbc:postgresql://${endpoint.host.value}:${endpoint.port.value}/$database" +
                        "?options=$options"

            // https://github.com/GoogleCloudPlatform/cloud-sql-jdbc-socket-factory/blob/128fda6a9ce4b4af99ab0f97686c21c58c3df95f/docs/jdbc.md#postgres-1
            is PostgresqlEndpoint.CloudSqlInstance -> {
                val instance = URLEncoder.encode(
                    endpoint.connectionName.value,
                    StandardCharsets.UTF_8,
                )
                val enableIamAuth = endpoint.authn is CloudSqlAuthn.Iam
                "jdbc:postgresql:///$database?options=$options" +
                        "&socketFactory=com.google.cloud.sql.postgres.SocketFactory" +
                        "&cloudSqlInstance=$instance" +
                        "&enableIamAuth=$enableIamAuth"
            }
        }
    }
    private val credentials = when (val endpoint = config.endpoint) {
        is PostgresqlEndpoint.Direct -> endpoint.credentials
        is PostgresqlEndpoint.CloudSqlInstance -> when (val authn = endpoint.authn) {
            is CloudSqlAuthn.Password -> authn.credentials
            // The connector ignores the password when using IAM authentication, but the driver
            // still requires it to be non-empty
            //
            // https://github.com/GoogleCloudPlatform/cloud-sql-jdbc-socket-factory/blob/128fda6a9ce4b4af99ab0f97686c21c58c3df95f/docs/jdbc.md#iam-authentication
            is CloudSqlAuthn.Iam ->
                PostgresqlPasswordCredentials(authn.user, IAM_PLACEHOLDER_PASSWORD)
        }
    }

    private val flyway = Flyway
        .configure()
        .dataSource(jdbcUrl, credentials.user.value, credentials.password.value)
        .locations("db/migration/postgresql2")
        .validateOnMigrate(true)
        .validateMigrationNaming(true)
        .load()
    private val pool: Pool = JDBCPool.pool(
        vertx,
        JDBCConnectOptions()
            .setJdbcUrl(jdbcUrl)
            .setUser(credentials.user.value)
            .setPassword(credentials.password.value)
            // Disable generated key retrieval so that `INSERT ... RETURNING` statements return
            // results as rows rather than generated keys. Disabling it also has the benefit of not
            // unnecessarily retrieving auto-generated keys / columns when not explicitly requested.
            .setAutoGeneratedKeys(false),
        PoolOptions(),
    )

    override suspend fun migrateToHead(): DataStoreResult<Unit> = runOnVirtualThread {
        try {
            flyway.migrate()
            Unit.right()
        } catch (e: FlywayException) {
            e.toDataStoreError().left()
        }
    }

    override suspend fun <T, E> runInTransaction(
        block: suspend Raise<E>.(DataStore.Transaction) -> T,
    ): DataStoreResult<Either<E, T>> {
        return pool.runInTransaction(Throwable::toDataStoreError) { connection ->
            block(PostgresqlTransaction(connection))
        }
    }

    /**
     * Closes the data store's connections to the database.
     */
    fun close(): DataStoreResult<Unit> {
        val close = pool.close()
        close.otherwiseEmpty().await()

        return if (close.failed()) {
            close.cause().toDataStoreError().left()
        } else {
            Unit.right()
        }
    }

    private companion object {
        private val IAM_PLACEHOLDER_PASSWORD = NonEmptyString.fromString("unused").unwrap()
    }
}

/**
 * A [DataStore.Transaction] for a [PostgresqlDataStore].
 *
 * @property connection the connection the transaction is running on.
 */
private class PostgresqlTransaction(
    private val connection: SqlConnection,
) : DataStore.Transaction() {
    override suspend fun appDraftHasIcon(appDraftId: String): DataStoreResult<Boolean> = either {
        connection
            .executeSingleQuery(
                "SELECT EXISTS(SELECT 1 FROM app_draft_icons WHERE app_draft_id = ?)",
                Tuple.of(appDraftId),
            )
            .requireValue<Boolean>(0)
    }

    override suspend fun completeAppDraftIconUpload(
        uploadId: String,
        result: AppDraftIconUploadResult,
    ): DataStoreResult<Unit> = either {
        val completeUpload = """
            WITH pending_upload AS (
                SELECT id, app_draft_id, destination_blob_id
                FROM app_draft_icon_uploads
                WHERE id = ? AND result IS NULL
            ),
            completed_upload AS (
                UPDATE app_draft_icon_uploads
                SET result = ?, destination_blob_id = NULL
                FROM pending_upload
                WHERE app_draft_icon_uploads.id = pending_upload.id
                RETURNING pending_upload.app_draft_id, pending_upload.destination_blob_id
            )
        """.trimIndent()
        when (result) {
            is AppDraftIconUploadResult.Succeeded -> connection.executeOptionalUpdate(
                """
                    $completeUpload,
                    committed_destination_blob AS (
                        UPDATE blobs
                        SET
                            status = 'committed',
                            app_draft_icon_upload_id = NULL,
                            icon_app_draft_id = completed_upload.app_draft_id
                        FROM completed_upload
                        WHERE blobs.id = completed_upload.destination_blob_id
                    )
                    INSERT INTO app_draft_icons (app_draft_id, blob_id, sha256)
                    SELECT app_draft_id, destination_blob_id, ? FROM completed_upload
                """.trimIndent(),
                Tuple.of(
                    uploadId,
                    result.toSql(),
                    result.iconSha256.digest().copyToByteArray(),
                ),
            )

            AppDraftIconUploadResult.InvalidPng,
            AppDraftIconUploadResult.InvalidImageDimensions -> connection.executeOptionalUpdate(
                """
                    $completeUpload
                    DELETE FROM blobs WHERE id IN (SELECT destination_blob_id FROM completed_upload)
                """.trimIndent(),
                Tuple.of(uploadId, result.toSql()),
            )
        }
    }

    override suspend fun countAppDraftsInOrg(
        organizationId: String,
    ): DataStoreResult<NonNegativeInt> = either {
        connection
            .executeSingleQuery(
                "SELECT CAST(COUNT(*) AS INTEGER) FROM app_drafts WHERE organization_id = ?",
                Tuple.of(organizationId),
            )
            .requireNonNegativeInt(0)
    }

    override suspend fun createAppDraft(
        appDraftId: String,
        organizationId: String,
        createTime: OffsetDateTime,
    ): DataStoreResult<Unit> = either {
        connection.executeSingleUpdate(
            "INSERT INTO app_drafts (id, organization_id, create_time) VALUES (?, ?, ?)",
            Tuple.of(appDraftId, organizationId, createTime),
        )
    }

    override suspend fun createAppDraftIconUpload(
        uploadId: String,
        appDraftId: String,
        source: BlobLocation,
        destinationBlobId: String,
        destination: BlobLocation,
        createTime: OffsetDateTime,
    ): DataStoreResult<Unit> = either {
        connection.executeUpdate(
            """
                WITH new_upload AS (
                    INSERT INTO app_draft_icon_uploads (
                        id,
                        app_draft_id,
                        create_time,
                        source_service,
                        source_bucket_name,
                        source_object_key,
                        destination_blob_id
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                )
                INSERT INTO blobs (
                    id,
                    create_time,
                    service,
                    bucket_name,
                    object_key,
                    status,
                    app_draft_icon_upload_id
                )
                VALUES (?, ?, ?, ?, ?, 'pending', ?)
            """.trimIndent(),
            Tuple.wrap(
                listOf(
                    uploadId,
                    appDraftId,
                    createTime,
                    source.service.toSql(),
                    source.bucketName,
                    source.objectKey,
                    destinationBlobId,
                    destinationBlobId,
                    createTime,
                    destination.service.toSql(),
                    destination.bucketName,
                    destination.objectKey,
                    uploadId,
                ),
            ),
        )
    }

    override suspend fun createAppDraftListingText(
        appDraftId: String,
        name: AppName,
        shortDescription: AppShortDescription,
    ): DataStoreResult<Option<String>> = either {
        connection.executeOptionalQuery(
            """
            INSERT INTO app_draft_listing_texts (app_draft_id, name, short_description)
            VALUES (?, ?, ?)
            ON CONFLICT (app_draft_id) DO NOTHING
            RETURNING etag
            """.trimIndent(),
            Tuple.of(appDraftId, name.value, shortDescription.value),
        )
            .map { it.requireValue<String>(0) }
    }

    override suspend fun createOrgWithOwner(
        organizationId: String,
        userId: String,
        externalUserId: ExternalUserId,
        createTime: OffsetDateTime
    ): DataStoreResult<Unit> = either {
        val githubUserId = when (externalUserId) {
            is ExternalUserId.Github -> externalUserId.userId
        }

        connection.executeSingleUpdate(
            """
                WITH new_organization AS (
                    INSERT INTO organizations (id, owner_user_id, create_time) VALUES (?, ?, ?)
                )
                INSERT INTO users (id, organization_id, create_time, github_user_id)
                VALUES (?, ?, ?, ?)
            """.trimIndent(),
            Tuple.of(
                organizationId,
                userId,
                createTime,
                userId,
                organizationId,
                createTime,
                githubUserId,
            ),
        )
    }

    override suspend fun createSession(
        idHash: Sha256Hash,
        userId: String,
        createTime: OffsetDateTime,
        expireTime: OffsetDateTime
    ): DataStoreResult<Unit> = either {
        connection.executeSingleUpdate(
            "INSERT INTO sessions (id_hash, user_id, create_time, expire_time) VALUES (?, ?, ?, ?)",
            Tuple.of(idHash.digest().copyToByteArray(), userId, createTime, expireTime),
        )
    }

    override suspend fun deleteActiveSession(
        idHash: Sha256Hash,
        currentTime: OffsetDateTime,
    ): DataStoreResult<Boolean> = either {
        connection.executeOptionalUpdate(
            "DELETE FROM sessions WHERE id_hash = ? AND expire_time > ?",
            Tuple.of(idHash.digest().copyToByteArray(), currentTime),
        )
    }

    override suspend fun deleteAppDraft(appDraftId: String): DataStoreResult<Unit> = either {
        connection.executeSingleUpdate(
            """
                WITH deleted_icon AS (
                    DELETE FROM app_draft_icons WHERE app_draft_id = ? RETURNING blob_id
                ),
                deleted_upload AS (
                    DELETE FROM app_draft_icon_uploads
                    WHERE app_draft_id = ?
                    RETURNING destination_blob_id
                ),
                deleted_blobs AS (
                    DELETE FROM blobs
                    WHERE id IN (
                        SELECT blob_id FROM deleted_icon
                        UNION ALL SELECT destination_blob_id FROM deleted_upload
                    )
                )
                DELETE FROM app_drafts WHERE id = ?
            """.trimIndent(),
            Tuple.of(appDraftId, appDraftId, appDraftId),
        )
    }

    override suspend fun deleteAppDraftIconUploadByAppDraftId(
        appDraftId: String,
    ): DataStoreResult<Unit> = either {
        connection.executeUpdate(
            """
                WITH deleted_upload AS (
                    DELETE FROM app_draft_icon_uploads
                    WHERE app_draft_id = ?
                    RETURNING destination_blob_id
                )
                DELETE FROM blobs WHERE id IN (SELECT destination_blob_id FROM deleted_upload)
            """.trimIndent(),
            Tuple.of(appDraftId),
        )
    }

    override suspend fun findAppDraftIconUploadApiViewById(
        uploadId: String,
    ): DataStoreResult<Option<AppDraftIconUploadApiView>> = either {
        connection.executeOptionalQuery(
            """
                SELECT
                    app_draft_icon_uploads.result,
                    app_draft_icon_uploads.source_service,
                    app_draft_icon_uploads.source_bucket_name,
                    app_draft_icon_uploads.source_object_key,
                    icon_blobs.service,
                    icon_blobs.bucket_name,
                    icon_blobs.object_key,
                    app_draft_icons.etag
                FROM app_draft_icon_uploads
                LEFT JOIN app_draft_icons
                ON app_draft_icons.app_draft_id = app_draft_icon_uploads.app_draft_id
                LEFT JOIN blobs AS icon_blobs ON icon_blobs.id = app_draft_icons.blob_id
                WHERE app_draft_icon_uploads.id = ?
            """.trimIndent(),
            Tuple.of(uploadId),
        )
            .map {
                when (val result = it.getSafeValue<String>(0).getOrNull()) {
                    null -> AppDraftIconUploadApiView.Pending(it.requireBlobLocation(1))
                    "succeeded" -> AppDraftIconUploadApiView.Succeeded(
                        iconLocation = it.requireBlobLocation(4),
                        iconEtag = it.requireValue<String>(7),
                    )

                    "invalid_png" -> AppDraftIconUploadApiView.InvalidPng
                    "invalid_image_dimensions" -> AppDraftIconUploadApiView.InvalidImageDimensions
                    else -> raise(
                        DataStoreError.IllegalState()
                            .causedBy(UnknownAppDraftIconUploadResult(0, result)),
                    )
                }
            }
    }

    override suspend fun findAppDraftListingTextApiViewByAppDraftId(
        appDraftId: String,
    ): DataStoreResult<Option<AppDraftListingTextApiView>> = either {
        connection.executeOptionalQuery(
            "SELECT name, short_description, etag FROM app_draft_listing_texts WHERE app_draft_id = ?",
            Tuple.of(appDraftId),
        )
            .map {
                AppDraftListingTextApiView(
                    name = it.requireValue<String>(0),
                    shortDescription = it.requireValue<String>(1),
                    etag = it.requireValue<String>(2),
                )
            }
    }

    override suspend fun findOrgApiViewById(
        organizationId: String,
    ): DataStoreResult<Option<OrgApiView>> = either {
        connection.executeOptionalQuery(
            """
                SELECT
                    id,
                    (
                        SELECT CAST(COUNT(*) AS INTEGER)
                        FROM app_drafts
                        WHERE organization_id = organizations.id
                    )
                FROM organizations
                WHERE id = ?
            """.trimIndent(),
            Tuple.of(organizationId),
        )
            .map {
                OrgApiView(
                    id = it.requireValue<String>(0),
                    // Apps aren't stored yet, so organizations never have any published
                    publishedAppCount = NonNegativeInt.MIN_VALUE,
                    // App drafts can't be reviewed yet, so all of them are active
                    activeAppDraftCount = it.requireNonNegativeInt(1),
                )
            }
    }

    override suspend fun findOrgIdByOwnerUserId(
        userId: String,
    ): DataStoreResult<Option<String>> = either {
        connection.executeOptionalQuery(
            "SELECT id FROM organizations WHERE owner_user_id = ?",
            Tuple.of(userId),
        )
            .map { it.requireValue<String>(0) }
    }

    override suspend fun findPendingAppDraftIconUploadBySource(
        source: BlobLocation,
    ): DataStoreResult<Option<PendingAppDraftIconUploadView>> = either {
        connection.executeOptionalQuery(
            """
                SELECT
                    app_draft_icon_uploads.id,
                    destination_blobs.service,
                    destination_blobs.bucket_name,
                    destination_blobs.object_key
                FROM app_draft_icon_uploads
                JOIN blobs AS destination_blobs
                ON destination_blobs.id = app_draft_icon_uploads.destination_blob_id
                WHERE app_draft_icon_uploads.source_service = ?
                AND app_draft_icon_uploads.source_bucket_name = ?
                AND app_draft_icon_uploads.source_object_key = ?
            """.trimIndent(),
            Tuple.of(source.service.toSql(), source.bucketName, source.objectKey),
        )
            .map {
                PendingAppDraftIconUploadView(
                    id = it.requireValue<String>(0),
                    destination = it.requireBlobLocation(1),
                )
            }
    }

    override suspend fun findUnreferencedBlobLocations(
        locations: List<BlobLocation>,
    ): DataStoreResult<Set<BlobLocation>> = either {
        if (locations.isEmpty()) {
            return@either emptySet()
        }

        connection
            .executeQuery(
                """
                    SELECT locations.service, locations.bucket_name, locations.object_key
                    FROM (VALUES ${blobLocationValues(locations.size)})
                        AS locations (service, bucket_name, object_key)
                    WHERE NOT EXISTS (
                        SELECT 1
                        FROM blobs
                        WHERE blobs.service = locations.service
                        AND blobs.bucket_name = locations.bucket_name
                        AND blobs.object_key = locations.object_key
                    )
                """.trimIndent(),
                Tuple.wrap(
                    locations.flatMap { listOf(it.service.toSql(), it.bucketName, it.objectKey) },
                ),
            )
            .map { it.requireBlobLocation(0) }
            .toSet()
    }

    override suspend fun findUserIdByActiveSessionIdHash(
        sessionIdHash: Sha256Hash,
        currentTime: OffsetDateTime,
    ): DataStoreResult<Option<String>> = either {
        connection.executeOptionalQuery(
            "SELECT user_id FROM sessions WHERE id_hash = ? AND expire_time > ?",
            Tuple.of(sessionIdHash.digest().copyToByteArray(), currentTime),
        )
            .map { it.requireValue<String>(0) }
    }

    override suspend fun findUserIdByExternalUserId(
        externalUserId: ExternalUserId,
    ): DataStoreResult<Option<String>> = either {
        val githubUserId = when (externalUserId) {
            is ExternalUserId.Github -> externalUserId.userId
        }

        connection.executeOptionalQuery(
            "SELECT id FROM users WHERE github_user_id = ?",
            Tuple.of(githubUserId),
        )
            .map { it.requireValue<String>(0) }
    }

    override suspend fun hasPermission(
        request: HasPermissionRequest,
    ): DataStoreResult<Boolean> = either {
        val sql = when (request) {
            is HasPermissionRequest.CreateAppDraft,
            is HasPermissionRequest.ViewAppDrafts,
            is HasPermissionRequest.ViewOrganization ->
                "SELECT EXISTS(SELECT 1 FROM organizations WHERE id = ? AND owner_user_id = ?)"

            is HasPermissionRequest.DeleteAppDraft,
            is HasPermissionRequest.EditAppDraftListing,
            is HasPermissionRequest.ViewAppDraft ->
                """
                SELECT EXISTS(
                    SELECT 1
                    FROM app_drafts
                    JOIN organizations ON organizations.id = app_drafts.organization_id
                    WHERE app_drafts.id = ? AND organizations.owner_user_id = ?
                )
                """.trimIndent()

            is HasPermissionRequest.ViewAppDraftIconUpload ->
                """
                SELECT EXISTS(
                    SELECT 1
                    FROM app_draft_icon_uploads
                    JOIN app_drafts ON app_drafts.id = app_draft_icon_uploads.app_draft_id
                    JOIN organizations ON organizations.id = app_drafts.organization_id
                    WHERE app_draft_icon_uploads.id = ? AND organizations.owner_user_id = ?
                )
                """.trimIndent()
        }

        connection
            .executeSingleQuery(sql, Tuple.of(request.resourceId, request.subjectId))
            .requireValue<Boolean>(0)
    }

    override suspend fun listAppDraftSummaryApiViewsInOrg(
        organizationId: String,
        maxResults: PositiveInt,
        after: Option<AppDraftSummarySortKey>,
    ): DataStoreResult<List<AppDraftSummaryApiView>> = either {
        val rows = when (after) {
            is None -> connection.executeQuery(
                """
                    SELECT
                        app_drafts.id,
                        app_draft_listing_texts.name,
                        blobs.service,
                        blobs.bucket_name,
                        blobs.object_key,
                        app_drafts.create_time
                    FROM app_drafts
                    LEFT JOIN app_draft_listing_texts
                    ON app_draft_listing_texts.app_draft_id = app_drafts.id
                    LEFT JOIN app_draft_icons ON app_draft_icons.app_draft_id = app_drafts.id
                    LEFT JOIN blobs ON blobs.id = app_draft_icons.blob_id
                    WHERE app_drafts.organization_id = ?
                    ORDER BY app_drafts.create_time DESC, app_drafts.id DESC
                    LIMIT ?
                """.trimIndent(),
                Tuple.of(organizationId, maxResults.value),
            )

            is Some -> connection.executeQuery(
                """
                    SELECT
                        app_drafts.id,
                        app_draft_listing_texts.name,
                        blobs.service,
                        blobs.bucket_name,
                        blobs.object_key,
                        app_drafts.create_time
                    FROM app_drafts
                    LEFT JOIN app_draft_listing_texts
                    ON app_draft_listing_texts.app_draft_id = app_drafts.id
                    LEFT JOIN app_draft_icons ON app_draft_icons.app_draft_id = app_drafts.id
                    LEFT JOIN blobs ON blobs.id = app_draft_icons.blob_id
                    WHERE app_drafts.organization_id = ?
                    AND (app_drafts.create_time, app_drafts.id) < (?, ?)
                    ORDER BY app_drafts.create_time DESC, app_drafts.id DESC
                    LIMIT ?
                """.trimIndent(),
                Tuple.of(organizationId, after.value.createTime, after.value.id, maxResults.value),
            )
        }

        rows.map {
            AppDraftSummaryApiView(
                id = it.requireValue<String>(0),
                name = it.getSafeValue<String>(1),
                iconLocation = if ((2..4).all { i -> it.getValue(i) == null }) {
                    None
                } else {
                    Some(it.requireBlobLocation(2))
                },
                createTime = it.requireValue<OffsetDateTime>(5),
            )
        }
    }

    override suspend fun updateAppDraftListingText(
        appDraftId: String,
        etag: String,
        name: Option<AppName>,
        shortDescription: Option<AppShortDescription>,
    ): DataStoreResult<Option<String>> = either {
        connection.executeOptionalQuery(
            """
            UPDATE app_draft_listing_texts
            SET name = COALESCE(?, name), short_description = COALESCE(?, short_description)
            WHERE app_draft_id = ?
            AND etag = ?
            RETURNING etag
            """.trimIndent(),
            Tuple.of(
                name.map { it.value }.getOrNull(),
                shortDescription.map { it.value }.getOrNull(),
                appDraftId,
                etag,
            ),
        )
            .map { it.requireValue<String>(0) }
    }
}

/**
 * Executes a query which may return any number of rows.
 *
 * Shorthand for [executeQuery] using PostgreSQL's error mapping.
 *
 * @param sql the SQL query to execute.
 * @param params the query's parameters.
 * @return the rows returned by the query.
 */
context(_: Raise<DataStoreError>)
private suspend fun SqlConnection.executeQuery(sql: String, params: Tuple): List<Row> {
    return executeQuery(sql, params, Throwable::toDataStoreError)
}

/**
 * Executes a query which should return at most one row.
 *
 * Shorthand for [executeOptionalQuery] using PostgreSQL's error mapping.
 *
 * @param sql the SQL query to execute.
 * @param params the query's parameters.
 * @return the row returned by the query, or [None] if it returned no rows.
 */
context(_: Raise<DataStoreError>)
private suspend fun SqlConnection.executeOptionalQuery(sql: String, params: Tuple): Option<Row> {
    return executeOptionalQuery(sql, params, Throwable::toDataStoreError)
}

/**
 * Executes a query which should return exactly one row.
 *
 * Shorthand for [executeSingleQuery] using PostgreSQL's error mapping.
 *
 * @param sql the SQL query to execute.
 * @param params the query's parameters.
 * @return the row returned by the query.
 */
context(_: Raise<DataStoreError>)
private suspend fun SqlConnection.executeSingleQuery(sql: String, params: Tuple): Row {
    return executeSingleQuery(sql, params, Throwable::toDataStoreError)
}

/**
 * Executes a statement which may affect any number of rows.
 *
 * Shorthand for [executeUpdate] using PostgreSQL's error mapping.
 *
 * @param sql the SQL statement to execute.
 * @param params the statement's parameters.
 * @return the number of rows the statement affected.
 */
context(_: Raise<DataStoreError>)
private suspend fun SqlConnection.executeUpdate(sql: String, params: Tuple): Int {
    return executeUpdate(sql, params, Throwable::toDataStoreError)
}

/**
 * Executes a query which should affect at most one row.
 *
 * Shorthand for [executeOptionalUpdate] using PostgreSQL's error mapping.
 *
 * @param sql the SQL statement to execute.
 * @param params the statement's parameters.
 * @return whether the statement affected a row.
 */
context(_: Raise<DataStoreError>)
private suspend fun SqlConnection.executeOptionalUpdate(sql: String, params: Tuple): Boolean {
    return executeOptionalUpdate(sql, params, Throwable::toDataStoreError)
}

/**
 * Executes a query which should affect exactly one row.
 *
 * Shorthand for [executeSingleUpdate] using PostgreSQL's error mapping.
 *
 * @param sql the SQL statement to execute.
 * @param params the statement's parameters.
 */
context(_: Raise<DataStoreError>)
private suspend fun SqlConnection.executeSingleUpdate(sql: String, params: Tuple) {
    executeSingleUpdate(sql, params, Throwable::toDataStoreError)
}

/**
 * Converts this blob service into its SQL representation.
 */
private fun BlobService.toSql(): String {
    return when (this) {
        BlobService.GCS -> "gcs"
        BlobService.LOCAL -> "local"
    }
}

/**
 * Converts this app draft icon upload result into its SQL representation.
 */
private fun AppDraftIconUploadResult.toSql(): String {
    return when (this) {
        is AppDraftIconUploadResult.Succeeded -> "succeeded"
        AppDraftIconUploadResult.InvalidPng -> "invalid_png"
        AppDraftIconUploadResult.InvalidImageDimensions -> "invalid_image_dimensions"
    }
}

/**
 * Builds a `VALUES` list of blob locations, e.g., `(?, ?, ?), (?, ?, ?)`.
 *
 * @param count the number of row values to build.
 * @return the row values, separated by commas.
 */
private fun blobLocationValues(count: Int): String {
    return List(count) { "(?, ?, ?)" }.joinToString()
}

/**
 * Gets a required blob location from consecutive row values.
 *
 * The values must have the order of service, then bucket name, then object key.
 *
 * Raises [DataStoreError.IllegalState] if any of the values are `null` or of the wrong type, or if
 * the service is not a known blob service.
 *
 * @param columnIndex the index of the column containing the blob's service.
 * @return the blob location fetched from the database.
 */
context(_: Raise<DataStoreError>)
private fun Row.requireBlobLocation(columnIndex: Int): BlobLocation {
    return BlobLocation(
        service = requireBlobService(columnIndex),
        bucketName = requireValue<String>(columnIndex + 1),
        objectKey = requireValue<String>(columnIndex + 2),
    )
}

/**
 * Gets a required blob service from its SQL representation.
 *
 * Raises [DataStoreError.IllegalState] if the value is `null`, of the wrong type, or not a known
 * blob service.
 *
 * @param columnIndex the index of the column containing the blob service.
 * @return the blob service fetched from the database.
 */
context(raise: Raise<DataStoreError>)
private fun Row.requireBlobService(columnIndex: Int): BlobService {
    return when (val value = requireValue<String>(columnIndex)) {
        "gcs" -> BlobService.GCS
        "local" -> BlobService.LOCAL
        else -> raise.raise(
            DataStoreError.IllegalState().causedBy(UnknownBlobService(columnIndex, value)),
        )
    }
}

/**
 * The SQL states PostgreSQL reports for statements which would violate a constraint.
 */
private val CONSISTENCY_VIOLATION_SQL_STATES = setOf(
    PSQLState.CHECK_VIOLATION,
    PSQLState.FOREIGN_KEY_VIOLATION,
    PSQLState.NOT_NULL_VIOLATION,
    PSQLState.UNIQUE_VIOLATION,
)
    .map(PSQLState::getState)

/**
 * The SQL states PostgreSQL reports when a transaction can't be serialized with other concurrent
 * transactions.
 */
private val SERIALIZATION_FAILURE_SQL_STATES = setOf(
    PSQLState.DEADLOCK_DETECTED,
    PSQLState.SERIALIZATION_FAILURE,
)
    .map(PSQLState::getState)

/**
 * Converts this throwable into its corresponding [DataStoreError].
 */
private fun Throwable.toDataStoreError(): DataStoreError {
    val error = when ((this as? SQLException)?.sqlState) {
        in CONSISTENCY_VIOLATION_SQL_STATES -> DataStoreError.ConsistencyViolation()
        in SERIALIZATION_FAILURE_SQL_STATES -> DataStoreError.SerializationFailure()
        else -> DataStoreError.Unknown()
    }

    return error.causedBy(ThrowableError(this))
}
