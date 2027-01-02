package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.ServerSummary
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.persistence.model.AllowSelfLinkingUpdate
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.MediaServerSlug
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.Either
import arrow.core.left
import kotlinx.coroutines.CompletableDeferred
import org.slf4j.Logger
import java.util.concurrent.atomic.AtomicReference

internal data class RegistrationProbeContext(
    val generation: Long,
    val adapter: MediaServerAdapter,
    val normalizedBaseUrl: String,
    val credentialSource: CredentialSource,
)

internal class InFlightHealthProbe(
    val generation: Long,
    val adapter: MediaServerAdapter,
    val deferred: CompletableDeferred<Either<MiruError, ServerIdentity>?> = CompletableDeferred(),
)

internal sealed interface RegistrationProbePlan {
    data class Immediate(
        val outcome: Either<MiruError, String>,
    ) : RegistrationProbePlan

    data class RunProbe(
        val context: RegistrationProbeContext,
        val inFlight: InFlightHealthProbe,
    ) : RegistrationProbePlan

    data class AwaitProbe(
        val context: RegistrationProbeContext,
        val inFlight: InFlightHealthProbe,
    ) : RegistrationProbePlan
}

internal data class CommittedServerRegistration(
    val serverId: String,
    val machineId: String,
    val identity: ServerIdentity,
    val summary: ServerSummary,
)

internal suspend fun executeHealthProbeOutsideLocks(
    plan: RegistrationProbePlan.RunProbe,
    inFlightHealthProbe: AtomicReference<InFlightHealthProbe?>,
): Either<MiruError, ServerIdentity> {
    var completed = false
    return try {
        val outcome = plan.context.adapter.checkHealth()
        // Clear the singleflight slot BEFORE completing the deferred so woken followers that
        // immediately retry never re-join this already-finished probe and read a stale failure.
        inFlightHealthProbe.compareAndSet(plan.inFlight, null)
        plan.inFlight.deferred.complete(outcome)
        completed = true
        outcome
    } finally {
        inFlightHealthProbe.compareAndSet(plan.inFlight, null)
        if (!completed) {
            plan.inFlight.deferred.complete(null)
        }
    }
}

@Suppress("LongParameterList")
internal suspend fun persistVerifiedServerIdentity(
    probe: RegistrationProbeContext,
    identity: ServerIdentity,
    resolvedMachineId: String,
    serverType: String,
    displayName: String,
    options: ServerRuntimeOptions,
    targetServerId: String?,
    mediaServerRepository: MediaServerRepository,
    clock: () -> Long,
    idGenerator: () -> String,
    logger: Logger,
): Either<MiruError.PersistenceError, CommittedServerRegistration> {
    val nowMs = clock()
    val existing =
        mediaServerRepository
            .findByMachineId(resolvedMachineId)
            .getOrNull()
            ?.takeIf { it.serverType.equals(serverType, ignoreCase = true) }
    val staticConfig = options.staticConfig
    val staticName = staticConfig?.name?.takeIf(String::isNotBlank)
    val effectiveName =
        when {
            probe.credentialSource == CredentialSource.ENV_OVERRIDE && staticName != null ->
                staticName
            probe.credentialSource == CredentialSource.STORED_ENCRYPTED &&
                existing != null &&
                existing.name.isNotBlank() ->
                existing.name
            else -> identity.friendlyName
        }
    val explicitEnvSlug = staticConfig?.slug?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
    val initialSlug =
        resolveInitialSlug(
            explicitEnvSlug = explicitEnvSlug,
            existing = existing,
            effectiveName = effectiveName,
            serverType = serverType,
            reservedSlugs = options.reservedSlugs,
            mediaServerRepository = mediaServerRepository,
        )
    val effectiveAllowSelfLinking =
        if (probe.credentialSource == CredentialSource.ENV_OVERRIDE && staticConfig != null) {
            staticConfig.allowSelfLinking
        } else {
            existing?.allowSelfLinking ?: false
        }
    val record =
        MediaServerRecord(
            id = existing?.id ?: targetServerId ?: idGenerator(),
            slug = initialSlug,
            name = effectiveName,
            serverType = serverType,
            machineId = resolvedMachineId,
            baseUrl = probe.normalizedBaseUrl,
            externalUrl = staticConfig?.externalUrl ?: existing?.externalUrl,
            pollIntervalSeconds = staticConfig?.pollIntervalOverrideSeconds ?: existing?.pollIntervalSeconds,
            websocketEnabled = staticConfig?.websocketEnabledOverride ?: existing?.websocketEnabled,
            allowSelfLinking = effectiveAllowSelfLinking,
            createdAtMs = existing?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs,
        )
    return upsertWithSlugFallback(
        record = record,
        existing = existing,
        explicitEnvSlug = explicitEnvSlug,
        displayName = displayName,
        mediaServerRepository = mediaServerRepository,
        logger = logger,
    ).map { saved ->
        syncEnvConfiguredFields(
            saved = saved,
            existing = existing,
            explicitEnvSlug = explicitEnvSlug,
            staticConfig = staticConfig,
            credentialSource = probe.credentialSource,
            displayName = displayName,
            mediaServerRepository = mediaServerRepository,
            nowMs = nowMs,
            logger = logger,
        )
        val summary =
            ServerSummary(
                id = saved.id,
                name = saved.name.trim().takeIf { it.isNotEmpty() } ?: staticConfig?.name,
                externalUrl =
                    if (probe.credentialSource == CredentialSource.ENV_OVERRIDE && staticConfig != null) {
                        staticConfig.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
                    } else {
                        saved.externalUrl?.trim()?.takeIf { it.isNotEmpty() }
                    },
            )
        CommittedServerRegistration(
            serverId = saved.id,
            machineId = resolvedMachineId,
            identity = identity,
            summary = summary,
        )
    }
}

private suspend fun resolveInitialSlug(
    explicitEnvSlug: String?,
    existing: MediaServerRecord?,
    effectiveName: String,
    serverType: String,
    reservedSlugs: Set<String>,
    mediaServerRepository: MediaServerRepository,
): String {
    if (explicitEnvSlug != null) return explicitEnvSlug
    if (existing != null) return existing.slug
    if (reservedSlugs.isEmpty()) return ""
    val existingSlugs =
        mediaServerRepository
            .findAll()
            .getOrNull()
            .orEmpty()
            .mapTo(HashSet()) { it.slug }
    return MediaServerSlug.generateUnique(
        effectiveName,
        serverType,
        existingSlugs + reservedSlugs,
    )
}

@Suppress("LongParameterList")
private suspend fun syncEnvConfiguredFields(
    saved: MediaServerRecord,
    existing: MediaServerRecord?,
    explicitEnvSlug: String?,
    staticConfig: StaticServerConfig?,
    credentialSource: CredentialSource,
    displayName: String,
    mediaServerRepository: MediaServerRepository,
    nowMs: Long,
    logger: Logger,
) {
    if (existing != null && explicitEnvSlug != null && saved.slug != explicitEnvSlug) {
        mediaServerRepository.updateSlug(saved.id, explicitEnvSlug, nowMs).onLeft { err ->
            logger.warn(
                "Failed to apply configured slug '{}' for {} server '{}': {}",
                explicitEnvSlug,
                displayName,
                saved.name,
                err.message,
            )
        }
    }
    if (credentialSource == CredentialSource.ENV_OVERRIDE &&
        staticConfig != null &&
        saved.externalUrl != staticConfig.externalUrl
    ) {
        mediaServerRepository.updateExternalUrl(saved.id, staticConfig.externalUrl, nowMs).onLeft { err ->
            logger.warn(
                "Failed to sync configured externalUrl for {} server '{}': {}",
                displayName,
                saved.name,
                err.message,
            )
        }
    }
    if (credentialSource == CredentialSource.ENV_OVERRIDE &&
        staticConfig != null &&
        saved.allowSelfLinking != staticConfig.allowSelfLinking
    ) {
        mediaServerRepository
            .updateSettings(
                id = saved.id,
                allowSelfLinking = AllowSelfLinkingUpdate.Set(staticConfig.allowSelfLinking),
                updatedAtMs = nowMs,
            ).onLeft { err ->
                logger.warn(
                    "Failed to sync configured allowSelfLinking for {} server '{}': {}",
                    displayName,
                    saved.name,
                    err.message,
                )
            }
    }
}

private suspend fun upsertWithSlugFallback(
    record: MediaServerRecord,
    existing: MediaServerRecord?,
    explicitEnvSlug: String?,
    displayName: String,
    mediaServerRepository: MediaServerRepository,
    logger: Logger,
): Either<MiruError.PersistenceError, MediaServerRecord> {
    val primary = mediaServerRepository.upsert(record)
    if (primary is Either.Right || existing != null || record.slug.isBlank()) {
        return primary
    }
    val err = (primary as Either.Left).value
    if (!isUniqueConstraintError(err)) {
        return primary
    }
    if (explicitEnvSlug != null) {
        logger.warn(
            "Configured slug '{}' for {} server '{}' is already in use; falling back to an auto-generated slug",
            explicitEnvSlug,
            displayName,
            record.name,
        )
    }
    return mediaServerRepository.upsert(record.copy(slug = ""))
}

internal fun resolveStaleRegistrationOutcome(
    cachedServerId: String?,
    activeBaseUrl: String?,
    concreteAdapter: MediaServerAdapter?,
    lastRegistrationError: MiruError?,
    serverType: String,
    displayName: String,
): Either<MiruError, String> {
    if (cachedServerId != null) return Either.Right(cachedServerId)
    if (activeBaseUrl == null || concreteAdapter == null) {
        return MiruError
            .UpstreamUnavailable(
                provider = serverType,
                message = "$displayName server is not configured",
                reason = UpstreamFailureReason.NOT_CONFIGURED,
            ).left()
    }
    return (
        lastRegistrationError
            ?: MiruError.UpstreamUnavailable(
                provider = serverType,
                message = "$displayName server configuration changed during registration",
            )
    ).left()
}

@Suppress("LongParameterList")
internal fun buildRegistrationProbePlan(
    expectedGeneration: Long?,
    currentGeneration: Long,
    cachedServerId: String?,
    activeBaseUrl: String?,
    concreteAdapter: MediaServerAdapter?,
    activeCredentialSource: CredentialSource,
    lastRegistrationError: MiruError?,
    serverType: String,
    displayName: String,
    inFlightHealthProbe: AtomicReference<InFlightHealthProbe?>,
): RegistrationProbePlan {
    if (expectedGeneration != null && currentGeneration != expectedGeneration) {
        return RegistrationProbePlan.Immediate(
            resolveStaleRegistrationOutcome(
                cachedServerId = cachedServerId,
                activeBaseUrl = activeBaseUrl,
                concreteAdapter = concreteAdapter,
                lastRegistrationError = lastRegistrationError,
                serverType = serverType,
                displayName = displayName,
            ),
        )
    }
    if (cachedServerId != null) return RegistrationProbePlan.Immediate(Either.Right(cachedServerId))
    val normalizedBaseUrl = activeBaseUrl?.trimEnd('/')
    if (normalizedBaseUrl == null || concreteAdapter == null) {
        return RegistrationProbePlan.Immediate(
            MiruError
                .UpstreamUnavailable(
                    provider = serverType,
                    message = "$displayName server is not configured",
                    reason = UpstreamFailureReason.NOT_CONFIGURED,
                ).left(),
        )
    }
    val ctx =
        RegistrationProbeContext(
            generation = currentGeneration,
            adapter = concreteAdapter,
            normalizedBaseUrl = normalizedBaseUrl,
            credentialSource = activeCredentialSource,
        )
    val existing = inFlightHealthProbe.get()
    return if (existing != null && existing.generation == currentGeneration && existing.adapter === concreteAdapter) {
        RegistrationProbePlan.AwaitProbe(context = ctx, inFlight = existing)
    } else {
        val created = InFlightHealthProbe(generation = currentGeneration, adapter = concreteAdapter)
        inFlightHealthProbe.set(created)
        RegistrationProbePlan.RunProbe(context = ctx, inFlight = created)
    }
}
