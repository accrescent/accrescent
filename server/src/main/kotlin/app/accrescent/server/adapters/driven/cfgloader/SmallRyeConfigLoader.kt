// SPDX-FileCopyrightText: © 2026 Logan Magee
//
// SPDX-License-Identifier: AGPL-3.0-only

package app.accrescent.server.adapters.driven.cfgloader

import app.accrescent.server.core.Error
import app.accrescent.server.core.NonEmptyString
import app.accrescent.server.core.TcpPort
import app.accrescent.server.core.causedBy
import app.accrescent.server.core.runOnVirtualThread
import app.accrescent.server.core.unwrap
import app.accrescent.server.domain.authn.ExternalUserId
import app.accrescent.server.domain.config.ApplicationConfig
import app.accrescent.server.domain.config.AuthnConfig
import app.accrescent.server.domain.config.AuthzConfig
import app.accrescent.server.domain.config.BlobStorageConfig
import app.accrescent.server.domain.config.CloudSqlAuthn
import app.accrescent.server.domain.config.DataStoreConfig
import app.accrescent.server.domain.config.GithubAuthnConfig
import app.accrescent.server.domain.config.PostgresqlEndpoint
import app.accrescent.server.domain.config.PostgresqlPasswordCredentials
import app.accrescent.server.domain.config.ServerConfig
import app.accrescent.server.domain.config.SessionConfig
import app.accrescent.server.domain.config.SessionLifetime
import app.accrescent.server.domain.config.ShutdownTimeout
import app.accrescent.server.domain.config.TempFilesConfig
import app.accrescent.server.domain.ports.driven.cfgloader.ConfigLoadError
import app.accrescent.server.domain.ports.driven.cfgloader.ConfigLoader
import app.accrescent.server.domain.ports.driven.secretvault.SecretVault
import app.accrescent.server.domain.uri.HttpUri
import arrow.core.Either
import arrow.core.None
import arrow.core.Option
import arrow.core.Some
import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.either
import io.smallrye.config.Converters
import io.smallrye.config.SecretKeysHandler
import io.smallrye.config.SmallRyeConfig
import io.smallrye.config.SmallRyeConfigBuilder
import org.eclipse.microprofile.config.spi.Converter
import java.net.InetAddress
import java.nio.file.Path

private const val SERVER_ADDRESS_PROPERTY = "server.address"
private const val SERVER_PORT_PROPERTY = "server.port"
private const val SERVER_SHUTDOWN_TIMEOUT_PROPERTY = "server.shutdown-timeout"
private const val AUTHN_GITHUB_CLIENT_ID_PROPERTY = "authn.github.client-id"
private const val AUTHN_GITHUB_CLIENT_SECRET_PROPERTY = "authn.github.client-secret"
private const val AUTHN_GITHUB_REDIRECT_URI_PROPERTY = "authn.github.redirect-uri"
private const val AUTHN_SESSION_LIFETIME_PROPERTY = "authn.session.lifetime"
private const val AUTHZ_ADMIN_GITHUB_USER_ID_PROPERTY = "authz.admin.github-user-id"
private const val DATASTORE_BACKEND_PROPERTY = "datastore.backend"
private const val DATASTORE_HOST_PROPERTY = "datastore.host"
private const val DATASTORE_PORT_PROPERTY = "datastore.port"
private const val DATASTORE_DATABASE_PROPERTY = "datastore.database"
private const val DATASTORE_USER_PROPERTY = "datastore.user"
private const val DATASTORE_PASSWORD_PROPERTY = "datastore.password"
private const val DATASTORE_CLOUD_SQL_INSTANCE_PROPERTY = "datastore.cloud-sql.instance"
private const val DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY = "datastore.cloud-sql.iam-authn"
private const val BLOBSTORAGE_BACKEND_PROPERTY = "blobstorage.backend"
private const val BLOBSTORAGE_APP_DRAFT_ICON_UPLOADS_BUCKET_PROPERTY =
    "blobstorage.app-draft-icon-uploads.bucket"
private const val BLOBSTORAGE_APP_DRAFT_ICON_UPLOADS_PUB_SUB_SUBSCRIPTION_PROPERTY =
    "blobstorage.app-draft-icon-uploads.pub-sub-subscription"
private const val BLOBSTORAGE_PRIVATE_BUCKET_PROPERTY = "blobstorage.private-bucket"
private const val TEMPFILES_DIRECTORY_PROPERTY = "tempfiles.directory"

private const val DEFAULT_DATASTORE_CLOUD_SQL_IAM_AUTHN = false

/**
 * A configuration loader which loads via
 * [SmallRye Config](https://smallrye.io/smallrye-config/Latest/).
 *
 * The loader sources config values from SmallRye Config's
 * [default config sources](https://smallrye.io/smallrye-config/Latest/config/getting-started/#config-sources).
 *
 * Config values can reference secrets stored in the vaults provided by [secretVaults] via
 * [secret expressions](https://smallrye.io/smallrye-config/Latest/config/secret-keys/), where
 * `handler` is a key into [secretVaults] and `value` is the secret name passed to
 * [SecretVault.getSecret].
 *
 * @param secretVaults the secret vaults to allow secret retrieval from, keyed by their secret
 * handler names.
 */
class SmallRyeConfigLoader(private val secretVaults: Map<String, SecretVault>) : ConfigLoader {
    override suspend fun loadConfig(): Either<ConfigLoadError, ApplicationConfig> =
        runOnVirtualThread(::loadConfigBlocking)

    private fun loadConfigBlocking(): Either<ConfigLoadError, ApplicationConfig> = either {
        val secretKeysHandlers = secretVaults
            .map { (name, vault) -> SecretVaultSecretKeysHandler(name, vault) }
            .toTypedArray()
        val config = SmallRyeConfigBuilder()
            .addDefaultSources()
            .addDefaultInterceptors()
            .withSecretKeysHandlers(*secretKeysHandlers)
            .build()

        ApplicationConfig(
            server = ServerConfig(
                address = loadProperty(
                    config,
                    SERVER_ADDRESS_PROPERTY,
                    INET_ADDRESS_LITERAL_CONVERTER,
                ),
                port = loadProperty(config, SERVER_PORT_PROPERTY, TCP_PORT_CONVERTER),
                shutdownTimeout = loadProperty(
                    config,
                    SERVER_SHUTDOWN_TIMEOUT_PROPERTY,
                    SHUTDOWN_TIMEOUT_CONVERTER,
                ),
            ),
            authn = AuthnConfig(
                github = GithubAuthnConfig(
                    clientId = loadProperty(
                        config,
                        AUTHN_GITHUB_CLIENT_ID_PROPERTY,
                        NON_EMPTY_STRING_CONVERTER,
                    ),
                    clientSecret = loadProperty(
                        config,
                        AUTHN_GITHUB_CLIENT_SECRET_PROPERTY,
                        NON_EMPTY_STRING_CONVERTER,
                    ),
                    redirectUri = loadProperty(
                        config,
                        AUTHN_GITHUB_REDIRECT_URI_PROPERTY,
                        HTTP_URI_CONVERTER,
                    ),
                ),
                session = SessionConfig(
                    lifetime = loadProperty(
                        config,
                        AUTHN_SESSION_LIFETIME_PROPERTY,
                        SESSION_LIFETIME_CONVERTER,
                    ),
                ),
            ),
            authz = AuthzConfig(
                adminExternalUserId = loadProperty(
                    config,
                    AUTHZ_ADMIN_GITHUB_USER_ID_PROPERTY,
                    GITHUB_USER_ID_CONVERTER,
                ),
            ),
            dataStore = loadDataStoreConfig(config),
            blobStorage = loadBlobStorageConfig(config),
            tempFiles = TempFilesConfig(
                directory = loadProperty(config, TEMPFILES_DIRECTORY_PROPERTY, PATH_CONVERTER),
            ),
        )
    }

    /**
     * Loads the data store configuration.
     *
     * Only the properties of the backend selected by [DATASTORE_BACKEND_PROPERTY] are loaded. The
     * properties of other backends must not be set.
     */
    context(_: Raise<ConfigLoadError>)
    private fun loadDataStoreConfig(config: SmallRyeConfig): DataStoreConfig {
        return when (val backend = loadProperty(
            config,
            DATASTORE_BACKEND_PROPERTY,
            DATASTORE_BACKEND_CONVERTER,
        )) {
            DataStoreBackend.MEMORY -> {
                for (name in DATASTORE_POSTGRESQL_PROPERTIES) {
                    ensureUnset(
                        config,
                        name,
                        DATASTORE_BACKEND_PROPERTY,
                        Some(backend.propertyValue),
                    )
                }
                DataStoreConfig.Memory
            }

            DataStoreBackend.POSTGRESQL -> DataStoreConfig.Postgresql(
                endpoint = loadPostgresqlEndpoint(config),
                database = loadOptionalProperty(
                    config,
                    DATASTORE_DATABASE_PROPERTY,
                    NON_EMPTY_STRING_CONVERTER,
                )
                    .getOrElse { DEFAULT_POSTGRESQL_DATABASE },
            )
        }
    }

    /**
     * Loads the PostgreSQL endpoint configuration.
     *
     * If [DATASTORE_CLOUD_SQL_INSTANCE_PROPERTY] is set, the endpoint is that Cloud SQL instance
     * and [DATASTORE_HOST_PROPERTY] and [DATASTORE_PORT_PROPERTY] must not be set. Otherwise,
     * [DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY] must not be set.
     */
    context(_: Raise<ConfigLoadError>)
    private fun loadPostgresqlEndpoint(config: SmallRyeConfig): PostgresqlEndpoint {
        val cloudSqlInstance = loadOptionalProperty(
            config,
            DATASTORE_CLOUD_SQL_INSTANCE_PROPERTY,
            NON_EMPTY_STRING_CONVERTER,
        )
        return when (cloudSqlInstance) {
            None -> {
                val host = loadProperty(config, DATASTORE_HOST_PROPERTY, NON_EMPTY_STRING_CONVERTER)
                ensureUnset(
                    config,
                    DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY,
                    DATASTORE_HOST_PROPERTY,
                    None,
                )

                PostgresqlEndpoint.Direct(
                    host = host,
                    port = loadOptionalProperty(config, DATASTORE_PORT_PROPERTY, TCP_PORT_CONVERTER)
                        .getOrElse { DEFAULT_DATASTORE_PORT },
                    credentials = loadPasswordCredentials(config),
                )
            }

            is Some -> {
                for (name in listOf(DATASTORE_HOST_PROPERTY, DATASTORE_PORT_PROPERTY)) {
                    ensureUnset(config, name, DATASTORE_CLOUD_SQL_INSTANCE_PROPERTY, None)
                }
                PostgresqlEndpoint.CloudSqlInstance(
                    connectionName = cloudSqlInstance.value,
                    authn = loadCloudSqlAuthn(config),
                )
            }
        }
    }

    /**
     * Loads the Cloud SQL authentication configuration.
     *
     * If [DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY] is `true`, [DATASTORE_PASSWORD_PROPERTY] must not
     * be set.
     */
    context(_: Raise<ConfigLoadError>)
    private fun loadCloudSqlAuthn(config: SmallRyeConfig): CloudSqlAuthn {
        val iamAuthn = loadOptionalProperty(
            config,
            DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY,
            BOOLEAN_CONVERTER,
        )
            .getOrElse { DEFAULT_DATASTORE_CLOUD_SQL_IAM_AUTHN }

        return if (iamAuthn) {
            ensureUnset(
                config,
                DATASTORE_PASSWORD_PROPERTY,
                DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY,
                Some(true.toString()),
            )
            CloudSqlAuthn.Iam(
                user = loadProperty(config, DATASTORE_USER_PROPERTY, NON_EMPTY_STRING_CONVERTER),
            )
        } else {
            CloudSqlAuthn.Password(loadPasswordCredentials(config))
        }
    }

    context(_: Raise<ConfigLoadError>)
    private fun loadPasswordCredentials(config: SmallRyeConfig): PostgresqlPasswordCredentials {
        return PostgresqlPasswordCredentials(
            user = loadOptionalProperty(config, DATASTORE_USER_PROPERTY, NON_EMPTY_STRING_CONVERTER)
                .getOrElse { DEFAULT_POSTGRESQL_USER },
            password = loadProperty(config, DATASTORE_PASSWORD_PROPERTY, NON_EMPTY_STRING_CONVERTER),
        )
    }

    /**
     * Loads the blob storage configuration.
     *
     * Only the properties of the backend selected by [BLOBSTORAGE_BACKEND_PROPERTY] are loaded. The
     * properties of other backends must not be set.
     */
    context(_: Raise<ConfigLoadError>)
    private fun loadBlobStorageConfig(config: SmallRyeConfig): BlobStorageConfig {
        return when (val backend = loadProperty(
            config,
            BLOBSTORAGE_BACKEND_PROPERTY,
            BLOBSTORAGE_BACKEND_CONVERTER,
        )) {
            BlobStorageBackend.LOCAL -> {
                for (name in BLOBSTORAGE_GCS_PROPERTIES) {
                    ensureUnset(
                        config,
                        name,
                        BLOBSTORAGE_BACKEND_PROPERTY,
                        Some(backend.propertyValue),
                    )
                }
                BlobStorageConfig.Local
            }

            BlobStorageBackend.GCS -> BlobStorageConfig.Gcs(
                appDraftIconUploadBucket = loadProperty(
                    config,
                    BLOBSTORAGE_APP_DRAFT_ICON_UPLOADS_BUCKET_PROPERTY,
                    NON_EMPTY_STRING_CONVERTER,
                ),
                appDraftIconUploadSubscription = loadProperty(
                    config,
                    BLOBSTORAGE_APP_DRAFT_ICON_UPLOADS_PUB_SUB_SUBSCRIPTION_PROPERTY,
                    NON_EMPTY_STRING_CONVERTER,
                ),
                privateBucket = loadProperty(
                    config,
                    BLOBSTORAGE_PRIVATE_BUCKET_PROPERTY,
                    NON_EMPTY_STRING_CONVERTER,
                ),
            )
        }
    }

    context(raise: Raise<ConfigLoadError>)
    private fun <T> loadProperty(config: SmallRyeConfig, name: String, converter: Converter<T>): T {
        return try {
            config.getValue(name, converter)
        } catch (e: IllegalArgumentException) {
            raise.raise(ConfigLoadError.InvalidProperty(name, e.message.toString()))
        } catch (_: NoSuchElementException) {
            raise.raise(ConfigLoadError.MissingProperty(name))
        } catch (e: SecretAccessException) {
            raise.raise(ConfigLoadError.SecretInaccessible(name).causedBy(e.error))
        }
    }

    context(_: Raise<ConfigLoadError>)
    private fun <T> loadOptionalProperty(
        config: SmallRyeConfig,
        name: String,
        converter: Converter<T>,
    ): Option<T> {
        return if (config.isPropertyPresent(name)) {
            Some(loadProperty(config, name, converter))
        } else {
            None
        }
    }

    context(_: Raise<ConfigLoadError>)
    private fun ensureUnset(
        config: SmallRyeConfig,
        name: String,
        conflictingName: String,
        conflictingValue: Option<String>,
    ) {
        ensure(!config.isPropertyPresent(name)) {
            ConfigLoadError.IncompatibleProperty(name, conflictingName, conflictingValue)
        }
    }

    private companion object {
        private val DEFAULT_DATASTORE_PORT = TcpPort.new(5432u).unwrap()
        private val DEFAULT_POSTGRESQL_DATABASE = NonEmptyString.fromString("postgres").unwrap()
        private val DEFAULT_POSTGRESQL_USER = NonEmptyString.fromString("postgres").unwrap()

        private val DATASTORE_POSTGRESQL_PROPERTIES = listOf(
            DATASTORE_HOST_PROPERTY,
            DATASTORE_PORT_PROPERTY,
            DATASTORE_DATABASE_PROPERTY,
            DATASTORE_USER_PROPERTY,
            DATASTORE_PASSWORD_PROPERTY,
            DATASTORE_CLOUD_SQL_INSTANCE_PROPERTY,
            DATASTORE_CLOUD_SQL_IAM_AUTHN_PROPERTY,
        )

        private val BLOBSTORAGE_GCS_PROPERTIES = listOf(
            BLOBSTORAGE_APP_DRAFT_ICON_UPLOADS_BUCKET_PROPERTY,
            BLOBSTORAGE_APP_DRAFT_ICON_UPLOADS_PUB_SUB_SUBSCRIPTION_PROPERTY,
            BLOBSTORAGE_PRIVATE_BUCKET_PROPERTY,
        )

        private val INET_ADDRESS_LITERAL_CONVERTER =
            Converters.newEmptyValueConverter { InetAddress.ofLiteral(it) }
        private val TCP_PORT_CONVERTER = Converters.newEmptyValueConverter { value ->
            value.toUShortOrNull()
                ?.let(TcpPort::new)
                ?.getOrNull()
                ?: throw IllegalArgumentException(
                    "\"$value\" is not an integer in the range [1, 65535]"
                )
        }
        private val SHUTDOWN_TIMEOUT_CONVERTER = Converters.newEmptyValueConverter { value ->
            ShutdownTimeout.parse(value)
                .getOrNull()
                ?: throw IllegalArgumentException(
                    "\"$value\" is not an integer in the range [0, 60] followed by an \"s\" " +
                            "(e.g. \"30s\")"
                )
        }
        private val SESSION_LIFETIME_CONVERTER = Converters.newEmptyValueConverter { value ->
            SessionLifetime.parse(value)
                .getOrNull()
                ?: throw IllegalArgumentException(
                    "\"$value\" is not an integer in the range [1, 8760] followed by an \"h\" " +
                            "(e.g. \"336h\")"
                )
        }
        private val GITHUB_USER_ID_CONVERTER = Converters.newEmptyValueConverter { value ->
            value.toLongOrNull()
                ?.let { ExternalUserId.Github(it) }
                ?: throw IllegalArgumentException("\"$value\" is not a 64-bit signed integer")
        }
        private val BOOLEAN_CONVERTER = Converters.newEmptyValueConverter { value ->
            value.toBooleanStrictOrNull()
                ?: throw IllegalArgumentException("\"$value\" is not \"true\" or \"false\"")
        }
        private val NON_EMPTY_STRING_CONVERTER = Converters.newEmptyValueConverter { value ->
            NonEmptyString.fromString(value)
                .getOrNull()
                ?: throw IllegalArgumentException("value must not be empty")
        }
        private val PATH_CONVERTER = Converters.newEmptyValueConverter(Path::of)
        private val HTTP_URI_CONVERTER = Converters.newEmptyValueConverter { value ->
            HttpUri.fromString(value)
                .getOrNull()
                ?: throw IllegalArgumentException("\"$value\" is not a valid HTTP(S) URI")
        }
        private val DATASTORE_BACKEND_CONVERTER: Converter<DataStoreBackend> =
            Converters.newEmptyValueConverter { value ->
                DataStoreBackend.entries.find { it.propertyValue == value }
                    ?: throw IllegalArgumentException(
                        "\"$value\" is not one of " +
                                DataStoreBackend.entries.joinToString { "\"${it.propertyValue}\"" }
                    )
            }
        private val BLOBSTORAGE_BACKEND_CONVERTER: Converter<BlobStorageBackend> =
            Converters.newEmptyValueConverter { value ->
                BlobStorageBackend.entries.find { it.propertyValue == value }
                    ?: throw IllegalArgumentException(
                        "\"$value\" is not one of " +
                                BlobStorageBackend.entries.joinToString { "\"${it.propertyValue}\"" }
                    )
            }
    }
}

/**
 * A data store backend selectable via configuration.
 *
 * @property propertyValue the config property value which maps to this backend.
 */
private enum class DataStoreBackend(val propertyValue: String) {
    MEMORY("memory"),
    POSTGRESQL("postgresql"),
}

/**
 * A blob storage backend selectable via configuration.
 *
 * @property propertyValue the config property value which maps to this backend.
 */
private enum class BlobStorageBackend(val propertyValue: String) {
    GCS("gcs"),
    LOCAL("local"),
}

/**
 * A [SecretKeysHandler] which decodes secret expressions by retrieving secrets from a
 * [SecretVault].
 *
 * Secret names are passed to [SecretVault.getSecret]. Their corresponding values must be valid
 * UTF-8.
 *
 * Failures to retrieve or decode a secret are thrown as a [SecretAccessException].
 *
 * @param handlerName the name of this handler as used in secret expressions.
 * @param vault the vault to retrieve secrets from.
 */
private class SecretVaultSecretKeysHandler(
    private val handlerName: String,
    private val vault: SecretVault,
) : SecretKeysHandler {
    override fun getName(): String {
        return handlerName
    }

    override fun decode(secret: String): String {
        val value = vault.getSecret(secret).getOrElse { throw SecretAccessException(it) }

        return try {
            value.copyToByteArray().decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            throw SecretAccessException(InvalidSecretEncodingError(secret))
        }
    }
}

/**
 * An exception indicating a secret referenced by a config property couldn't be accessed.
 *
 * @property error the error which caused the secret to be inaccessible.
 */
private class SecretAccessException(val error: Error) : RuntimeException(error.toString())

/**
 * A secret's value was not valid UTF-8.
 *
 * @property name the name of the secret.
 */
private class InvalidSecretEncodingError(val name: String) : Error() {
    override val message = "secret \"$name\" is not valid UTF-8"
}
