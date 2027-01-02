package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.selflink.SelfLinkProviderPollOutcome
import app.hononeko.miru.auth.selflink.SelfLinkProviderSession
import app.hononeko.miru.auth.selflink.SelfLinkProviderStartRequest
import app.hononeko.miru.auth.selflink.SelfLinkVerificationProvider
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.SelfVerifiedLinkOutcome
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.port.isUniqueConstraintError
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val selfLinkLogger = LoggerFactory.getLogger("app.hononeko.miru.service.SelfServiceMediaLinkService")

private const val MAX_ATTEMPTS = 128
private const val MAX_ATTEMPTS_PER_ACCOUNT = 2
private const val ATTEMPT_TTL_MS = 180_000L
private const val EXPIRED_ATTEMPT_RETENTION_MS = 300_000L
private const val USER_SYNC_COOLDOWN_MS = 120_000L
private const val SELF_LINK_SYNC_LOCK_STRIPES = 64
private const val MIN_POLL_INTERVAL_SECONDS = 2
private const val MAX_ATTEMPT_ID_LENGTH = 128
private const val MAX_DEVICE_NAME_LENGTH = 64
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val MILLIS_PER_SECOND = 1_000L

private const val GENERIC_CONFLICT_MESSAGE =
    "This media profile cannot be linked automatically. Please contact an administrator for assistance."
private const val EXPIRED_MESSAGE = "Account linking session has expired. Please start again."

/**
 * Coordinates opt-in, passwordless self-service media account linking across registered
 * [SelfLinkVerificationProvider] implementations (Jellyfin Quick Connect, Plex PIN OAuth, and
 * future providers).
 *
 * Security invariants enforced here:
 * - Interactive `SESSION_COOKIE` authentication only (`API_KEY` -> 403, `NO_AUTH` -> 409).
 * - Server-level opt-in (`allow_self_linking = true`) and account-level lock (`self_link_locked`).
 * - Bounded in-memory attempt registry (global cap 128, per-account cap 2, 3-minute max TTL).
 * - Server-side upstream poll throttling (>= 2s) and singleflight user-sync cooldown (120s/server).
 * - Immediate discard of provider sessions/tokens on verification; zero credentials persisted.
 * - Strict candidate allowlist validation on confirmation, fail-closed ownership/deactivation
 *   checks, generic conflict responses (never leaking owners or unclaimed profiles), and zero
 *   mutation of existing user aliases.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class SelfServiceMediaLinkService(
    private val mediaServerRepository: MediaServerRepository,
    private val mediaServerRegistry: MediaServerRegistry,
    private val userRepository: UserRepository,
    private val accountRepository: AuthAccountRepository,
    providers: Collection<SelfLinkVerificationProvider>,
    private val syncServerUsers: suspend (serverId: String) -> Unit = {},
    private val onAccountLinksChanged: (String) -> Unit = {},
    private val onInitialLinks: suspend (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val providersByType: Map<String, SelfLinkVerificationProvider> =
        providers.associateBy { it.serverType.trim().lowercase(Locale.ROOT) }

    private data class PendingAttempt(
        val attemptId: String,
        val ownerAccountId: String,
        val serverId: String,
        val serverName: String,
        val serverType: String,
        val provider: SelfLinkVerificationProvider,
        var providerSession: SelfLinkProviderSession?,
        val startedAtMs: Long,
        var expiresAtMs: Long,
        var pollIntervalSeconds: Int,
        var lastUpstreamPollAtMs: Long? = null,
        var status: SelfLinkAttemptStatus = SelfLinkAttemptStatus.PENDING,
        var message: String? = null,
        var allowedCandidates: List<SelfLinkCandidate> = emptyList(),
        var pinProtectedProfilesExcluded: Boolean = false,
        val mutex: Mutex = Mutex(),
    ) {
        override fun toString(): String =
            "PendingAttempt(attemptId=$attemptId, ownerAccountId=$ownerAccountId, serverId=$serverId, " +
                "serverType=$serverType, status=$status, candidates=${allowedCandidates.size})"
    }

    private data class ConfirmStep(
        val result: SelfLinkConfirmResult,
        val fireLinkedSideEffects: Boolean,
        val hadExistingLinks: Boolean = false,
    )

    private val attemptsMutex = Mutex()
    private val attempts = linkedMapOf<String, PendingAttempt>()
    private val serverSyncLockStripes = Array(SELF_LINK_SYNC_LOCK_STRIPES) { Mutex() }
    private val lastUserSyncAtMs = ConcurrentHashMap<String, Long>()

    /** Runs the provider's non-blocking capability warning check when an admin enables self-linking. */
    suspend fun checkCapabilityWarning(server: MediaServerRecord): String? {
        val provider = providersByType[server.serverType.trim().lowercase(Locale.ROOT)] ?: return null
        return provider.checkCapabilityWarning(server)
    }

    /**
     * Lists configured active servers opted into self-service linking that the caller does not
     * already have a linked profile on. Performs zero upstream HTTP calls and exposes no server
     * URLs or reachability status.
     */
    suspend fun getOptions(principal: MiruPrincipal): Either<MiruError, SelfLinkOptionsResult> =
        either {
            if (principal.authSource != AuthSource.SESSION_COOKIE) {
                return@either SelfLinkOptionsResult(selfLinkLocked = false, servers = emptyList())
            }
            val account = accountRepository.findById(principal.accountId).bind()
            if (account == null || account.disabled) {
                return@either SelfLinkOptionsResult(selfLinkLocked = false, servers = emptyList())
            }
            if (account.selfLinkLocked) {
                return@either SelfLinkOptionsResult(selfLinkLocked = true, servers = emptyList())
            }

            val linkedServerIds = resolveAccountLinkedServerIds(principal.accountId).bind()
            val dbServers = mediaServerRepository.findAll().bind()
            val options =
                dbServers.mapNotNull { server ->
                    if (server.id in linkedServerIds) return@mapNotNull null
                    val provider = eligibleProviderFor(server) ?: return@mapNotNull null
                    SelfLinkServerOption(
                        serverId = server.id,
                        serverSlug = server.slug.takeIf { it.isNotBlank() },
                        serverName = server.name,
                        serverType = server.serverType.lowercase(Locale.ROOT),
                        flowType = provider.flowType,
                    )
                }
            SelfLinkOptionsResult(selfLinkLocked = false, servers = options)
        }

    suspend fun startAttempt(
        principal: MiruPrincipal,
        rawServerId: String,
    ): Either<MiruError, SelfLinkStartResult> =
        either {
            ensureInteractiveSession(principal).bind()
            val trimmedServerId = rawServerId.trim()
            ensure(trimmedServerId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Server ID must not be blank",
                    fieldErrors = mapOf("serverId" to "must not be blank"),
                )
            }

            ensureAccountEligible(principal.accountId).bind()

            val server =
                mediaServerRepository.findByIdOrSlug(trimmedServerId).bind()
                    ?: raise(MiruError.NotFound(resource = "Media server", id = trimmedServerId))
            val runtime =
                mediaServerRegistry.runtimeForRecord(server)
                    ?: mediaServerRegistry.runtimeForServerId(server.id)
            val effectiveAllowSelfLinking = runtime?.configuredEnvAllowSelfLinking() ?: server.allowSelfLinking
            // Never reveal existence of servers not opted into self-service linking.
            ensure(effectiveAllowSelfLinking) {
                MiruError.NotFound(resource = "Media server", id = trimmedServerId)
            }

            val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
            val provider =
                providersByType[normalizedType]?.takeIf {
                    MediaServerProviderCatalog.supportsSelfLinking(normalizedType) && it.isAvailable()
                }
            ensure(provider != null && runtime != null && runtime.isConfigured()) {
                MiruError.Conflict("Self-service account linking is currently unavailable for '${server.name}'")
            }

            val linkedServerIds = resolveAccountLinkedServerIds(principal.accountId).bind()
            ensure(server.id !in linkedServerIds) {
                MiruError.Conflict("Your account is already linked to a profile on '${server.name}'")
            }

            val deviceName = sanitizeDeviceName("Miru (@${principal.username})")
            val started =
                provider
                    .start(
                        SelfLinkProviderStartRequest(
                            server = server,
                            accountId = principal.accountId,
                            username = principal.username,
                            deviceName = deviceName,
                        ),
                    ).bind()

            val nowMs = clock()
            val effectiveExpiresAtMs =
                minOf(started.expiresAtMs ?: Long.MAX_VALUE, nowMs + ATTEMPT_TTL_MS)
                    .coerceAtLeast(nowMs + MILLIS_PER_SECOND)
            val pollIntervalSeconds = started.pollIntervalSeconds.coerceAtLeast(MIN_POLL_INTERVAL_SECONDS)
            val attemptId = idGenerator()

            val evicted = mutableListOf<PendingAttempt>()
            val capacityError =
                attemptsMutex.withLock {
                    evicted += pruneExpiredLocked(nowMs)
                    evicted += evictOwnOverflowLocked(principal.accountId)
                    if (attempts.size >= MAX_ATTEMPTS) {
                        MiruError.TooManyRequests(
                            message = "Too many concurrent account linking sessions are active; please retry shortly",
                            retryAfterSeconds = 60L,
                        )
                    } else {
                        attempts[attemptId] =
                            PendingAttempt(
                                attemptId = attemptId,
                                ownerAccountId = principal.accountId,
                                serverId = server.id,
                                serverName = server.name,
                                serverType = normalizedType,
                                provider = provider,
                                providerSession = started.session,
                                startedAtMs = nowMs,
                                expiresAtMs = effectiveExpiresAtMs,
                                pollIntervalSeconds = pollIntervalSeconds,
                            )
                        null
                    }
                }
            cancelEvictedBestEffort(evicted)
            if (capacityError != null) {
                provider.cancelBestEffort(started.session)
                raise(capacityError)
            }

            SelfLinkStartResult(
                attemptId = attemptId,
                serverId = server.id,
                serverName = server.name,
                serverType = normalizedType,
                flowType = provider.flowType,
                code = started.code,
                authUrl = started.authUrl,
                verificationUrl = started.verificationUrl,
                expiresAtMs = effectiveExpiresAtMs,
                pollIntervalSeconds = pollIntervalSeconds,
            )
        }

    suspend fun pollAttempt(
        principal: MiruPrincipal,
        rawAttemptId: String,
    ): Either<MiruError, SelfLinkPollResult> =
        either {
            ensureInteractiveSession(principal).bind()
            val trimmedId = validateAttemptId(rawAttemptId).bind()
            val (attempt, evicted) = lookupOwnedAttempt(trimmedId, principal.accountId)
            cancelEvictedBestEffort(evicted)
            val resolved =
                attempt ?: raise(MiruError.NotFound(resource = "Account linking attempt", id = trimmedId))

            var shouldRemove = false
            val lockedResult =
                resolved.mutex.withLock {
                    either {
                        if (resolved.status.isTerminal()) {
                            return@either resolved.toPollResult()
                        }
                        val accountEligibility = ensureAccountEligible(principal.accountId)
                        if (accountEligibility is Either.Left) {
                            val err = accountEligibility.value
                            if (err is MiruError.Unauthorized || err is MiruError.Forbidden) {
                                cancelSessionAndMarkLocked(resolved, SelfLinkAttemptStatus.CANCELED, null)
                                shouldRemove = true
                            }
                            raise(err)
                        }
                        if (!isServerStillSelfLinkable(resolved.serverId).bind()) {
                            shouldRemove = true
                            return@either cancelSessionAndMarkLocked(
                                attempt = resolved,
                                status = SelfLinkAttemptStatus.CANCELED,
                                message = "Self-service account linking is no longer enabled for '${resolved.serverName}'.",
                            )
                        }
                        pollActiveAttemptLocked(principal, resolved).bind()
                    }
                }
            if (shouldRemove) {
                removeAttempt(resolved.attemptId)
            }
            lockedResult.bind()
        }

    private suspend fun pollActiveAttemptLocked(
        principal: MiruPrincipal,
        resolved: PendingAttempt,
    ): Either<MiruError, SelfLinkPollResult> =
        either {
            val nowMs = clock()
            if (resolved.status == SelfLinkAttemptStatus.CONFIRM_REQUIRED) {
                if (nowMs >= resolved.expiresAtMs || resolved.allowedCandidates.isEmpty()) {
                    return@either markExpiredLocked(resolved)
                }
                return@either resolved.toPollResult()
            }
            if (nowMs >= resolved.expiresAtMs || resolved.providerSession == null) {
                return@either expireAndCancelLocked(resolved)
            }

            // Enforce server-side upstream poll throttling.
            val minGapMs = resolved.pollIntervalSeconds.toLong() * MILLIS_PER_SECOND
            val lastPoll = resolved.lastUpstreamPollAtMs
            if (lastPoll != null && nowMs - lastPoll < minGapMs) {
                return@either resolved.toPollResult()
            }
            resolved.lastUpstreamPollAtMs = nowMs

            val session = resolved.providerSession ?: return@either markExpiredLocked(resolved)
            when (val outcome = resolved.provider.poll(session).bind()) {
                is SelfLinkProviderPollOutcome.Pending -> {
                    outcome.expiresAtMs?.let { providerExpiry ->
                        resolved.expiresAtMs = minOf(providerExpiry, resolved.expiresAtMs)
                    }
                    outcome.pollIntervalSeconds?.let { interval ->
                        resolved.pollIntervalSeconds = maxOf(interval, MIN_POLL_INTERVAL_SECONDS)
                    }
                    resolved.status =
                        if (outcome.opened || resolved.status == SelfLinkAttemptStatus.OPENED) {
                            SelfLinkAttemptStatus.OPENED
                        } else {
                            SelfLinkAttemptStatus.PENDING
                        }
                    resolved.toPollResult()
                }

                is SelfLinkProviderPollOutcome.Expired ->
                    markTerminalLocked(
                        attempt = resolved,
                        status = SelfLinkAttemptStatus.EXPIRED,
                        message = outcome.message ?: EXPIRED_MESSAGE,
                    )

                is SelfLinkProviderPollOutcome.Denied ->
                    markTerminalLocked(
                        attempt = resolved,
                        status = SelfLinkAttemptStatus.DENIED,
                        message = outcome.message ?: "Account linking request was denied.",
                    )

                is SelfLinkProviderPollOutcome.Canceled ->
                    markTerminalLocked(
                        attempt = resolved,
                        status = SelfLinkAttemptStatus.CANCELED,
                        message = outcome.message ?: "Account linking request was canceled.",
                    )

                is SelfLinkProviderPollOutcome.Failed ->
                    markTerminalLocked(
                        attempt = resolved,
                        status = SelfLinkAttemptStatus.FAILED,
                        message = outcome.message,
                    )

                is SelfLinkProviderPollOutcome.Verified -> {
                    // Discard provider session immediately before candidate resolution.
                    resolved.providerSession = null
                    resolveVerifiedCandidatesLocked(
                        principal = principal,
                        attempt = resolved,
                        externalUserIds = outcome.externalUserIds,
                        pinProtectedProfilesExcluded = outcome.pinProtectedProfilesExcluded,
                    ).bind()
                }
            }
        }

    suspend fun confirmAttempt(
        principal: MiruPrincipal,
        rawAttemptId: String,
        mediaUserId: String? = null,
    ): Either<MiruError, SelfLinkConfirmResult> =
        either {
            ensureInteractiveSession(principal).bind()
            val trimmedId = validateAttemptId(rawAttemptId).bind()
            val (attempt, evicted) = lookupOwnedAttempt(trimmedId, principal.accountId)
            cancelEvictedBestEffort(evicted)
            val resolved =
                attempt ?: raise(MiruError.NotFound(resource = "Account linking attempt", id = trimmedId))

            var shouldRemove = false
            val lockedResult =
                resolved.mutex.withLock {
                    either {
                        if (resolved.status == SelfLinkAttemptStatus.EXPIRED || clock() >= resolved.expiresAtMs) {
                            markExpiredLocked(resolved)
                            shouldRemove = true
                            raise(MiruError.Conflict(EXPIRED_MESSAGE))
                        }
                        ensure(
                            resolved.status == SelfLinkAttemptStatus.CONFIRM_REQUIRED &&
                                resolved.allowedCandidates.isNotEmpty(),
                        ) {
                            MiruError.Conflict("Account linking session is not ready to confirm.")
                        }
                        val accountEligibility = ensureAccountEligible(principal.accountId)
                        if (accountEligibility is Either.Left) {
                            val err = accountEligibility.value
                            if (err is MiruError.Unauthorized || err is MiruError.Forbidden) {
                                markTerminalLocked(resolved, SelfLinkAttemptStatus.CANCELED, null)
                                shouldRemove = true
                            }
                            raise(err)
                        }
                        if (!isServerStillSelfLinkable(resolved.serverId).bind()) {
                            val message = "Self-service account linking is no longer enabled for '${resolved.serverName}'."
                            markTerminalLocked(resolved, SelfLinkAttemptStatus.CANCELED, message)
                            shouldRemove = true
                            raise(MiruError.Conflict(message))
                        }

                        val selected = selectConfirmedCandidate(resolved, mediaUserId).bind()
                        val hadExistingLinks = accountRepository.findLinkedMediaUserIds(principal.accountId).bind().isNotEmpty()
                        val outcome =
                            accountRepository
                                .addSelfVerifiedMediaUserLink(
                                    accountId = principal.accountId,
                                    mediaUserId = selected.mediaUserId,
                                    serverId = selected.serverId,
                                    createdAtMs = clock(),
                                ).mapLeft { err ->
                                    if (isUniqueConstraintError(err)) {
                                        markTerminalLocked(resolved, SelfLinkAttemptStatus.CONFLICT, GENERIC_CONFLICT_MESSAGE)
                                        shouldRemove = true
                                        MiruError.Conflict(GENERIC_CONFLICT_MESSAGE)
                                    } else {
                                        err
                                    }
                                }.bind()

                        shouldRemove = true
                        handleConfirmOutcomeLocked(
                            principal = principal,
                            attempt = resolved,
                            selected = selected,
                            hadExistingLinks = hadExistingLinks,
                            outcome = outcome,
                        ).bind()
                    }
                }
            if (shouldRemove) {
                removeAttempt(resolved.attemptId)
            }
            val step = lockedResult.bind()
            if (step.fireLinkedSideEffects) {
                onAccountLinksChanged(principal.accountId)
                if (!step.hadExistingLinks) {
                    Either.catch { onInitialLinks(principal.accountId) }.onLeft { err ->
                        selfLinkLogger.debug(
                            "Best-effort initial-link callback failed for account {}: {}",
                            principal.accountId,
                            err.message,
                        )
                    }
                }
                selfLinkLogger.info(
                    "action=self_link accountId={} serverId={} provider={} mediaUserId={}",
                    principal.accountId,
                    step.result.serverId,
                    resolved.serverType,
                    step.result.mediaUserId,
                )
            }
            step.result
        }

    suspend fun cancelAttempt(
        principal: MiruPrincipal,
        rawAttemptId: String,
    ): Either<MiruError, Unit> =
        either {
            ensureInteractiveSession(principal).bind()
            val trimmedId = validateAttemptId(rawAttemptId).bind()
            val removed =
                attemptsMutex.withLock {
                    val existing = attempts[trimmedId]?.takeIf { it.ownerAccountId == principal.accountId }
                    if (existing != null) attempts.remove(trimmedId)
                    existing
                }
            if (removed != null) {
                removed.mutex.withLock {
                    val session = removed.providerSession
                    removed.providerSession = null
                    removed.allowedCandidates = emptyList()
                    removed.status = SelfLinkAttemptStatus.CANCELED
                    if (session != null) {
                        removed.provider.cancelBestEffort(session)
                    }
                }
            }
        }

    /** Cancels and removes all in-memory linking attempts targeting [serverId]. */
    suspend fun cancelAttemptsForServer(serverId: String) {
        val removed =
            attemptsMutex.withLock {
                val matched = mutableListOf<PendingAttempt>()
                val iterator = attempts.entries.iterator()
                while (iterator.hasNext()) {
                    val entry = iterator.next()
                    if (entry.value.serverId == serverId) {
                        matched += entry.value
                        iterator.remove()
                    }
                }
                matched
            }
        cancelEvictedBestEffort(removed)
    }

    /** Drains all in-memory attempts and invokes best-effort provider cleanup on shutdown. */
    suspend fun cleanupPendingAttempts() {
        val drained =
            attemptsMutex.withLock {
                val all = attempts.values.toList()
                attempts.clear()
                all
            }
        cancelEvictedBestEffort(drained)
    }

    private suspend fun resolveVerifiedCandidatesLocked(
        principal: MiruPrincipal,
        attempt: PendingAttempt,
        externalUserIds: List<String>,
        pinProtectedProfilesExcluded: Boolean,
    ): Either<MiruError, SelfLinkPollResult> =
        either {
            val localOwnerPolicy = MediaServerProviderCatalog.localOwnerPolicyFor(attempt.serverType)
            val normalizedVerifiedIds =
                externalUserIds
                    .map { it.trim() }
                    .filter { raw ->
                        raw.isNotEmpty() &&
                            !ViewerIdentity.isAnonymousStorageId(raw) &&
                            localOwnerPolicy?.isPlaceholder(raw) != true &&
                            localOwnerPolicy?.ignoredCandidateExternalIds?.contains(raw) != true
                    }.mapTo(LinkedHashSet()) { raw ->
                        MediaServerProviderCatalog.normalizeHistoryUserId(attempt.serverType, raw)
                    }

            if (normalizedVerifiedIds.isEmpty()) {
                return@either markTerminalLocked(
                    attempt = attempt,
                    status = SelfLinkAttemptStatus.FAILED,
                    message =
                        if (pinProtectedProfilesExcluded) {
                            "Only PIN-protected profiles were found, which cannot be self-linked automatically. " +
                                "Ask an administrator to link your profile manually."
                        } else {
                            "Verification did not return a linkable profile on '${attempt.serverName}'."
                        },
                )
            }

            var (activeMatches, deactivatedMatches) =
                matchServerUsers(attempt.serverId, attempt.serverType, normalizedVerifiedIds).bind()

            if (activeMatches.isEmpty()) {
                triggerUserSyncWithCooldown(attempt.serverId)
                val refreshed = matchServerUsers(attempt.serverId, attempt.serverType, normalizedVerifiedIds).bind()
                activeMatches = refreshed.first
                deactivatedMatches = refreshed.second
            }

            if (activeMatches.isEmpty()) {
                val (status, message) =
                    when {
                        deactivatedMatches.isNotEmpty() ->
                            SelfLinkAttemptStatus.FAILED to
                                "Your profile on '${attempt.serverName}' is no longer active on this media server. " +
                                "Contact an administrator if you believe this is a mistake."

                        pinProtectedProfilesExcluded ->
                            SelfLinkAttemptStatus.FAILED to
                                "Only PIN-protected profiles were found, which cannot be self-linked automatically. " +
                                "Ask an administrator to link your profile manually."

                        else ->
                            SelfLinkAttemptStatus.NOT_FOUND to
                                "No matching active user was found on '${attempt.serverName}'. " +
                                "Make sure you approved with an account that has access to this server, " +
                                "or ask an administrator for help."
                    }
                return@either markTerminalLocked(attempt, status, message)
            }

            evaluateCandidateOwnershipLocked(
                principal = principal,
                attempt = attempt,
                activeMatches = activeMatches,
                pinProtectedProfilesExcluded = pinProtectedProfilesExcluded,
            ).bind()
        }

    private suspend fun evaluateCandidateOwnershipLocked(
        principal: MiruPrincipal,
        attempt: PendingAttempt,
        activeMatches: List<UserRecord>,
        pinProtectedProfilesExcluded: Boolean,
    ): Either<MiruError, SelfLinkPollResult> =
        either {
            val ownersByMediaUser = accountRepository.findAccountIdsByMediaUserIds(activeMatches.map { it.id }).bind()
            if (activeMatches.all { ownersByMediaUser[it.id] == principal.accountId }) {
                return@either markTerminalLocked(
                    attempt = attempt,
                    status = SelfLinkAttemptStatus.ALREADY_LINKED,
                    message = "Your account is already linked to this profile on '${attempt.serverName}'.",
                )
            }

            val callerLinkedServerIds = resolveAccountLinkedServerIds(principal.accountId).bind()
            if (attempt.serverId in callerLinkedServerIds) {
                return@either markTerminalLocked(
                    attempt = attempt,
                    status = SelfLinkAttemptStatus.CONFLICT,
                    message = "Your account is already linked to a profile on '${attempt.serverName}'.",
                )
            }

            val available =
                activeMatches
                    .filter { ownersByMediaUser[it.id] == null }
                    .sortedWith(compareBy<UserRecord> { it.username.lowercase(Locale.ROOT) }.thenBy { it.id })
            if (available.isEmpty()) {
                return@either markTerminalLocked(attempt, SelfLinkAttemptStatus.CONFLICT, GENERIC_CONFLICT_MESSAGE)
            }

            val candidates =
                available.map { user ->
                    SelfLinkCandidate(
                        mediaUserId = user.id,
                        serverId = user.serverId,
                        username = user.username,
                        displayName = user.shownName,
                    )
                }
            attempt.allowedCandidates = candidates
            attempt.pinProtectedProfilesExcluded = pinProtectedProfilesExcluded
            attempt.status = SelfLinkAttemptStatus.CONFIRM_REQUIRED
            attempt.message = null
            attempt.toPollResult()
        }

    private suspend fun handleConfirmOutcomeLocked(
        principal: MiruPrincipal,
        attempt: PendingAttempt,
        selected: SelfLinkCandidate,
        hadExistingLinks: Boolean,
        outcome: SelfVerifiedLinkOutcome,
    ): Either<MiruError, ConfirmStep> =
        either {
            when (outcome) {
                SelfVerifiedLinkOutcome.AccountNotFound,
                SelfVerifiedLinkOutcome.AccountDisabled,
                -> {
                    markTerminalLocked(attempt, SelfLinkAttemptStatus.CANCELED, null)
                    raise(MiruError.Unauthorized("Account is disabled"))
                }

                SelfVerifiedLinkOutcome.SelfLinkLocked -> {
                    markTerminalLocked(attempt, SelfLinkAttemptStatus.CANCELED, null)
                    raise(MiruError.Forbidden("Self-service account linking has been locked for your account by an administrator"))
                }

                SelfVerifiedLinkOutcome.MediaUserUnavailable -> {
                    val message =
                        "Your profile on '${attempt.serverName}' is no longer active on this media server. " +
                            "Contact an administrator if you believe this is a mistake."
                    markTerminalLocked(attempt, SelfLinkAttemptStatus.FAILED, message)
                    raise(MiruError.Conflict(message))
                }

                SelfVerifiedLinkOutcome.AlreadyOwnedByAnotherAccount -> {
                    markTerminalLocked(attempt, SelfLinkAttemptStatus.CONFLICT, GENERIC_CONFLICT_MESSAGE)
                    raise(MiruError.Conflict(GENERIC_CONFLICT_MESSAGE))
                }

                SelfVerifiedLinkOutcome.AccountAlreadyLinkedOnServer -> {
                    val message = "Your account is already linked to a profile on '${attempt.serverName}'."
                    markTerminalLocked(attempt, SelfLinkAttemptStatus.CONFLICT, message)
                    raise(MiruError.Conflict(message))
                }

                SelfVerifiedLinkOutcome.AlreadyLinked -> {
                    val existingSource =
                        accountRepository
                            .findLinkedMediaUserLinks(principal.accountId)
                            .getOrNull()
                            ?.firstOrNull { it.mediaUserId == selected.mediaUserId }
                            ?.linkSource
                            ?: MediaUserLinkSource.SELF_VERIFIED
                    attempt.status = SelfLinkAttemptStatus.ALREADY_LINKED
                    attempt.allowedCandidates = emptyList()
                    ConfirmStep(
                        result =
                            SelfLinkConfirmResult(
                                attemptId = attempt.attemptId,
                                status = SelfLinkAttemptStatus.ALREADY_LINKED,
                                serverId = selected.serverId,
                                mediaUserId = selected.mediaUserId,
                                username = selected.username,
                                displayName = selected.displayName,
                                linkSource = existingSource,
                            ),
                        fireLinkedSideEffects = false,
                    )
                }

                SelfVerifiedLinkOutcome.Linked -> {
                    attempt.status = SelfLinkAttemptStatus.LINKED
                    attempt.allowedCandidates = emptyList()
                    ConfirmStep(
                        result =
                            SelfLinkConfirmResult(
                                attemptId = attempt.attemptId,
                                status = SelfLinkAttemptStatus.LINKED,
                                serverId = selected.serverId,
                                mediaUserId = selected.mediaUserId,
                                username = selected.username,
                                displayName = selected.displayName,
                                linkSource = MediaUserLinkSource.SELF_VERIFIED,
                            ),
                        fireLinkedSideEffects = true,
                        hadExistingLinks = hadExistingLinks,
                    )
                }
            }
        }

    private fun selectConfirmedCandidate(
        attempt: PendingAttempt,
        rawMediaUserId: String?,
    ): Either<MiruError, SelfLinkCandidate> =
        either {
            if (rawMediaUserId != null) {
                val trimmed = rawMediaUserId.trim()
                ensure(trimmed.isNotEmpty()) {
                    MiruError.ValidationError(
                        message = "mediaUserId must not be blank",
                        fieldErrors = mapOf("mediaUserId" to "must not be blank"),
                    )
                }
                attempt.allowedCandidates.firstOrNull { it.mediaUserId == trimmed }
                    ?: raise(MiruError.Forbidden("Selected media profile is not eligible for this verification session"))
            } else {
                attempt.allowedCandidates.singleOrNull()
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Multiple profiles were verified; select which profile to link",
                            fieldErrors = mapOf("mediaUserId" to "is required when multiple candidates are available"),
                        ),
                    )
            }
        }

    private suspend fun matchServerUsers(
        serverId: String,
        serverType: String,
        normalizedVerifiedIds: Set<String>,
    ): Either<MiruError, Pair<List<UserRecord>, List<UserRecord>>> =
        either {
            val localOwnerPolicy = MediaServerProviderCatalog.localOwnerPolicyFor(serverType)
            val serverUsers = userRepository.findByServer(serverId).bind()
            val matched =
                serverUsers.filter { user ->
                    !ViewerIdentity.isAnonymousStorageId(user.externalUserId) &&
                        localOwnerPolicy?.isPlaceholder(user.externalUserId) != true &&
                        localOwnerPolicy?.ignoredCandidateExternalIds?.contains(user.externalUserId) != true &&
                        MediaServerProviderCatalog.normalizeHistoryUserId(serverType, user.externalUserId) in normalizedVerifiedIds
                }
            matched.partition { !it.isDeactivated }
        }

    private suspend fun triggerUserSyncWithCooldown(serverId: String) {
        val syncMutex = serverSyncLockStripes[Math.floorMod(serverId.hashCode(), serverSyncLockStripes.size)]
        syncMutex.withLock {
            val nowMs = clock()
            val lastSync = lastUserSyncAtMs[serverId]
            if (lastSync != null && nowMs - lastSync < USER_SYNC_COOLDOWN_MS) {
                return
            }
            lastUserSyncAtMs[serverId] = nowMs
            Either.catch { syncServerUsers(serverId) }.onLeft { err ->
                selfLinkLogger.warn("On-demand user sync during self-link failed for server {}: {}", serverId, err.message)
            }
        }
    }

    private suspend fun resolveAccountLinkedServerIds(accountId: String): Either<MiruError, Set<String>> =
        either {
            val links = accountRepository.findLinkedMediaUserLinks(accountId).bind()
            if (links.isEmpty()) return@either emptySet()
            val serverIds = HashSet<String>(links.size)
            val missingServerMediaUserIds = mutableListOf<String>()
            for (link in links) {
                val linkServerId = link.serverId
                if (linkServerId != null) {
                    serverIds.add(linkServerId)
                } else {
                    missingServerMediaUserIds.add(link.mediaUserId)
                }
            }
            if (missingServerMediaUserIds.isNotEmpty()) {
                userRepository.findByIds(missingServerMediaUserIds).bind().forEach { user ->
                    serverIds.add(user.serverId)
                }
            }
            serverIds
        }

    private suspend fun ensureAccountEligible(accountId: String): Either<MiruError, Unit> =
        either {
            val account =
                accountRepository.findById(accountId).bind()
                    ?: raise(MiruError.Unauthorized("Account is disabled"))
            ensure(!account.disabled) {
                MiruError.Unauthorized("Account is disabled")
            }
            ensure(!account.selfLinkLocked) {
                MiruError.Forbidden("Self-service account linking has been locked for your account by an administrator")
            }
        }

    private suspend fun isServerStillSelfLinkable(serverId: String): Either<MiruError, Boolean> =
        either {
            val server = mediaServerRepository.findById(serverId).bind() ?: return@either false
            eligibleProviderFor(server) != null
        }

    private fun eligibleProviderFor(server: MediaServerRecord): SelfLinkVerificationProvider? {
        val runtime =
            mediaServerRegistry.runtimeForRecord(server)
                ?: mediaServerRegistry.runtimeForServerId(server.id)
                ?: return null
        if (!runtime.isConfigured()) return null
        val effectiveAllowSelfLinking = runtime.configuredEnvAllowSelfLinking() ?: server.allowSelfLinking
        if (!effectiveAllowSelfLinking) return null
        val normalizedType = server.serverType.trim().lowercase(Locale.ROOT)
        if (!MediaServerProviderCatalog.supportsSelfLinking(normalizedType)) return null
        return providersByType[normalizedType]?.takeIf { it.isAvailable() }
    }

    private fun ensureInteractiveSession(principal: MiruPrincipal): Either<MiruError, Unit> =
        when (principal.authSource) {
            AuthSource.SESSION_COOKIE -> Either.Right(Unit)
            AuthSource.API_KEY ->
                Either.Left(MiruError.Forbidden("Self-service account linking requires an interactive browser session"))
            AuthSource.NO_AUTH ->
                Either.Left(MiruError.Conflict("Self-service account linking is unavailable when authentication is disabled"))
        }

    private fun validateAttemptId(attemptId: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = attemptId.trim()
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_ATTEMPT_ID_LENGTH && !trimmed.any { it.isWhitespace() }) {
                MiruError.ValidationError(
                    message = "Invalid account linking attempt identifier",
                    fieldErrors = mapOf("attemptId" to "must be a valid non-empty attempt identifier"),
                )
            }
            trimmed
        }

    private suspend fun lookupOwnedAttempt(
        trimmedId: String,
        ownerAccountId: String,
    ): Pair<PendingAttempt?, List<PendingAttempt>> =
        attemptsMutex.withLock {
            val evicted = pruneExpiredLocked(clock())
            val found = attempts[trimmedId]?.takeIf { it.ownerAccountId == ownerAccountId }
            found to evicted
        }

    private suspend fun removeAttempt(attemptId: String) {
        attemptsMutex.withLock {
            attempts.remove(attemptId)
        }
    }

    private fun evictOwnOverflowLocked(ownerAccountId: String): List<PendingAttempt> {
        val ownKeys =
            attempts.entries
                .filter { it.value.ownerAccountId == ownerAccountId }
                .map { it.key }
        val overflow = ownKeys.size - (MAX_ATTEMPTS_PER_ACCOUNT - 1)
        if (overflow <= 0) return emptyList()
        return ownKeys.take(overflow).mapNotNull { attempts.remove(it) }
    }

    private fun pruneExpiredLocked(nowMs: Long): List<PendingAttempt> {
        val removed = mutableListOf<PendingAttempt>()
        val iterator = attempts.entries.iterator()
        while (iterator.hasNext()) {
            val attempt = iterator.next().value
            val ageExceeded = nowMs - attempt.startedAtMs > EXPIRED_ATTEMPT_RETENTION_MS
            val staleTerminal = attempt.status.isTerminal() && nowMs > attempt.expiresAtMs + EXPIRED_ATTEMPT_RETENTION_MS
            val expiredPending =
                !attempt.status.isTerminal() && nowMs >= attempt.expiresAtMs + EXPIRED_ATTEMPT_RETENTION_MS
            if (ageExceeded || staleTerminal || expiredPending) {
                removed += attempt
                iterator.remove()
            }
        }
        return removed
    }

    private suspend fun cancelEvictedBestEffort(evicted: List<PendingAttempt>) {
        for (attempt in evicted) {
            attempt.mutex.withLock {
                val session = attempt.providerSession
                attempt.providerSession = null
                attempt.allowedCandidates = emptyList()
                if (!attempt.status.isTerminal()) {
                    attempt.status = SelfLinkAttemptStatus.CANCELED
                }
                if (session != null) {
                    attempt.provider.cancelBestEffort(session)
                }
            }
        }
    }

    private suspend fun expireAndCancelLocked(attempt: PendingAttempt): SelfLinkPollResult =
        cancelSessionAndMarkLocked(attempt, SelfLinkAttemptStatus.EXPIRED, EXPIRED_MESSAGE)

    private suspend fun cancelSessionAndMarkLocked(
        attempt: PendingAttempt,
        status: SelfLinkAttemptStatus,
        message: String?,
    ): SelfLinkPollResult {
        val session = attempt.providerSession
        attempt.providerSession = null
        if (session != null) {
            attempt.provider.cancelBestEffort(session)
        }
        return markTerminalLocked(attempt, status, message)
    }

    private fun markExpiredLocked(attempt: PendingAttempt): SelfLinkPollResult =
        markTerminalLocked(attempt, SelfLinkAttemptStatus.EXPIRED, EXPIRED_MESSAGE)

    private fun markTerminalLocked(
        attempt: PendingAttempt,
        status: SelfLinkAttemptStatus,
        message: String?,
    ): SelfLinkPollResult {
        attempt.providerSession = null
        attempt.allowedCandidates = emptyList()
        attempt.status = status
        attempt.message = message
        return attempt.toPollResult()
    }

    private fun PendingAttempt.toPollResult(): SelfLinkPollResult =
        SelfLinkPollResult(
            attemptId = attemptId,
            status = status,
            expiresAtMs = expiresAtMs,
            pollIntervalSeconds =
                if (status.isTerminal() || status == SelfLinkAttemptStatus.CONFIRM_REQUIRED) null else pollIntervalSeconds,
            message = message,
            candidate = allowedCandidates.singleOrNull(),
            candidates = allowedCandidates,
            pinProtectedProfilesExcluded = pinProtectedProfilesExcluded,
        )

    private fun SelfLinkAttemptStatus.isTerminal(): Boolean =
        when (this) {
            SelfLinkAttemptStatus.PENDING,
            SelfLinkAttemptStatus.OPENED,
            SelfLinkAttemptStatus.CONFIRM_REQUIRED,
            -> false

            SelfLinkAttemptStatus.LINKED,
            SelfLinkAttemptStatus.ALREADY_LINKED,
            SelfLinkAttemptStatus.NOT_FOUND,
            SelfLinkAttemptStatus.CONFLICT,
            SelfLinkAttemptStatus.EXPIRED,
            SelfLinkAttemptStatus.DENIED,
            SelfLinkAttemptStatus.CANCELED,
            SelfLinkAttemptStatus.FAILED,
            -> true
        }

    internal fun sanitizeDeviceName(raw: String): String {
        val cleaned =
            raw
                .replace("\"", "")
                .filter { ch -> ch.code >= ASCII_SPACE && ch.code != ASCII_DEL }
                .trim()
                .take(MAX_DEVICE_NAME_LENGTH)
        return cleaned.ifEmpty { "Miru" }
    }
}
