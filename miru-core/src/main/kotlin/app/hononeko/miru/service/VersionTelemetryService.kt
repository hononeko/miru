package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.TelemetryStateRecord
import app.hononeko.miru.persistence.repository.TelemetryStateRepository
import arrow.core.Either
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

private val logger = LoggerFactory.getLogger("app.hononeko.miru.service.VersionTelemetryService")

private const val MINUTES_PER_DAY = 1_440
private const val MINUTES_PER_HOUR = 60
private val REPORTABLE_VERSION_REGEX = Regex("^[0-9A-Za-z._-]{1,64}$")

@Suppress("LongParameterList")
class VersionTelemetryService(
    private val currentVersion: String,
    private val enabled: Boolean,
    private val isInMemoryDatabase: Boolean = false,
    private val sender: TelemetrySender,
    private val stateRepository: TelemetryStateRepository? = null,
    private val endpointUrl: String = DEFAULT_TELEMETRY_ENDPOINT_URL,
    private val cronCooldown: Duration = DEFAULT_CRON_COOLDOWN,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val installationIdGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    val isEnabled: Boolean get() = enabled

    private val mutex = Mutex()

    @Volatile
    private var lastState: TelemetryStateRecord? = null

    /**
     * Resolves or seeds the persisted random installation UUIDv4 at startup so [defaultCronExpression]
     * is deterministic across restarts and HA leader transitions.
     *
     * Never writes to the database when telemetry is disabled or running on an in-memory database.
     */
    suspend fun resolveInstallationId(): String? {
        if (!enabled || isInMemoryDatabase) {
            return null
        }
        return mutex.withLock {
            ensureState(clockMs())?.installationId
        }
    }

    /**
     * Returns a deterministic daily UTC cron expression derived from the installation ID, spreading
     * global pings uniformly across all 1,440 UTC minutes. Falls back to [FALLBACK_CRON_EXPRESSION]
     * if no installation ID has been resolved yet.
     */
    fun defaultCronExpression(): String =
        lastState?.installationId?.let(::cronForInstallationId) ?: FALLBACK_CRON_EXPRESSION

    /**
     * Sends a minimal anonymous version heartbeat (`installationId` + `version`) to the telemetry
     * endpoint, persisting `last_sent_at_ms` and `last_sent_version` on success.
     *
     * When [force] is `false` (scheduled cron runs), enforces [cronCooldown]; when [force] is `true`
     * (manual Run Now), bypasses the cooldown while still respecting opt-out, in-memory DB, and
     * reportable-version guards.
     */
    @Suppress("ReturnCount")
    suspend fun reportVersion(force: Boolean = false): Either<MiruError, String> {
        if (!enabled) {
            return Either.Right("Anonymous version telemetry is disabled")
        }
        if (isInMemoryDatabase) {
            return Either.Right("Skipped (in-memory database)")
        }

        val normalizedVersion = currentVersion.trim()
        if (!isReportableVersion(normalizedVersion)) {
            val label = normalizedVersion.ifEmpty { "blank" }
            return Either.Right("Skipped (non-reportable version: $label)")
        }

        return mutex.withLock {
            val nowMs = clockMs()
            val state =
                ensureState(nowMs)
                    ?: return@withLock Either.Left(
                        MiruError.PersistenceError(
                            operation = "telemetry_state_get_or_create",
                            message = "Failed to initialize telemetry installation ID",
                        ),
                    )

            val lastSentAtMs = state.lastSentAtMs
            if (!force && lastSentAtMs != null) {
                val elapsedMs = nowMs - lastSentAtMs
                if (elapsedMs in 0 until cronCooldown.inWholeMilliseconds) {
                    val lastVer = state.lastSentVersion ?: normalizedVersion
                    return@withLock Either.Right("Skipped (reported recently; version $lastVer)")
                }
            }

            when (val sent = sender.sendPing(endpointUrl, state.installationId, normalizedVersion)) {
                is Either.Left -> Either.Left(sent.value)
                is Either.Right -> {
                    val sentAtMs = clockMs()
                    val updated =
                        state.copy(
                            lastSentAtMs = sentAtMs,
                            lastSentVersion = normalizedVersion,
                            updatedAtMs = sentAtMs,
                        )
                    lastState = updated
                    stateRepository?.recordSent(normalizedVersion, sentAtMs)?.fold(
                        ifLeft = { error ->
                            logger.warn("Failed to persist telemetry send state: {}", error.message)
                        },
                        ifRight = { persisted ->
                            if (persisted != null) {
                                lastState = persisted
                            }
                        },
                    )
                    Either.Right("Reported version $normalizedVersion")
                }
            }
        }
    }

    private suspend fun ensureState(nowMs: Long): TelemetryStateRecord? {
        val repo = stateRepository
        if (repo == null) {
            val existing = lastState
            if (existing != null) return existing
            val created =
                TelemetryStateRecord(
                    installationId = installationIdGenerator(),
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
            lastState = created
            return created
        }

        val candidateId = lastState?.installationId ?: installationIdGenerator()
        return repo.getOrCreate(installationId = candidateId, nowMs = nowMs).fold(
            ifLeft = { error ->
                logger.warn("Failed to read or seed telemetry state: {}", error.message)
                lastState
            },
            ifRight = { persisted ->
                lastState = persisted
                persisted
            },
        )
    }

    companion object {
        const val DEFAULT_TELEMETRY_ENDPOINT_URL = "https://telemetry.miru.hononeko.app/v1/ping"
        const val FALLBACK_CRON_EXPRESSION = "27 3 * * *"
        val DEFAULT_CRON_COOLDOWN: Duration = 20.hours

        fun isReportableVersion(version: String): Boolean {
            val trimmed = version.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.equals("dev", ignoreCase = true)) return false
            return REPORTABLE_VERSION_REGEX.matches(trimmed)
        }

        fun cronForInstallationId(installationId: String): String {
            val minuteOfDay = Math.floorMod(installationId.hashCode(), MINUTES_PER_DAY)
            val hour = minuteOfDay / MINUTES_PER_HOUR
            val minute = minuteOfDay % MINUTES_PER_HOUR
            return "$minute $hour * * *"
        }
    }
}
