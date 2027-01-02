package app.hononeko.miru.service

import app.hononeko.miru.adapter.RemoteWebhookChannelCreateRequest
import app.hononeko.miru.adapter.RemoteWebhookTestResult
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerWebhookAutoConfigCapability
import app.hononeko.miru.auth.CredentialCrypto
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.Locale

private const val MAX_ENDPOINT_LABEL_LENGTH = 120
private const val MAX_RECEIVER_BASE_URL_LENGTH = 512
private const val DEFAULT_REMOTE_CHANNEL_NAME = "Miru"
private const val SHORT_ID_PREFIX_LENGTH = 8
private const val REMOTE_DISCONNECT_CLEANUP_TIMEOUT_MS = 3_000L
private const val SERVER_WEBHOOK_SOURCE_LOCK_STRIPES = 64

internal const val COMPANION_PLUGIN_EXTERNAL_ID_PREFIX: String = "companion:"

internal fun isCompanionPluginEndpoint(endpoint: InboundWebhookEndpointItem): Boolean =
    endpoint.externalWebhookId?.startsWith(COMPANION_PLUGIN_EXTERNAL_ID_PREFIX) == true

data class ServerInboundWebhookStatus(
    val sourceType: String,
    val sourceInstanceId: String,
    val supportsAutoConfig: Boolean,
    val requiresHttpsUrl: Boolean,
    val encryptionKeyConfigured: Boolean,
    val scopedReadOnlyKey: Boolean = false,
    val classifierKey: String,
    val endpoint: InboundWebhookEndpointItem?,
    val managedRemotely: Boolean,
)

data class AutoConfigureServerWebhookCommand(
    val miruBaseUrl: String,
    val includeLibraryCatalog: Boolean = false,
    val sendTest: Boolean = true,
)

data class AutoConfiguredServerWebhookResult(
    val endpoint: InboundWebhookEndpointItem,
    val testResult: RemoteWebhookTestResult? = null,
    val testError: String? = null,
)

data class ServerInboundWebhookTestResult(
    val endpoint: InboundWebhookEndpointItem,
    val testResult: RemoteWebhookTestResult,
)

data class RemoveServerInboundWebhookResult(
    val removed: Boolean,
    val remoteCleanupWarning: String? = null,
)

/**
 * Coordinates one-click inbound webhook auto-configuration, live upstream testing, zero-copy-paste
 * secret rotation, and removal for media servers implementing [ServerWebhookAutoConfigCapability]
 * (starting with Silo's `/api/v2/admin/notifications/server-channels`).
 */
class ServerInboundWebhookService(
    private val mediaServerRepository: MediaServerRepository,
    private val adapterResolver: ServerAdapterResolver,
    private val inboundWebhookService: InboundWebhookService,
    private val isScopedReadOnlyKeyProvider: suspend (sourceType: String, sourceInstanceId: String) -> Boolean = { _, _ ->
        false
    },
    private val mediaRequestsEnabled: Boolean = true,
    private val reportedIssuesEnabled: Boolean = true,
) {
    private val logger = LoggerFactory.getLogger(ServerInboundWebhookService::class.java)
    private val sourceLockStripes = Array(SERVER_WEBHOOK_SOURCE_LOCK_STRIPES) { Mutex() }

    private suspend fun <T> withSourceLock(
        sourceType: String,
        sourceInstanceId: String,
        block: suspend () -> T,
    ): T {
        val lockKey = "${sourceType.trim().lowercase(Locale.ROOT)}:${sourceInstanceId.trim()}"
        val stripe = Math.floorMod(lockKey.hashCode(), sourceLockStripes.size)
        return sourceLockStripes[stripe].withLock { block() }
    }

    suspend fun getStatus(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, ServerInboundWebhookStatus> =
        either {
            principal.requireAdmin().bind()
            val (server, autoConfig) = resolveServerAndOptionalCapability(sourceType, sourceInstanceId).bind()
            val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
            val endpoints =
                inboundWebhookService
                    .findEndpointsBySource(principal, normalizedType, server.id)
                    .bind()
                    .filterNot(::isCompanionPluginEndpoint)
            val primaryEndpoint = endpoints.firstOrNull { !it.externalWebhookId.isNullOrBlank() } ?: endpoints.firstOrNull()
            val scopedReadOnly = isScopedReadOnlyKeyProvider(normalizedType, server.id)
            ServerInboundWebhookStatus(
                sourceType = normalizedType,
                sourceInstanceId = server.id,
                supportsAutoConfig = autoConfig != null,
                requiresHttpsUrl = autoConfig?.requiresHttpsUrl ?: true,
                encryptionKeyConfigured = inboundWebhookService.isEncryptionKeyConfigured,
                scopedReadOnlyKey = scopedReadOnly,
                classifierKey = autoConfig?.classifierKey ?: GenericInboundWebhookClassifier.CLASSIFIER_KEY,
                endpoint = primaryEndpoint,
                managedRemotely = autoConfig != null && !primaryEndpoint?.externalWebhookId.isNullOrBlank(),
            )
        }

    suspend fun autoConfigure(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
        command: AutoConfigureServerWebhookCommand,
    ): Either<MiruError, AutoConfiguredServerWebhookResult> =
        either {
            principal.requireAdmin().bind()
            val allowedTopics = buildAutoConfigTopics(command.includeLibraryCatalog).bind()
            withSourceLock(sourceType, sourceInstanceId) {
                either {
                    val (server, autoConfig) = resolveServerAndRequiredCapability(sourceType, sourceInstanceId).bind()
                    val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
                    val normalizedBaseUrl = validateAutoConfigPreconditions(server, autoConfig, command.miruBaseUrl).bind()

                    val existing =
                        inboundWebhookService
                            .findEndpointsBySource(principal, normalizedType, server.id)
                            .bind()
                            .filterNot(::isCompanionPluginEndpoint)
                    ensure(existing.isEmpty()) {
                        MiruError.Conflict(
                            "An inbound webhook is already configured for ${server.name}. Remove it first or rotate its secret.",
                        )
                    }

                    provisionAndOptionallyTest(
                        principal = principal,
                        server = server,
                        normalizedType = normalizedType,
                        autoConfig = autoConfig,
                        normalizedBaseUrl = normalizedBaseUrl,
                        command = command,
                        allowedTopics = allowedTopics,
                    ).bind()
                }
            }.bind()
        }

    /**
     * Reconfigures an existing server inbound webhook in place (updating Miru's base URL and/or
     * catalog sync topic) while preserving the local endpoint ID and its receipt history.
     * Provisions the replacement remote channel first so upstream rejections never break a
     * working webhook, updates the existing endpoint row, and then deletes the old remote channel.
     */
    suspend fun reconfigure(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
        command: AutoConfigureServerWebhookCommand,
    ): Either<MiruError, AutoConfiguredServerWebhookResult> =
        either {
            principal.requireAdmin().bind()
            val allowedTopics = buildAutoConfigTopics(command.includeLibraryCatalog).bind()
            withSourceLock(sourceType, sourceInstanceId) {
                either {
                    val (server, autoConfig) = resolveServerAndRequiredCapability(sourceType, sourceInstanceId).bind()
                    val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
                    val normalizedBaseUrl = validateAutoConfigPreconditions(server, autoConfig, command.miruBaseUrl).bind()

                    val previousEndpoints =
                        inboundWebhookService
                            .findEndpointsBySource(principal, normalizedType, server.id)
                            .bind()
                            .filterNot(::isCompanionPluginEndpoint)
                    val targetEndpoint =
                        previousEndpoints.firstOrNull { !it.externalWebhookId.isNullOrBlank() }
                            ?: previousEndpoints.firstOrNull()
                            ?: raise(MiruError.NotFound(resource = "Inbound webhook for ${server.name}", id = server.id))
                    val oldExternalId = targetEndpoint.externalWebhookId?.trim()?.takeIf(String::isNotEmpty)

                    val existingRemoteChannels = autoConfig.listRemoteWebhookChannels().bind()
                    val receiverUrl = "$normalizedBaseUrl${InboundWebhookService.INBOUND_RECEIVER_PATH_PREFIX}${targetEndpoint.id}"
                    val channelName = pickNonCollidingChannelName(existingRemoteChannels.map { it.name }, targetEndpoint.id)

                    val createdRemote =
                        autoConfig
                            .createRemoteWebhookChannel(
                                RemoteWebhookChannelCreateRequest(
                                    name = channelName,
                                    url = receiverUrl,
                                    notifyRequests = mediaRequestsEnabled,
                                    notifyCatalog = command.includeLibraryCatalog,
                                ),
                            ).bind()

                    val updatedEndpoint =
                        inboundWebhookService
                            .replaceManagedEndpointConfigAndSecret(
                                principal = principal,
                                endpointId = targetEndpoint.id,
                                allowedTopics = allowedTopics,
                                signingSecret = createdRemote.signingSecret,
                                externalWebhookId = createdRemote.id,
                                receiverBaseUrl = normalizedBaseUrl,
                            ).fold(
                                ifLeft = { persistErr ->
                                    autoConfig.deleteRemoteWebhookChannel(createdRemote.id).onLeft { cleanupErr ->
                                        logger.warn(
                                            "Failed rolling back replacement remote webhook channel {} {} {}",
                                            kv("serverId", server.id),
                                            kv("channelId", createdRemote.id),
                                            kv("error", cleanupErr.message),
                                        )
                                    }
                                    raise(persistErr)
                                },
                                ifRight = { it },
                            )

                    if (oldExternalId != null && oldExternalId != createdRemote.id) {
                        autoConfig.deleteRemoteWebhookChannel(oldExternalId).onLeft { err ->
                            logger.warn(
                                "Could not remove replaced remote webhook channel {} {} {} {}",
                                kv("serverId", server.id),
                                kv("endpointId", targetEndpoint.id),
                                kv("externalWebhookId", oldExternalId),
                                kv("error", err.message),
                            )
                        }
                    }

                    runOptionalTestAndReload(
                        principal = principal,
                        server = server,
                        normalizedType = normalizedType,
                        autoConfig = autoConfig,
                        endpoint = updatedEndpoint,
                        remoteChannelId = createdRemote.id,
                        sendTest = command.sendTest,
                    )
                }
            }.bind()
        }

    /**
     * Best-effort cleanup invoked right before a media server is disconnected (while its adapter
     * and credentials are still live). Removes any auto-configured remote channel within a short
     * bounded timeout and deletes the corresponding local auto-configured endpoint rows so
     * reconnecting later starts clean.
     */
    suspend fun cleanupAutoConfiguredWebhooksForDisconnect(
        sourceType: String,
        sourceInstanceId: String,
    ) {
        withSourceLock(sourceType, sourceInstanceId) {
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val normalizedId = sourceInstanceId.trim()
            val endpoints =
                inboundWebhookService
                    .findEndpointsBySourceInternal(normalizedType, normalizedId)
                    .getOrNull()
                    .orEmpty()
                    .filter { !it.externalWebhookId.isNullOrBlank() && !isCompanionPluginEndpoint(it) }
            if (endpoints.isEmpty()) return@withSourceLock

            val autoConfig = adapterResolver.adapterForServer(normalizedId)?.webhookAutoConfig
            for (endpoint in endpoints) {
                val externalId = endpoint.externalWebhookId?.trim()?.takeIf(String::isNotEmpty)
                if (externalId != null && autoConfig != null) {
                    val outcome =
                        withTimeoutOrNull(REMOTE_DISCONNECT_CLEANUP_TIMEOUT_MS) {
                            autoConfig.deleteRemoteWebhookChannel(externalId)
                        }
                    if (outcome == null) {
                        logger.warn(
                            "Timed out deleting remote webhook channel during server disconnect {} {} {}",
                            kv("serverId", normalizedId),
                            kv("endpointId", endpoint.id),
                            kv("externalWebhookId", externalId),
                        )
                    } else {
                        outcome.onLeft { err ->
                            logger.warn(
                                "Could not delete remote webhook channel during server disconnect {} {} {} {}",
                                kv("serverId", normalizedId),
                                kv("endpointId", endpoint.id),
                                kv("externalWebhookId", externalId),
                                kv("error", err.message),
                            )
                        }
                    }
                }
                inboundWebhookService.deleteEndpointInternal(endpoint.id).onLeft { err ->
                    logger.warn(
                        "Could not delete auto-configured inbound webhook during server disconnect {} {} {}",
                        kv("serverId", normalizedId),
                        kv("endpointId", endpoint.id),
                        kv("error", err.message),
                    )
                }
            }
        }
    }

    private fun buildAutoConfigTopics(includeLibraryCatalog: Boolean): Either<MiruError, List<InboundWebhookTopic>> =
        either {
            // Remote server notification channels (e.g. Silo server-channels) only emit request and
            // library-catalog notifications; reported issues flow via the Companion Plugin. Never
            // provision a remote channel with both notifyRequests=false and notifyCatalog=false.
            ensure(mediaRequestsEnabled || includeLibraryCatalog) {
                MiruError.Conflict(
                    "Media requests are disabled; enable library catalog sync to auto-configure this server webhook",
                )
            }
            buildList {
                if (mediaRequestsEnabled) {
                    add(InboundWebhookTopic.MEDIA_REQUESTS)
                    if (reportedIssuesEnabled) {
                        add(InboundWebhookTopic.REPORTED_ISSUES)
                    }
                }
                if (includeLibraryCatalog) {
                    add(InboundWebhookTopic.LIBRARY_CATALOG)
                }
            }
        }

    @Suppress("LongParameterList")
    private suspend fun runOptionalTestAndReload(
        principal: MiruPrincipal,
        server: MediaServerRecord,
        normalizedType: String,
        autoConfig: ServerWebhookAutoConfigCapability,
        endpoint: InboundWebhookEndpointItem,
        remoteChannelId: String,
        sendTest: Boolean,
    ): AutoConfiguredServerWebhookResult {
        var testResult: RemoteWebhookTestResult? = null
        var testError: String? = null
        if (sendTest) {
            autoConfig.testRemoteWebhookChannel(remoteChannelId).fold(
                ifLeft = { err -> testError = err.message },
                ifRight = { res -> testResult = res },
            )
        }
        val reloaded =
            inboundWebhookService
                .findEndpointsBySource(principal, normalizedType, server.id)
                .getOrNull()
                ?.firstOrNull { it.id == endpoint.id }
                ?: endpoint
        return AutoConfiguredServerWebhookResult(
            endpoint = reloaded,
            testResult = testResult,
            testError = testError,
        )
    }

    private fun validateAutoConfigPreconditions(
        server: MediaServerRecord,
        autoConfig: ServerWebhookAutoConfigCapability,
        rawMiruBaseUrl: String,
    ): Either<MiruError, String> =
        either {
            if (autoConfig.authMode == InboundWebhookAuthMode.HMAC_SHA256) {
                ensure(inboundWebhookService.isEncryptionKeyConfigured) {
                    MiruError.ValidationError(
                        message =
                            "MIRU_ENCRYPTION_KEY (at least ${CredentialCrypto.MIN_KEY_LENGTH} characters) is required " +
                                "to store ${server.name}'s HMAC signing secret at rest",
                    )
                }
            }
            validateMiruBaseUrl(rawMiruBaseUrl, autoConfig.requiresHttpsUrl, server.name).bind()
        }

    @Suppress("LongParameterList")
    private suspend fun provisionAndOptionallyTest(
        principal: MiruPrincipal,
        server: MediaServerRecord,
        normalizedType: String,
        autoConfig: ServerWebhookAutoConfigCapability,
        normalizedBaseUrl: String,
        command: AutoConfigureServerWebhookCommand,
        allowedTopics: List<InboundWebhookTopic>,
    ): Either<MiruError, AutoConfiguredServerWebhookResult> =
        either {
            val existingRemoteChannels = autoConfig.listRemoteWebhookChannels().bind()
            val endpointId = inboundWebhookService.generateEndpointId()
            val receiverUrl = "$normalizedBaseUrl${InboundWebhookService.INBOUND_RECEIVER_PATH_PREFIX}$endpointId"
            val channelName = pickNonCollidingChannelName(existingRemoteChannels.map { it.name }, endpointId)

            val createdRemote =
                autoConfig
                    .createRemoteWebhookChannel(
                        RemoteWebhookChannelCreateRequest(
                            name = channelName,
                            url = receiverUrl,
                            notifyRequests = mediaRequestsEnabled,
                            notifyCatalog = command.includeLibraryCatalog,
                        ),
                    ).bind()

            val localEndpointName = "${server.name} (Auto)".take(MAX_ENDPOINT_LABEL_LENGTH)

            val savedEndpoint =
                inboundWebhookService
                    .createManagedEndpointWithId(
                        principal = principal,
                        endpointId = endpointId,
                        command =
                            CreateInboundWebhookCommand(
                                name = localEndpointName,
                                classifierKey = autoConfig.classifierKey,
                                sourceType = normalizedType,
                                sourceInstanceId = server.id,
                                allowedTopics = allowedTopics,
                                authMode = autoConfig.authMode,
                                hmacScheme = autoConfig.hmacScheme,
                                signingSecret = createdRemote.signingSecret,
                                externalWebhookId = createdRemote.id,
                                receiverBaseUrl = normalizedBaseUrl,
                                enabled = true,
                            ),
                    ).fold(
                        ifLeft = { persistErr ->
                            // Best-effort rollback on the upstream server so failed local persistence never orphans a channel.
                            autoConfig.deleteRemoteWebhookChannel(createdRemote.id).onLeft { cleanupErr ->
                                logger.warn(
                                    "Failed rolling back remote webhook channel {} {} {}",
                                    kv("serverId", server.id),
                                    kv("channelId", createdRemote.id),
                                    kv("error", cleanupErr.message),
                                )
                            }
                            raise(persistErr)
                        },
                        ifRight = { it },
                    )

            logger.info(
                "Auto-configured inbound webhook {} {} {} {} {}",
                kv("event", "server_inbound_webhook_auto_configured"),
                kv("actor", principal.username),
                kv("serverId", server.id),
                kv("endpointId", savedEndpoint.id),
                kv("externalWebhookId", createdRemote.id),
            )

            runOptionalTestAndReload(
                principal = principal,
                server = server,
                normalizedType = normalizedType,
                autoConfig = autoConfig,
                endpoint = savedEndpoint,
                remoteChannelId = createdRemote.id,
                sendTest = command.sendTest,
            )
        }

    suspend fun testConfiguredWebhook(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, ServerInboundWebhookTestResult> =
        either {
            principal.requireAdmin().bind()
            val (server, autoConfig) = resolveServerAndRequiredCapability(sourceType, sourceInstanceId).bind()
            val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
            val endpoint = findManagedEndpointOrRaise(principal, normalizedType, server).bind()
            val externalId = requireNotNull(endpoint.externalWebhookId).trim()

            val testResult = autoConfig.testRemoteWebhookChannel(externalId).bind()
            val reloaded =
                inboundWebhookService
                    .findEndpointsBySource(principal, normalizedType, server.id)
                    .getOrNull()
                    ?.firstOrNull { it.id == endpoint.id }
                    ?: endpoint
            ServerInboundWebhookTestResult(endpoint = reloaded, testResult = testResult)
        }

    suspend fun rotateConfiguredWebhookSecret(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            principal.requireAdmin().bind()
            withSourceLock(sourceType, sourceInstanceId) {
                either {
                    val (server, autoConfig) = resolveServerAndRequiredCapability(sourceType, sourceInstanceId).bind()
                    val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
                    val endpoint = findManagedEndpointOrRaise(principal, normalizedType, server).bind()
                    val externalId = requireNotNull(endpoint.externalWebhookId).trim()

                    if (autoConfig.authMode == InboundWebhookAuthMode.HMAC_SHA256) {
                        ensure(inboundWebhookService.isEncryptionKeyConfigured) {
                            MiruError.ValidationError(
                                message =
                                    "MIRU_ENCRYPTION_KEY (at least ${CredentialCrypto.MIN_KEY_LENGTH} characters) is required " +
                                        "to rotate ${server.name}'s HMAC signing secret",
                            )
                        }
                    }

                    val newSecret = autoConfig.rotateRemoteWebhookSecret(externalId).bind()
                    val rotated =
                        inboundWebhookService
                            .rotateSecret(principal = principal, id = endpoint.id, customSecret = newSecret)
                            .bind()
                    logger.info(
                        "Rotated managed server inbound webhook secret {} {} {} {} {}",
                        kv("event", "server_inbound_webhook_secret_rotated"),
                        kv("actor", principal.username),
                        kv("serverId", server.id),
                        kv("endpointId", rotated.endpoint.id),
                        kv("externalWebhookId", externalId),
                    )
                    rotated.endpoint
                }
            }.bind()
        }

    suspend fun removeConfiguredWebhook(
        principal: MiruPrincipal,
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, RemoveServerInboundWebhookResult> =
        either {
            principal.requireAdmin().bind()
            withSourceLock(sourceType, sourceInstanceId) {
                either {
                    val (server, autoConfig) = resolveServerAndOptionalCapability(sourceType, sourceInstanceId).bind()
                    val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
                    val endpoints =
                        inboundWebhookService
                            .findEndpointsBySource(principal, normalizedType, server.id)
                            .bind()
                            .filterNot(::isCompanionPluginEndpoint)
                    ensure(endpoints.isNotEmpty()) {
                        MiruError.NotFound(resource = "Inbound webhook for ${server.name}", id = server.id)
                    }

                    var remoteCleanupWarning: String? = null
                    for (endpoint in endpoints) {
                        val externalId = endpoint.externalWebhookId?.trim()?.takeIf(String::isNotEmpty)
                        if (externalId != null && autoConfig != null) {
                            autoConfig.deleteRemoteWebhookChannel(externalId).onLeft { err ->
                                logger.warn(
                                    "Could not remove remote webhook channel during disconnect {} {} {} {}",
                                    kv("serverId", server.id),
                                    kv("endpointId", endpoint.id),
                                    kv("externalWebhookId", externalId),
                                    kv("error", err.message),
                                )
                                remoteCleanupWarning =
                                    "Removed Miru's inbound webhook, but could not delete the channel in ${server.name}: ${err.message}"
                            }
                        }
                        inboundWebhookService.deleteEndpoint(principal, endpoint.id).bind()
                    }

                    logger.info(
                        "Removed server inbound webhook {} {} {} {}",
                        kv("event", "server_inbound_webhook_removed"),
                        kv("actor", principal.username),
                        kv("serverId", server.id),
                        kv("count", endpoints.size),
                    )
                    RemoveServerInboundWebhookResult(
                        removed = true,
                        remoteCleanupWarning = remoteCleanupWarning,
                    )
                }
            }.bind()
        }

    private suspend fun findManagedEndpointOrRaise(
        principal: MiruPrincipal,
        normalizedType: String,
        server: MediaServerRecord,
    ): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            val endpoints =
                inboundWebhookService
                    .findEndpointsBySource(principal, normalizedType, server.id)
                    .bind()
                    .filterNot(::isCompanionPluginEndpoint)
            val managed = endpoints.firstOrNull { !it.externalWebhookId.isNullOrBlank() }
            ensure(managed != null) {
                MiruError.NotFound(
                    resource = "Auto-configured inbound webhook for ${server.name}",
                    id = server.id,
                )
            }
            managed
        }

    private suspend fun resolveServerAndOptionalCapability(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, Pair<MediaServerRecord, ServerWebhookAutoConfigCapability?>> =
        either {
            val normalizedType = sourceType.trim().lowercase(Locale.ROOT)
            val normalizedId = sourceInstanceId.trim()
            ensure(normalizedType.isNotEmpty() && normalizedId.isNotEmpty()) {
                MiruError.ValidationError("sourceType and sourceInstanceId are required")
            }
            val server =
                mediaServerRepository.findById(normalizedId).bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = normalizedId))
            ensure(server.serverType.equals(normalizedType, ignoreCase = true)) {
                MiruError.NotFound(resource = "Media server ($normalizedType)", id = normalizedId)
            }
            val adapter = adapterResolver.adapterForServer(server.id)
            server to adapter?.webhookAutoConfig
        }

    private suspend fun resolveServerAndRequiredCapability(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError, Pair<MediaServerRecord, ServerWebhookAutoConfigCapability>> =
        either {
            val (server, autoConfig) = resolveServerAndOptionalCapability(sourceType, sourceInstanceId).bind()
            ensure(autoConfig != null) {
                MiruError.ValidationError(
                    message = "Server '${server.name}' (${server.serverType}) does not support webhook auto-configuration",
                )
            }
            server to autoConfig
        }

    private fun validateMiruBaseUrl(
        raw: String,
        requiresHttps: Boolean,
        serverName: String,
    ): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim().trimEnd('/')
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL is required",
                    fieldErrors = mapOf("miruBaseUrl" to "Enter the URL your media server can use to reach Miru."),
                )
            }
            ensure(trimmed.length <= MAX_RECEIVER_BASE_URL_LENGTH) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL must be $MAX_RECEIVER_BASE_URL_LENGTH characters or fewer",
                    fieldErrors =
                        mapOf(
                            "miruBaseUrl" to
                                "Base URL must be $MAX_RECEIVER_BASE_URL_LENGTH characters or fewer.",
                        ),
                )
            }
            ensure(!trimmed.contains('?') && !trimmed.contains('#')) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL must not include a query string or fragment",
                    fieldErrors = mapOf("miruBaseUrl" to "Remove any '?' query string or '#' fragment from the URL."),
                )
            }
            val parsed =
                Either.catch { URI(trimmed) }.getOrNull()
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Miru webhook base URL is not a valid URL",
                            fieldErrors = mapOf("miruBaseUrl" to "Enter a valid URL (for example, https://miru.example.com)."),
                        ),
                    )
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            if (requiresHttps) {
                ensure(scheme == "https") {
                    MiruError.ValidationError(
                        message = "$serverName requires an https:// URL for outbound webhooks",
                        fieldErrors =
                            mapOf(
                                "miruBaseUrl" to
                                    "$serverName requires an https:// URL (for example, https://miru.example.com). " +
                                    "Plain http:// is rejected.",
                            ),
                    )
                }
            } else {
                ensure(scheme == "https" || scheme == "http") {
                    MiruError.ValidationError(
                        message = "Miru webhook base URL must start with http:// or https://",
                        fieldErrors = mapOf("miruBaseUrl" to "URL must start with http:// or https://."),
                    )
                }
            }
            ensure(!parsed.host.isNullOrBlank() && parsed.userInfo == null) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL must include a valid host without embedded credentials",
                    fieldErrors = mapOf("miruBaseUrl" to "Enter a valid host without embedded username or password."),
                )
            }
            trimmed
        }

    private fun pickNonCollidingChannelName(
        existingNames: List<String>,
        endpointId: String,
    ): String {
        val taken = existingNames.mapTo(HashSet()) { it.trim().lowercase(Locale.ROOT) }
        if (DEFAULT_REMOTE_CHANNEL_NAME.lowercase(Locale.ROOT) !in taken) {
            return DEFAULT_REMOTE_CHANNEL_NAME
        }
        return "$DEFAULT_REMOTE_CHANNEL_NAME (${endpointId.take(SHORT_ID_PREFIX_LENGTH)})"
    }
}
