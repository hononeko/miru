package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.integration.SeerrConfigJson
import app.hononeko.miru.integration.SeerrConfigSettings
import app.hononeko.miru.integration.SeerrNotificationTypeFlags
import app.hononeko.miru.integration.SeerrWebhookAgentSettings
import app.hononeko.miru.integration.SeerrWebhookCustomHeader
import app.hononeko.miru.integration.SeerrWebhookSettingsPort
import app.hononeko.miru.integration.SeerrWebhookTestResult
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.Locale

private const val MAX_SEERR_RECEIVER_BASE_URL_LENGTH = 512
private const val SEERR_MANAGED_WEBHOOK_EXTERNAL_ID = "seerr:webhook"
private const val SEERR_AUTO_ENDPOINT_NAME = "Seerr (Auto)"
private const val SEERR_ENV_DEFAULT_INSTANCE_ID = "env:seerr"
private const val SEERR_REMOVE_CLEANUP_TIMEOUT_MS = 3_000L
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private val URL_WITH_PATH_REGEX = Regex("""https?://[^\s/]+/[^\s]*""", RegexOption.IGNORE_CASE)

/**
 * Minimal Seerr webhook JSON template pushed by auto-configuration (and shown in manual setup).
 * Kept compact (< 128 B) while supplying every field [SeerrInboundWebhookClassifier] uses.
 */
const val MIRU_SEERR_WEBHOOK_JSON_TEMPLATE: String =
    """{"notification_type":"{{notification_type}}","event":"{{event}}","subject":"{{subject}}"}"""

data class SeerrInboundWebhookStatus(
    val configured: Boolean,
    val seerrInstanceId: String? = null,
    val requestsEnabled: Boolean = false,
    val issuesEnabled: Boolean = false,
    val endpoint: InboundWebhookEndpointItem? = null,
    val managedRemotely: Boolean = false,
    val remoteEnabled: Boolean? = null,
    val remoteConfigured: Boolean? = null,
    val remoteMatchesMiru: Boolean? = null,
    val remoteUrlHost: String? = null,
    val remoteProbeError: String? = null,
    val topicsOutOfSync: Boolean = false,
)

data class AutoConfigureSeerrWebhookCommand(
    val miruBaseUrl: String,
    val overwriteExisting: Boolean = false,
    val sendTest: Boolean = true,
)

data class AutoConfiguredSeerrWebhookResult(
    val endpoint: InboundWebhookEndpointItem,
    val testResult: SeerrWebhookTestResult? = null,
    val testError: String? = null,
)

data class SeerrInboundWebhookTestOutcome(
    val endpoint: InboundWebhookEndpointItem,
    val testResult: SeerrWebhookTestResult,
)

data class RemoveSeerrInboundWebhookResult(
    val removed: Boolean,
    val remoteCleanupWarning: String? = null,
)

/**
 * Coordinates one-click inbound webhook auto-configuration, live testing, atomic Bearer secret
 * rotation, and safe removal for Seerr's global Webhook notification agent
 * (`/api/v1/settings/notifications/webhook{,/test}`).
 *
 * Works identically for UI-managed and env-managed (`SEERR_URL`/`SEERR_API_KEY`) Seerr
 * deployments without requiring `MIRU_ENCRYPTION_KEY`, because Seerr natively sends
 * `Authorization: Bearer <secret>` (hashed at rest in Miru via SHA-256).
 */
@Suppress("TooManyFunctions")
class SeerrInboundWebhookService(
    private val externalIntegrationService: ExternalIntegrationService,
    private val seerrWebhookClient: SeerrWebhookSettingsPort,
    private val inboundWebhookService: InboundWebhookService,
    private val mediaRequestsEnabled: Boolean = true,
    private val reportedIssuesEnabled: Boolean = true,
) {
    private val logger = LoggerFactory.getLogger(SeerrInboundWebhookService::class.java)
    private val seerrLock = Mutex()

    /** Serializes external lifecycle mutations (such as deleting the Seerr integration) with webhook mutations. */
    suspend fun <T> withExclusiveLock(block: suspend () -> T): T = seerrLock.withLock { block() }

    suspend fun getStatus(principal: MiruPrincipal): Either<MiruError, SeerrInboundWebhookStatus> =
        either {
            principal.requireAdmin().bind()
            val summary = externalIntegrationService.get(IntegrationType.SEERR).bind()
                ?: return@either SeerrInboundWebhookStatus(configured = false)
            val settings = SeerrConfigJson.parse(summary.configJson, recordEnabled = summary.enabled)
            val endpoints =
                inboundWebhookService
                    .findEndpointsBySource(principal, IntegrationType.SEERR.wireValue, summary.id)
                    .bind()
            val primaryEndpoint = pickPrimaryEndpoint(endpoints)

            var remoteEnabled: Boolean? = null
            var remoteConfigured: Boolean? = null
            var remoteMatchesMiru: Boolean? = null
            var remoteUrlHost: String? = null
            var remoteTypes: Int? = null
            var remoteProbeError: String? = null

            externalIntegrationService.resolve(IntegrationType.SEERR).fold(
                ifLeft = { err -> remoteProbeError = sanitizeRemoteMessage(err) },
                ifRight = { resolved ->
                    val apiKey = resolved?.secret?.trim()?.takeIf(String::isNotEmpty)
                    if (resolved != null && apiKey != null) {
                        seerrWebhookClient.getWebhookSettings(resolved.baseUrl, apiKey).fold(
                            ifLeft = { err -> remoteProbeError = sanitizeRemoteMessage(err) },
                            ifRight = { remote ->
                                remoteEnabled = remote.enabled
                                remoteConfigured = remote.webhookUrl.isNotBlank()
                                remoteUrlHost = extractSafeRemoteHost(remote.webhookUrl)
                                remoteTypes = remote.types
                                remoteMatchesMiru =
                                    primaryEndpoint != null &&
                                    seerrWebhookTargetsMiruEndpoint(
                                        remoteWebhookUrl = remote.webhookUrl,
                                        endpointId = primaryEndpoint.id,
                                        expectedBaseUrl = primaryEndpoint.receiverBaseUrl,
                                    )
                            },
                        )
                    }
                },
            )

            val managedRemotely =
                primaryEndpoint != null &&
                    !primaryEndpoint.externalWebhookId.isNullOrBlank() &&
                    remoteMatchesMiru != false &&
                    remoteProbeError == null
            val effectiveRequests = effectiveRequestsEnabled(settings)
            val effectiveIssues = effectiveIssuesEnabled(settings)
            val anyEffectiveFeature = effectiveRequests || effectiveIssues
            val expectedTopics = desiredTopicsFor(settings)
            val expectedMask =
                SeerrNotificationTypeFlags.forTopics(
                    requestsEnabled = InboundWebhookTopic.MEDIA_REQUESTS in expectedTopics,
                    issuesEnabled = InboundWebhookTopic.REPORTED_ISSUES in expectedTopics,
                )
            val localTopicsDrift =
                primaryEndpoint != null &&
                    anyEffectiveFeature &&
                    primaryEndpoint.allowedTopics.toSet() != expectedTopics.toSet()
            val remoteTypesDrift =
                primaryEndpoint != null &&
                    remoteMatchesMiru == true &&
                    remoteTypes != null &&
                    anyEffectiveFeature &&
                    remoteTypes != expectedMask
            val topicsOutOfSync = localTopicsDrift || remoteTypesDrift

            SeerrInboundWebhookStatus(
                configured = true,
                seerrInstanceId = summary.id,
                requestsEnabled = effectiveRequests,
                issuesEnabled = effectiveIssues,
                endpoint = primaryEndpoint,
                managedRemotely = managedRemotely,
                remoteEnabled = remoteEnabled,
                remoteConfigured = remoteConfigured,
                remoteMatchesMiru = remoteMatchesMiru,
                remoteUrlHost = remoteUrlHost,
                remoteProbeError = remoteProbeError,
                topicsOutOfSync = topicsOutOfSync,
            )
        }

    suspend fun autoConfigure(
        principal: MiruPrincipal,
        command: AutoConfigureSeerrWebhookCommand,
    ): Either<MiruError, AutoConfiguredSeerrWebhookResult> =
        either {
            principal.requireAdmin().bind()
            ensureAnySyncFeatureEnabled().bind()
            seerrLock.withLock {
                either {
                    val normalizedBaseUrl = validateSeerrMiruBaseUrl(command.miruBaseUrl).bind()
                    val ctx = resolveSeerrCredentialsAndSettings().bind()

                    val existing =
                        inboundWebhookService
                            .findEndpointsBySource(principal, IntegrationType.SEERR.wireValue, ctx.instanceId)
                            .bind()
                    ensure(existing.isEmpty()) {
                        MiruError.Conflict(
                            "An inbound webhook is already configured for Seerr. Edit or remove it first, or rotate its secret.",
                        )
                    }

                    val remote = seerrWebhookClient.getWebhookSettings(ctx.baseUrl, ctx.apiKey).bind()
                    ensureOverwriteAllowed(
                        remote = remote,
                        ownedEndpointId = null,
                        ownedReceiverBaseUrl = null,
                        overwriteExisting = command.overwriteExisting,
                    ).bind()

                    val desiredTopics = desiredTopicsFor(ctx.settings)
                    val created =
                        inboundWebhookService
                            .createEndpoint(
                                principal = principal,
                                command =
                                    CreateInboundWebhookCommand(
                                        name = SEERR_AUTO_ENDPOINT_NAME,
                                        classifierKey = SeerrInboundWebhookClassifier.CLASSIFIER_KEY,
                                        sourceType = IntegrationType.SEERR.wireValue,
                                        sourceInstanceId = ctx.instanceId,
                                        allowedTopics = desiredTopics,
                                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                                        externalWebhookId = SEERR_MANAGED_WEBHOOK_EXTERNAL_ID,
                                        receiverBaseUrl = normalizedBaseUrl,
                                        enabled = true,
                                    ),
                            ).bind()

                    val targetRemote =
                        buildMiruSeerrWebhookSettings(
                            normalizedBaseUrl = normalizedBaseUrl,
                            endpointId = created.endpoint.id,
                            rawSecret = created.secret,
                            topics = desiredTopics,
                        )

                    pushRemoteSettingsWithRollback(
                        ctx = ctx,
                        targetRemote = targetRemote,
                        rollback = {
                            inboundWebhookService.deleteEndpointInternal(created.endpoint.id).onLeft { rollbackErr ->
                                logger.warn(
                                    "Failed rolling back Seerr inbound webhook endpoint {} {}",
                                    kv("endpointId", created.endpoint.id),
                                    kv("error", rollbackErr.message),
                                )
                            }
                        },
                    ).bind()

                    logger.info(
                        "Auto-configured Seerr inbound webhook {} {} {}",
                        kv("event", "seerr_inbound_webhook_auto_configured"),
                        kv("actor", principal.username),
                        kv("endpointId", created.endpoint.id),
                    )

                    runOptionalTestAndReload(
                        principal = principal,
                        ctx = ctx,
                        endpoint = created.endpoint,
                        remoteSettings = targetRemote,
                        sendTest = command.sendTest,
                    )
                }
            }.bind()
        }

    /**
     * Reconfigures the existing Seerr-bound Miru inbound webhook in place (preserving endpoint ID
     * and receipt history, updating Miru's base URL, re-syncing allowed topics & Seerr event
     * bitmask, preserving non-`Authorization` custom headers on owned webhooks, and rotating the
     * Bearer secret atomically with rollback if Seerr rejects the write).
     */
    suspend fun reconfigure(
        principal: MiruPrincipal,
        command: AutoConfigureSeerrWebhookCommand,
    ): Either<MiruError, AutoConfiguredSeerrWebhookResult> =
        either {
            principal.requireAdmin().bind()
            ensureAnySyncFeatureEnabled().bind()
            seerrLock.withLock {
                either {
                    val normalizedBaseUrl = validateSeerrMiruBaseUrl(command.miruBaseUrl).bind()
                    val ctx = resolveSeerrCredentialsAndSettings().bind()

                    val existing =
                        inboundWebhookService
                            .findEndpointsBySource(principal, IntegrationType.SEERR.wireValue, ctx.instanceId)
                            .bind()
                    val targetEndpoint =
                        pickPrimaryEndpoint(existing)
                            ?: raise(MiruError.NotFound(resource = "Inbound webhook for Seerr", id = ctx.instanceId))
                    ensureBearerAuthMode(targetEndpoint).bind()

                    val remote = seerrWebhookClient.getWebhookSettings(ctx.baseUrl, ctx.apiKey).bind()
                    ensureOverwriteAllowed(
                        remote = remote,
                        ownedEndpointId = targetEndpoint.id,
                        ownedReceiverBaseUrl = targetEndpoint.receiverBaseUrl,
                        overwriteExisting = command.overwriteExisting,
                    ).bind()

                    val alreadyOwnedRemotely =
                        seerrWebhookTargetsMiruEndpoint(
                            remoteWebhookUrl = remote.webhookUrl,
                            endpointId = targetEndpoint.id,
                            expectedBaseUrl = targetEndpoint.receiverBaseUrl,
                        )
                    val preservedHeaders =
                        if (alreadyOwnedRemotely) {
                            stripAuthorizationCustomHeaders(remote.customHeaders)
                        } else {
                            emptyList()
                        }
                    val desiredTopics =
                        if (!effectiveRequestsEnabled(ctx.settings) && !effectiveIssuesEnabled(ctx.settings)) {
                            targetEndpoint.allowedTopics
                                .filter(::isTopicEnvEnabled)
                                .ifEmpty { desiredTopicsFor(ctx.settings) }
                        } else {
                            desiredTopicsFor(ctx.settings)
                        }
                    val reconfigured =
                        inboundWebhookService
                            .reconfigureEndpointWithFreshSecret(
                                principal = principal,
                                endpointId = targetEndpoint.id,
                                allowedTopics = desiredTopics,
                                externalWebhookId = SEERR_MANAGED_WEBHOOK_EXTERNAL_ID,
                                receiverBaseUrl = normalizedBaseUrl,
                                classifierKey = SeerrInboundWebhookClassifier.CLASSIFIER_KEY,
                                enabled = true,
                            ).bind()

                    val targetRemote =
                        buildMiruSeerrWebhookSettings(
                            normalizedBaseUrl = normalizedBaseUrl,
                            endpointId = reconfigured.rotated.endpoint.id,
                            rawSecret = reconfigured.rotated.secret,
                            topics = desiredTopics,
                            customHeaders = preservedHeaders,
                        )

                    pushRemoteSettingsWithRollback(
                        ctx = ctx,
                        targetRemote = targetRemote,
                        rollback = {
                            inboundWebhookService.restoreEndpointSnapshot(reconfigured.previousRecord).onLeft { rollbackErr ->
                                logger.warn(
                                    "Failed restoring Seerr inbound webhook snapshot after remote error {} {}",
                                    kv("endpointId", targetEndpoint.id),
                                    kv("error", rollbackErr.message),
                                )
                            }
                        },
                    ).bind()

                    logger.info(
                        "Reconfigured Seerr inbound webhook {} {} {}",
                        kv("event", "seerr_inbound_webhook_reconfigured"),
                        kv("actor", principal.username),
                        kv("endpointId", reconfigured.rotated.endpoint.id),
                    )

                    runOptionalTestAndReload(
                        principal = principal,
                        ctx = ctx,
                        endpoint = reconfigured.rotated.endpoint,
                        remoteSettings = targetRemote,
                        sendTest = command.sendTest,
                    )
                }
            }.bind()
        }

    suspend fun testConfiguredWebhook(principal: MiruPrincipal): Either<MiruError, SeerrInboundWebhookTestOutcome> =
        either {
            principal.requireAdmin().bind()
            ensureAnySyncFeatureEnabled().bind()
            seerrLock.withLock {
                either {
                    val ctx = resolveSeerrCredentialsAndSettings().bind()
                    val endpoint = findSeerrEndpointOrRaise(principal, ctx.instanceId).bind()
                    ensureBearerAuthMode(endpoint).bind()
                    ensure(endpoint.enabled) {
                        MiruError.Conflict(
                            "This Seerr inbound webhook endpoint is currently disabled in Miru. Re-enable it in Webhooks before testing.",
                        )
                    }
                    val remote = seerrWebhookClient.getWebhookSettings(ctx.baseUrl, ctx.apiKey).bind()
                    ensure(
                        seerrWebhookTargetsMiruEndpoint(
                            remoteWebhookUrl = remote.webhookUrl,
                            endpointId = endpoint.id,
                            expectedBaseUrl = endpoint.receiverBaseUrl,
                        ),
                    ) {
                        MiruError.Conflict(
                            "Seerr's webhook settings do not currently point to this Miru endpoint. Edit or re-apply the webhook first.",
                        )
                    }

                    val safePayload =
                        if (isValidJsonObject(remote.jsonPayload)) {
                            remote.jsonPayload
                        } else {
                            MIRU_SEERR_WEBHOOK_JSON_TEMPLATE
                        }
                    val testSettings =
                        remote.copy(
                            enabled = true,
                            jsonPayload = safePayload,
                            customHeaders = stripAuthorizationCustomHeaders(remote.customHeaders),
                        )
                    val rawResult = seerrWebhookClient.testWebhookSettings(ctx.baseUrl, ctx.apiKey, testSettings).bind()
                    val testResult =
                        if (rawResult.ok && !remote.enabled) {
                            rawResult.copy(
                                message =
                                    "Test notification delivered from Seerr, but Seerr's webhook agent is currently disabled upstream. " +
                                        "Click Edit to re-enable live deliveries.",
                            )
                        } else {
                            rawResult
                        }
                    val reloaded = reloadEndpoint(principal, ctx.instanceId, endpoint)
                    SeerrInboundWebhookTestOutcome(endpoint = reloaded, testResult = testResult)
                }
            }.bind()
        }

    suspend fun rotateConfiguredWebhookSecret(principal: MiruPrincipal): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            principal.requireAdmin().bind()
            ensureAnySyncFeatureEnabled().bind()
            seerrLock.withLock {
                either {
                    val ctx = resolveSeerrCredentialsAndSettings().bind()
                    val endpoint = findSeerrEndpointOrRaise(principal, ctx.instanceId).bind()
                    ensureBearerAuthMode(endpoint).bind()
                    val remote = seerrWebhookClient.getWebhookSettings(ctx.baseUrl, ctx.apiKey).bind()
                    ensure(
                        seerrWebhookTargetsMiruEndpoint(
                            remoteWebhookUrl = remote.webhookUrl,
                            endpointId = endpoint.id,
                            expectedBaseUrl = endpoint.receiverBaseUrl,
                        ),
                    ) {
                        MiruError.Conflict(
                            "Seerr's webhook settings do not currently point to this Miru endpoint. " +
                                "Refusing to rotate the authorization header on an unrelated webhook.",
                        )
                    }

                    val reconfigured =
                        inboundWebhookService
                            .reconfigureEndpointWithFreshSecret(
                                principal = principal,
                                endpointId = endpoint.id,
                                allowedTopics = endpoint.allowedTopics,
                                externalWebhookId = endpoint.externalWebhookId ?: SEERR_MANAGED_WEBHOOK_EXTERNAL_ID,
                                receiverBaseUrl = endpoint.receiverBaseUrl,
                                enabled = endpoint.enabled,
                            ).bind()

                    val safePayload =
                        if (isValidJsonObject(remote.jsonPayload)) {
                            remote.jsonPayload
                        } else {
                            MIRU_SEERR_WEBHOOK_JSON_TEMPLATE
                        }
                    val updatedRemote =
                        remote.copy(
                            enabled = remote.enabled,
                            authHeader = "Bearer ${reconfigured.rotated.secret}",
                            jsonPayload = safePayload,
                            customHeaders = stripAuthorizationCustomHeaders(remote.customHeaders),
                        )
                    pushRemoteSettingsWithRollback(
                        ctx = ctx,
                        targetRemote = updatedRemote,
                        rollback = {
                            inboundWebhookService.restoreEndpointSnapshot(reconfigured.previousRecord).onLeft { rollbackErr ->
                                logger.warn(
                                    "Failed restoring Seerr inbound webhook secret after remote rotation failure {} {}",
                                    kv("endpointId", endpoint.id),
                                    kv("error", rollbackErr.message),
                                )
                            }
                        },
                    ).bind()

                    logger.info(
                        "Rotated Seerr inbound webhook secret {} {} {}",
                        kv("event", "seerr_inbound_webhook_secret_rotated"),
                        kv("actor", principal.username),
                        kv("endpointId", reconfigured.rotated.endpoint.id),
                    )
                    reconfigured.rotated.endpoint
                }
            }.bind()
        }

    suspend fun removeConfiguredWebhook(principal: MiruPrincipal): Either<MiruError, RemoveSeerrInboundWebhookResult> =
        either {
            principal.requireAdmin().bind()
            seerrLock.withLock {
                either {
                    val summary =
                        externalIntegrationService.get(IntegrationType.SEERR).bind()
                            ?: raise(MiruError.NotFound(resource = "External integration", id = IntegrationType.SEERR.wireValue))
                    val endpoints =
                        inboundWebhookService
                            .findEndpointsBySource(principal, IntegrationType.SEERR.wireValue, summary.id)
                            .bind()
                    ensure(endpoints.isNotEmpty()) {
                        MiruError.NotFound(resource = "Inbound webhook for Seerr", id = summary.id)
                    }

                    val remoteCleanupWarning =
                        when (val outcome = disableRemoteWebhookIfPointingToMiru(endpoints)) {
                            RemoteCleanupOutcome.Clean -> null
                            is RemoteCleanupOutcome.Warning -> outcome.message
                        }

                    for (endpoint in endpoints) {
                        inboundWebhookService.deleteEndpoint(principal, endpoint.id).bind()
                    }

                    logger.info(
                        "Removed Seerr inbound webhook {} {} {}",
                        kv("event", "seerr_inbound_webhook_removed"),
                        kv("actor", principal.username),
                        kv("count", endpoints.size),
                    )
                    RemoveSeerrInboundWebhookResult(
                        removed = true,
                        remoteCleanupWarning = remoteCleanupWarning,
                    )
                }
            }.bind()
        }

    /**
     * Migrates any Seerr inbound webhook endpoints created while Seerr was env-managed
     * (`sourceInstanceId = "env:seerr"`) to the newly persisted DB integration ID.
     */
    suspend fun migrateEnvManagedWebhooks(newInstanceId: String) {
        seerrLock.withLock {
            inboundWebhookService
                .rebindSourceInstanceInternal(
                    sourceType = IntegrationType.SEERR.wireValue,
                    fromInstanceId = SEERR_ENV_DEFAULT_INSTANCE_ID,
                    toInstanceId = newInstanceId,
                ).onLeft { err ->
                    logger.warn(
                        "Failed migrating env-managed Seerr inbound webhook endpoints {} {}",
                        kv("newInstanceId", newInstanceId),
                        kv("error", err.message),
                    )
                }
        }
    }

    /**
     * Best-effort cleanup acquiring [seerrLock] directly (for standalone callers/tests).
     */
    suspend fun cleanupForSeerrRemoval() {
        seerrLock.withLock {
            cleanupForSeerrRemovalLocked()
        }
    }

    /**
     * Best-effort cleanup invoked while the caller already holds [withExclusiveLock] immediately
     * before the Seerr integration row is deleted from the database. Disables Seerr's webhook ONLY
     * when it still points to Miru's endpoint, then deletes local Seerr-bound inbound webhook rows.
     */
    suspend fun cleanupForSeerrRemovalLocked() {
        val summary = externalIntegrationService.get(IntegrationType.SEERR).getOrNull() ?: return
        val endpoints =
            inboundWebhookService
                .findEndpointsBySourceInternal(IntegrationType.SEERR.wireValue, summary.id)
                .getOrNull()
                .orEmpty()
        if (endpoints.isEmpty()) return

        val outcome =
            withTimeoutOrNull(SEERR_REMOVE_CLEANUP_TIMEOUT_MS) {
                disableRemoteWebhookIfPointingToMiru(endpoints)
            }
        when (outcome) {
            null ->
                logger.warn(
                    "Timed out disabling Seerr webhook after {} ms during integration removal",
                    SEERR_REMOVE_CLEANUP_TIMEOUT_MS,
                )
            is RemoteCleanupOutcome.Warning ->
                logger.warn("Remote Seerr webhook cleanup warning during integration removal: {}", outcome.message)
            RemoteCleanupOutcome.Clean -> Unit
        }
        for (endpoint in endpoints) {
            inboundWebhookService.deleteEndpointInternal(endpoint.id).onLeft { err ->
                logger.warn(
                    "Failed deleting Seerr inbound webhook during integration removal {} {}",
                    kv("endpointId", endpoint.id),
                    kv("error", err.message),
                )
            }
        }
    }

    private sealed interface RemoteCleanupOutcome {
        data object Clean : RemoteCleanupOutcome

        data class Warning(
            val message: String,
        ) : RemoteCleanupOutcome
    }

    private suspend fun disableRemoteWebhookIfPointingToMiru(
        localEndpoints: List<InboundWebhookEndpointItem>,
    ): RemoteCleanupOutcome {
        val resolved =
            externalIntegrationService.resolve(IntegrationType.SEERR).fold(
                ifLeft = { err ->
                    return RemoteCleanupOutcome.Warning(
                        "Removed Miru's inbound webhook, but could not load Seerr credentials: ${sanitizeRemoteMessage(err)}",
                    )
                },
                ifRight = { it ?: return RemoteCleanupOutcome.Clean },
            )
        val apiKey = resolved.secret?.trim()?.takeIf(String::isNotEmpty) ?: return RemoteCleanupOutcome.Clean
        val remote =
            seerrWebhookClient.getWebhookSettings(resolved.baseUrl, apiKey).fold(
                ifLeft = { err ->
                    return RemoteCleanupOutcome.Warning(
                        "Removed Miru's inbound webhook, but could not check Seerr's webhook settings: ${sanitizeRemoteMessage(err)}",
                    )
                },
                ifRight = { it },
            )
        val matchesMiru =
            localEndpoints.any { ep ->
                seerrWebhookTargetsMiruEndpoint(
                    remoteWebhookUrl = remote.webhookUrl,
                    endpointId = ep.id,
                    expectedBaseUrl = ep.receiverBaseUrl,
                )
            }
        if (!matchesMiru) {
            return RemoteCleanupOutcome.Clean
        }
        val cleared =
            remote.copy(
                enabled = false,
                types = 0,
                webhookUrl = "",
                authHeader = "",
                jsonPayload = "{}",
                customHeaders = emptyList(),
            )
        return seerrWebhookClient.updateWebhookSettings(resolved.baseUrl, apiKey, cleared).fold(
            ifLeft = { err ->
                RemoteCleanupOutcome.Warning(
                    "Removed Miru's inbound webhook, but could not disable the webhook in Seerr: ${sanitizeRemoteMessage(err)}",
                )
            },
            ifRight = { RemoteCleanupOutcome.Clean },
        )
    }

    /**
     * Pushes [targetRemote] to Seerr and runs [rollback] on failure or coroutine cancellation.
     * On ambiguous transport failures (`TIMEOUT` / `NETWORK_ERROR`), probes Seerr once before
     * rolling back so a persisted remote write does not cause secret split-brain.
     */
    private suspend fun pushRemoteSettingsWithRollback(
        ctx: ResolvedSeerrWebhookContext,
        targetRemote: SeerrWebhookAgentSettings,
        rollback: suspend () -> Unit,
    ): Either<MiruError, Unit> =
        either {
            val remoteResult =
                try {
                    seerrWebhookClient.updateWebhookSettings(ctx.baseUrl, ctx.apiKey, targetRemote)
                } catch (ce: CancellationException) {
                    withContext(NonCancellable) { rollback() }
                    throw ce
                }
            remoteResult.onLeft { err ->
                val confirmedApplied =
                    err is MiruError.UpstreamUnavailable &&
                        (err.reason == UpstreamFailureReason.TIMEOUT || err.reason == UpstreamFailureReason.NETWORK_ERROR) &&
                        didRemotePersistSettings(ctx, targetRemote)
                if (!confirmedApplied) {
                    withContext(NonCancellable) { rollback() }
                    raise(err)
                }
            }
        }

    private suspend fun didRemotePersistSettings(
        ctx: ResolvedSeerrWebhookContext,
        targetRemote: SeerrWebhookAgentSettings,
    ): Boolean {
        val probed = seerrWebhookClient.getWebhookSettings(ctx.baseUrl, ctx.apiKey).getOrNull() ?: return false
        return probed.webhookUrl.trim() == targetRemote.webhookUrl.trim() &&
            probed.authHeader.trim() == targetRemote.authHeader.trim()
    }

    private suspend fun resolveSeerrCredentialsAndSettings(): Either<MiruError, ResolvedSeerrWebhookContext> =
        either {
            val resolved =
                externalIntegrationService.resolve(IntegrationType.SEERR).bind()
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Configure and save Seerr before setting up an inbound webhook.",
                        ),
                    )
            val apiKey =
                resolved.secret?.trim()?.takeIf(String::isNotEmpty)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Seerr API key is required to manage webhook settings.",
                            fieldErrors = mapOf("apiKey" to "is required"),
                        ),
                    )
            val settings = SeerrConfigJson.parse(resolved.configJson, recordEnabled = resolved.enabled)
            ResolvedSeerrWebhookContext(
                instanceId = resolved.id,
                baseUrl = resolved.baseUrl,
                apiKey = apiKey,
                settings = settings,
            )
        }

    private suspend fun findSeerrEndpointOrRaise(
        principal: MiruPrincipal,
        instanceId: String,
    ): Either<MiruError, InboundWebhookEndpointItem> =
        either {
            val endpoints =
                inboundWebhookService
                    .findEndpointsBySource(principal, IntegrationType.SEERR.wireValue, instanceId)
                    .bind()
            pickPrimaryEndpoint(endpoints)
                ?: raise(MiruError.NotFound(resource = "Inbound webhook for Seerr", id = instanceId))
        }

    private fun ensureBearerAuthMode(endpoint: InboundWebhookEndpointItem): Either<MiruError.Conflict, Unit> =
        either {
            ensure(endpoint.authMode == InboundWebhookAuthMode.BEARER_TOKEN) {
                MiruError.Conflict(
                    "Seerr auto-configuration requires a Bearer Token inbound webhook endpoint. " +
                        "Remove the existing manual endpoint first before auto-configuring in Seerr.",
                )
            }
        }

    private suspend fun runOptionalTestAndReload(
        principal: MiruPrincipal,
        ctx: ResolvedSeerrWebhookContext,
        endpoint: InboundWebhookEndpointItem,
        remoteSettings: SeerrWebhookAgentSettings,
        sendTest: Boolean,
    ): AutoConfiguredSeerrWebhookResult {
        var testResult: SeerrWebhookTestResult? = null
        var testError: String? = null
        if (sendTest) {
            seerrWebhookClient.testWebhookSettings(ctx.baseUrl, ctx.apiKey, remoteSettings).fold(
                ifLeft = { err -> testError = sanitizeRemoteMessage(err) },
                ifRight = { res -> testResult = res },
            )
        }
        val reloaded = reloadEndpoint(principal, ctx.instanceId, endpoint)
        return AutoConfiguredSeerrWebhookResult(
            endpoint = reloaded,
            testResult = testResult,
            testError = testError,
        )
    }

    private suspend fun reloadEndpoint(
        principal: MiruPrincipal,
        instanceId: String,
        fallback: InboundWebhookEndpointItem,
    ): InboundWebhookEndpointItem =
        inboundWebhookService
            .findEndpointsBySource(principal, IntegrationType.SEERR.wireValue, instanceId)
            .getOrNull()
            ?.firstOrNull { it.id == fallback.id }
            ?: fallback

    private fun ensureOverwriteAllowed(
        remote: SeerrWebhookAgentSettings,
        ownedEndpointId: String?,
        ownedReceiverBaseUrl: String?,
        overwriteExisting: Boolean,
    ): Either<MiruError.Conflict, Unit> =
        either {
            if (!remote.enabled || remote.webhookUrl.isBlank()) return@either
            if (ownedEndpointId != null &&
                seerrWebhookTargetsMiruEndpoint(remote.webhookUrl, ownedEndpointId, ownedReceiverBaseUrl)
            ) {
                return@either
            }
            ensure(overwriteExisting) {
                val host = extractSafeRemoteHost(remote.webhookUrl) ?: "another destination"
                MiruError.Conflict(
                    "Seerr already has an active webhook configured for $host. " +
                        "Confirm overwriting the existing webhook, or leave Seerr's webhook unchanged and use scheduled syncs.",
                )
            }
        }

    private fun effectiveRequestsEnabled(settings: SeerrConfigSettings): Boolean =
        mediaRequestsEnabled && settings.requestsEnabled

    private fun effectiveIssuesEnabled(settings: SeerrConfigSettings): Boolean =
        reportedIssuesEnabled && settings.issuesEnabled

    private fun isTopicEnvEnabled(topic: InboundWebhookTopic): Boolean =
        when (topic) {
            InboundWebhookTopic.MEDIA_REQUESTS -> mediaRequestsEnabled
            InboundWebhookTopic.REPORTED_ISSUES -> reportedIssuesEnabled
            else -> true
        }

    private fun ensureAnySyncFeatureEnabled(): Either<MiruError.Conflict, Unit> =
        either {
            ensure(mediaRequestsEnabled || reportedIssuesEnabled) {
                MiruError.Conflict(
                    "Seerr instant sync webhooks require at least one of ENABLE_MEDIA_REQUESTS " +
                        "or ENABLE_REPORTED_ISSUES to be enabled.",
                )
            }
        }

    private fun desiredTopicsFor(settings: SeerrConfigSettings): List<InboundWebhookTopic> {
        val topics =
            buildList {
                if (effectiveRequestsEnabled(settings)) add(InboundWebhookTopic.MEDIA_REQUESTS)
                if (effectiveIssuesEnabled(settings)) add(InboundWebhookTopic.REPORTED_ISSUES)
            }
        if (topics.isNotEmpty()) return topics
        return buildList {
            if (mediaRequestsEnabled) add(InboundWebhookTopic.MEDIA_REQUESTS)
            if (reportedIssuesEnabled) add(InboundWebhookTopic.REPORTED_ISSUES)
        }
    }

    private fun buildMiruSeerrWebhookSettings(
        normalizedBaseUrl: String,
        endpointId: String,
        rawSecret: String,
        topics: List<InboundWebhookTopic>,
        customHeaders: List<SeerrWebhookCustomHeader> = emptyList(),
    ): SeerrWebhookAgentSettings {
        val requestsEnabled = InboundWebhookTopic.MEDIA_REQUESTS in topics
        val issuesEnabled = InboundWebhookTopic.REPORTED_ISSUES in topics
        return SeerrWebhookAgentSettings(
            enabled = true,
            embedPoster = false,
            types =
                SeerrNotificationTypeFlags.forTopics(
                    requestsEnabled = requestsEnabled,
                    issuesEnabled = issuesEnabled,
                ),
            webhookUrl = "$normalizedBaseUrl${InboundWebhookService.INBOUND_RECEIVER_PATH_PREFIX}$endpointId",
            authHeader = "Bearer $rawSecret",
            jsonPayload = MIRU_SEERR_WEBHOOK_JSON_TEMPLATE,
            customHeaders = customHeaders,
            supportVariables = false,
        )
    }

    private fun stripAuthorizationCustomHeaders(
        headers: List<SeerrWebhookCustomHeader>,
    ): List<SeerrWebhookCustomHeader> =
        headers.filterNot { it.key.trim().equals("authorization", ignoreCase = true) }

    private fun isValidJsonObject(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        return Either.catch { MiruJson.parseToJsonElement(trimmed) is JsonObject }.getOrNull() == true
    }

    private fun sanitizeRemoteMessage(err: MiruError): String {
        val scrubbedUrls = URL_WITH_PATH_REGEX.replace(err.message) { match ->
            val host = extractSafeRemoteHost(match.value)
            if (host != null) "$host/***" else "<redacted-url>"
        }
        return UrlRedactor.sanitizeErrorMessage(scrubbedUrls)
    }

    private fun pickPrimaryEndpoint(endpoints: List<InboundWebhookEndpointItem>): InboundWebhookEndpointItem? =
        endpoints.firstOrNull { !it.externalWebhookId.isNullOrBlank() } ?: endpoints.firstOrNull()

    private fun validateSeerrMiruBaseUrl(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim().trimEnd('/')
            ensure(trimmed.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL is required",
                    fieldErrors = mapOf("miruBaseUrl" to "Enter the URL Seerr can use to reach Miru."),
                )
            }
            ensure(trimmed.length <= MAX_SEERR_RECEIVER_BASE_URL_LENGTH) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL must be $MAX_SEERR_RECEIVER_BASE_URL_LENGTH characters or fewer",
                    fieldErrors =
                        mapOf(
                            "miruBaseUrl" to
                                "Base URL must be $MAX_SEERR_RECEIVER_BASE_URL_LENGTH characters or fewer.",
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
                            fieldErrors = mapOf("miruBaseUrl" to "Enter a valid http:// or https:// URL."),
                        ),
                    )
            val scheme = parsed.scheme?.lowercase(Locale.ROOT)
            ensure(scheme == "http" || scheme == "https") {
                MiruError.ValidationError(
                    message = "Miru webhook base URL must start with http:// or https://",
                    fieldErrors = mapOf("miruBaseUrl" to "URL must start with http:// or https://."),
                )
            }
            ensure(!parsed.host.isNullOrBlank() && parsed.rawUserInfo == null) {
                MiruError.ValidationError(
                    message = "Miru webhook base URL must include a valid host without embedded credentials",
                    fieldErrors = mapOf("miruBaseUrl" to "Enter a valid host without embedded username or password."),
                )
            }
            trimmed
        }

    private data class ResolvedSeerrWebhookContext(
        val instanceId: String,
        val baseUrl: String,
        val apiKey: String,
        val settings: SeerrConfigSettings,
    ) {
        override fun toString(): String =
            "ResolvedSeerrWebhookContext(instanceId=$instanceId, baseUrl=$baseUrl, apiKey=***, settings=$settings)"
    }
}

internal fun seerrWebhookTargetsMiruEndpoint(
    remoteWebhookUrl: String,
    endpointId: String,
    expectedBaseUrl: String? = null,
): Boolean {
    val trimmed = remoteWebhookUrl.trim()
    if (trimmed.isEmpty() || endpointId.isBlank()) return false
    val uri = Either.catch { URI(trimmed) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "http" && scheme != "https") return false
    val host = uri.host?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return false
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return false

    val normalizedRawPath = uri.rawPath?.trimEnd('/') ?: return false
    val expectedSuffix = "${InboundWebhookService.INBOUND_RECEIVER_PATH_PREFIX}$endpointId"

    val trimmedBase = expectedBaseUrl?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty)
    if (trimmedBase != null) {
        val baseUri = Either.catch { URI(trimmedBase) }.getOrNull() ?: return false
        val baseScheme = baseUri.scheme?.lowercase(Locale.ROOT) ?: return false
        val baseHost = baseUri.host?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) ?: return false
        if (scheme != baseScheme || host != baseHost) return false
        if (normalizedPort(scheme, uri.port) != normalizedPort(baseScheme, baseUri.port)) return false
        val expectedRawPath = "${baseUri.rawPath.orEmpty().trimEnd('/')}$expectedSuffix"
        return normalizedRawPath == expectedRawPath
    }

    return normalizedRawPath.endsWith(expectedSuffix, ignoreCase = false)
}

private fun normalizedPort(
    scheme: String,
    port: Int,
): Int =
    when {
        port > 0 -> port
        scheme == "https" -> HTTPS_DEFAULT_PORT
        else -> HTTP_DEFAULT_PORT
    }

internal fun extractSafeRemoteHost(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    val uri = Either.catch { URI(trimmed) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.trim()?.takeIf(String::isNotEmpty) ?: return null
    return if (uri.port > 0) "$host:${uri.port}" else host
}
