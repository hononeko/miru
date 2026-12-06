package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.ManagedMediaServerRuntime
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerRegistry
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.AdminProbeRateLimiter
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.CredentialPurpose
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.ConnectMediaServerRequest
import app.hononeko.miru.http.ConnectMediaServerResponse
import app.hononeko.miru.persistence.isUniqueConstraintViolation
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.UUID

private const val MANUAL_CONNECT_SCOPE = "server-manual-connect"
private const val MAX_TOKEN_LENGTH = 4096
private const val MAX_SERVER_NAME_LENGTH = 128
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

internal data class PersistServerCommand(
    val serverType: String,
    val machineId: String,
    val serverName: String,
    val baseUrl: String,
    val externalUrl: String? = null,
    val explicitSlug: String? = null,
    val plaintextToken: String,
    val clientIdentifier: String? = null,
    val runtime: ManagedMediaServerRuntime? = null,
    val envOverrideActive: Boolean = false,
) {
    override fun toString(): String =
        "PersistServerCommand(serverType=$serverType, machineId=$machineId, serverName=$serverName, " +
            "baseUrl=$baseUrl, externalUrl=$externalUrl, explicitSlug=$explicitSlug, plaintextToken=***, " +
            "clientIdentifier=$clientIdentifier, envOverrideActive=$envOverrideActive)"
}

internal data class ActivatedMediaServer(
    val record: MediaServerRecord,
    val hotReloaded: Boolean,
    val envOverrideActive: Boolean,
    val credentialSource: CredentialSource,
)

/**
 * Unified server-onboarding service coordinating manual token/API-key server connection
 * (`POST /api/v1/admin/servers/connect`) as well as shared URL/encryption validation, client
 * identifier resolution, encrypted credential persistence, and runtime hot-activation reused by
 * [PlexOAuthService] and [JellyfinQuickConnectService].
 *
 * Raw tokens and API keys are encrypted immediately with [CredentialCrypto] before persistence and
 * are never logged or returned in API DTOs.
 */
@Suppress("LongParameterList")
class MediaServerOnboardingService(
    private val mediaServerRegistry: MediaServerRegistry,
    private val mediaServerRepository: MediaServerRepository,
    private val encryptionKey: String? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val probeRateLimiter: AdminProbeRateLimiter = AdminProbeRateLimiter(),
) {
    private val logger = LoggerFactory.getLogger(MediaServerOnboardingService::class.java)
    private val persistMutex = Mutex()

    private data class ValidatedConnectInput(
        val serverType: String,
        val baseUrl: String,
        val token: String,
        val externalUrl: String?,
        val slug: String?,
        val nameOverride: String?,
    ) {
        override fun toString(): String =
            "ValidatedConnectInput(serverType=$serverType, baseUrl=$baseUrl, token=***, " +
                "externalUrl=$externalUrl, slug=$slug, nameOverride=$nameOverride)"
    }

    fun validateEncryptionKey(): Either<MiruError, String> = CredentialCrypto.validateKey(encryptionKey)

    suspend fun resolveClientIdentifier(
        serverType: String,
        configuredClientId: String?,
    ): Either<MiruError, String> =
        either {
            val fromConfig = configuredClientId?.trim()?.takeIf { it.isNotEmpty() }
            if (fromConfig != null) return@either fromConfig

            val fromDb =
                mediaServerRepository
                    .findAll()
                    .bind()
                    .firstOrNull {
                        it.serverType.equals(serverType, ignoreCase = true) && !it.clientIdentifier.isNullOrBlank()
                    }?.clientIdentifier
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            fromDb ?: "miru-${idGenerator()}"
        }

    internal suspend fun persistAndActivate(command: PersistServerCommand): Either<MiruError, ActivatedMediaServer> =
        persistMutex.withLock {
            either {
                val validEncryptionKey = validateEncryptionKey().bind()
                val encryptedToken =
                    CredentialCrypto
                        .encrypt(
                            plaintext = command.plaintextToken,
                            encryptionKey = validEncryptionKey,
                            purpose = CredentialPurpose.MEDIA_SERVER_TOKEN,
                            recordId = command.machineId,
                        ).bind()

                val existing = mediaServerRepository.findByMachineId(command.machineId).bind()
                val explicitSlug = command.explicitSlug
                if (explicitSlug != null) {
                    val conflicting = mediaServerRepository.findBySlug(explicitSlug).bind()
                    ensure(conflicting == null || conflicting.id == existing?.id) {
                        MiruError.Conflict("Slug '$explicitSlug' is already in use by another media server")
                    }
                }

                val nowMs = clock()
                val savedRecord =
                    mediaServerRepository
                        .upsertExclusiveStoredCredentials(
                            MediaServerRecord(
                                id = existing?.id ?: idGenerator(),
                                slug = explicitSlug.orEmpty(),
                                name = command.serverName,
                                serverType = command.serverType,
                                machineId = command.machineId,
                                baseUrl = command.baseUrl,
                                externalUrl = command.externalUrl,
                                encryptedToken = encryptedToken,
                                clientIdentifier = command.clientIdentifier,
                                createdAtMs = existing?.createdAtMs ?: nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).mapLeft { err ->
                            if (explicitSlug != null && isUniqueConstraintViolation(err.cause)) {
                                MiruError.Conflict("Slug '$explicitSlug' is already in use by another media server")
                            } else {
                                err
                            }
                        }.bind()

                val finalRecord =
                    if (existing != null && explicitSlug != null && savedRecord.slug != explicitSlug) {
                        mediaServerRepository
                            .updateSlug(savedRecord.id, explicitSlug, nowMs)
                            .mapLeft { err ->
                                if (isUniqueConstraintViolation(err.cause)) {
                                    MiruError.Conflict("Slug '$explicitSlug' is already in use by another media server")
                                } else {
                                    err
                                }
                            }.bind() ?: savedRecord
                    } else {
                        savedRecord
                    }

                val runtime = command.runtime ?: mediaServerRegistry.runtimeForServerType(command.serverType)
                val envOverrideActive = command.envOverrideActive || runtime?.isEnvConfigured() == true
                val hotReloaded =
                    if (envOverrideActive || runtime == null) {
                        false
                    } else {
                        runtime.reloadFromStoredCredentials().bind()
                    }
                val credentialSource =
                    if (envOverrideActive) {
                        CredentialSource.ENV_OVERRIDE
                    } else {
                        CredentialSource.STORED_ENCRYPTED
                    }

                mediaServerRegistry.notifyServerStatusChanged()

                ActivatedMediaServer(
                    record = finalRecord,
                    hotReloaded = hotReloaded,
                    envOverrideActive = envOverrideActive,
                    credentialSource = credentialSource,
                )
            }
        }

    suspend fun connectServer(
        principal: MiruPrincipal,
        request: ConnectMediaServerRequest,
    ): Either<MiruError, ConnectMediaServerResponse> =
        either {
            probeRateLimiter.checkAndRecord(MANUAL_CONNECT_SCOPE, principal.accountId).bind()
            val validated = validateConnectRequest(request).bind()
            validateEncryptionKey().bind()

            val validatedBaseUrl =
                MediaServerUrlSafety
                    .validateAndResolveBaseUrl(
                        rawUrl = validated.baseUrl,
                        fieldName = "baseUrl",
                        provider = validated.serverType,
                        dnsResolver = dnsResolver,
                    ).bind()

            val runtime =
                mediaServerRegistry.runtimeForServerType(validated.serverType)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unsupported media server type '${validated.serverType}'",
                            fieldErrors = mapOf("serverType" to "unsupported media server type"),
                        ),
                    )
            val provider =
                runtime.provider
                    ?: raise(MiruError.InternalError("Media server provider '${validated.serverType}' is not configured"))

            val clientIdentifier = resolveClientIdentifier(validated.serverType, runtime.defaultClientIdentifier()).bind()
            val identity =
                probeServerIdentity(
                    provider = provider,
                    baseUrl = validatedBaseUrl,
                    token = validated.token,
                    clientIdentifier = clientIdentifier,
                ).bind()

            val machineId = identity.machineIdentifier.trim()
            ensure(machineId.isNotEmpty() && !machineId.equals("unknown", ignoreCase = true)) {
                MiruError.UpstreamUnavailable(
                    provider = validated.serverType,
                    message = "Upstream ${validated.serverType} server did not return a valid machine identifier",
                )
            }

            val effectiveServerName =
                validated.nameOverride
                    ?: identity.friendlyName.trim().takeIf { it.isNotEmpty() }
                    ?: provider.displayName

            val activated =
                persistAndActivate(
                    PersistServerCommand(
                        serverType = validated.serverType,
                        machineId = machineId,
                        serverName = effectiveServerName,
                        baseUrl = validatedBaseUrl,
                        externalUrl = validated.externalUrl,
                        explicitSlug = validated.slug,
                        plaintextToken = validated.token,
                        clientIdentifier = clientIdentifier,
                        runtime = runtime,
                        envOverrideActive = runtime.isEnvConfigured(),
                    ),
                ).bind()

            logger.info(
                "Admin action=connect_manual admin={} serverId={} slug={} serverName={} serverType={} " +
                    "machineId={} baseUrl={} hotReloaded={}",
                principal.username,
                activated.record.id,
                activated.record.slug,
                activated.record.name,
                activated.record.serverType.lowercase(Locale.ROOT),
                activated.record.machineId,
                activated.record.baseUrl,
                activated.hotReloaded,
            )

            ConnectMediaServerResponse(
                serverId = activated.record.id,
                slug = activated.record.slug,
                serverName = activated.record.name,
                serverType = activated.record.serverType.lowercase(Locale.ROOT),
                machineId = activated.record.machineId,
                baseUrl = activated.record.baseUrl,
                externalUrl = activated.record.externalUrl,
                hotReloaded = activated.hotReloaded,
                reachable = true,
            )
        }

    private fun validateConnectRequest(request: ConnectMediaServerRequest): Either<MiruError.ValidationError, ValidatedConnectInput> =
        either {
            val errors = linkedMapOf<String, String>()
            val supportedTypes =
                mediaServerRegistry.runtimes
                    .mapNotNull { it.provider?.serverType?.lowercase(Locale.ROOT) }
                    .distinct()
            val normalizedType = request.serverType.trim().lowercase(Locale.ROOT)
            if (normalizedType.isEmpty() || normalizedType !in supportedTypes) {
                val allowed = supportedTypes.ifEmpty { listOf("plex", "jellyfin") }.joinToString(", ")
                errors["serverType"] = "must be one of: $allowed"
            }

            val normalizedBaseUrl =
                MediaServerUrlSafety.validateBaseUrlSyntax(request.baseUrl, fieldName = "baseUrl").fold(
                    ifLeft = { err ->
                        errors.putAll(err.fieldErrors)
                        ""
                    },
                    ifRight = { it },
                )

            val trimmedToken = request.token.trim()
            if (trimmedToken.isEmpty() || trimmedToken.length > MAX_TOKEN_LENGTH || hasControlChars(request.token)) {
                errors["token"] = "must be 1..$MAX_TOKEN_LENGTH characters without control characters"
            }

            val normalizedExternalUrl =
                MediaServerExternalUrl.validate(request.externalUrl).fold(
                    ifLeft = { err ->
                        errors.putAll(err.fieldErrors)
                        null
                    },
                    ifRight = { it },
                )

            val normalizedSlug =
                request.slug?.let { rawSlug ->
                    MediaServerSlug.validate(rawSlug).fold(
                        ifLeft = { err ->
                            errors.putAll(err.fieldErrors)
                            null
                        },
                        ifRight = { it },
                    )
                }

            val normalizedName = validateOptionalName(request.name, errors)

            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid media server connection parameters",
                    fieldErrors = errors,
                )
            }

            ValidatedConnectInput(
                serverType = normalizedType,
                baseUrl = normalizedBaseUrl,
                token = trimmedToken,
                externalUrl = normalizedExternalUrl,
                slug = normalizedSlug,
                nameOverride = normalizedName,
            )
        }

    private fun validateOptionalName(
        rawName: String?,
        errors: MutableMap<String, String>,
    ): String? {
        if (rawName == null) return null
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.length > MAX_SERVER_NAME_LENGTH || hasControlChars(rawName)) {
            errors["name"] = "must be at most $MAX_SERVER_NAME_LENGTH characters without control characters"
            return null
        }
        return trimmed
    }

    private suspend fun probeServerIdentity(
        provider: MediaServerProvider,
        baseUrl: String,
        token: String,
        clientIdentifier: String,
    ): Either<MiruError, ServerIdentity> {
        val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("server-connect-probe-${provider.serverType}"))
        val connection =
            provider.openConnection(
                config =
                    ServerInstanceConnectionConfig(
                        baseUrl = baseUrl,
                        secret = token,
                        pollIntervalSeconds = ServerRuntimeOptions.DEFAULT_POLL_INTERVAL_SECONDS,
                        websocketEnabled = false,
                        clientIdentifier = clientIdentifier,
                    ),
                pipelineScope = probeScope,
            )
        return try {
            connection.adapter.checkHealth().mapLeft { err -> redactTokenFromError(err, token) }
        } finally {
            Either.catch { connection.onClose() }.onLeft { err ->
                logger.debug("Failed to close temporary probe connection for {}: {}", provider.serverType, err.message)
            }
            probeScope.cancel()
        }
    }

    private fun redactTokenFromError(
        error: MiruError,
        token: String,
    ): MiruError {
        if (token.isEmpty()) return error
        val redact: (String) -> String = { text -> text.replace(token, "***") }
        return when (error) {
            is MiruError.UpstreamAuthError ->
                error.copy(message = redact(error.message), detail = error.detail?.let(redact))
            is MiruError.UpstreamUnavailable ->
                error.copy(message = redact(error.message), cause = null)
            is MiruError.ValidationError ->
                error.copy(message = redact(error.message), fieldErrors = error.fieldErrors.mapValues { (_, v) -> redact(v) })
            else -> error
        }
    }

    private fun hasControlChars(value: String): Boolean =
        value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }
}
