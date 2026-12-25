package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserPreferencesRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.time.ZoneId

/**
 * Loads, validates, and persists per-account UI/analytics preferences.
 */
class UserPreferencesService(
    private val accountRepository: AuthAccountRepository,
    private val preferencesRepository: UserPreferencesRepository? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun getPreferences(principal: MiruPrincipal): Either<MiruError, UserPreferences> =
        either {
            if (preferencesRepository == null) {
                return@either defaultPreferences()
            }
            val stored = preferencesRepository.findByAccountId(principal.accountId).bind()
            stored?.toDomain() ?: defaultPreferences()
        }

    suspend fun updatePreferences(
        principal: MiruPrincipal,
        command: UpdateUserPreferencesCommand,
    ): Either<MiruError, UserPreferences> =
        either {
            val current = getPreferences(principal).bind()
            val validated = validatePreferences(command, current).bind()
            val now = clock()

            if (preferencesRepository != null) {
                val account = accountRepository.findById(principal.accountId).bind()
                if (account != null) {
                    val record =
                        UserPreferencesRecord(
                            accountId = account.id,
                            theme = validated.theme,
                            palette = validated.palette,
                            timeFormat = validated.timeFormat,
                            dateFormat = validated.dateFormat,
                            defaultStatsRange = validated.defaultStatsRange,
                            relativeTimestamps = validated.relativeTimestamps,
                            analyticsMetric = validated.analyticsMetric,
                            motionPreference = validated.motionPreference,
                            smoothLiveProgress = validated.smoothLiveProgress,
                            showDashboardHighlights = validated.showDashboardHighlights,
                            timeZone = validated.timeZone,
                            updatedAtMs = now,
                        )
                    return@either preferencesRepository.upsert(record).bind().toDomain()
                }
            }

            validated.copy(updatedAtMs = now)
        }

    private fun validatePreferences(
        command: UpdateUserPreferencesCommand,
        current: UserPreferences,
    ): Either<MiruError.ValidationError, UserPreferences> =
        either {
            val theme = command.theme?.trim() ?: current.theme
            val palette = command.palette?.trim() ?: current.palette
            val timeFormat = command.timeFormat?.trim() ?: current.timeFormat
            val dateFormat = command.dateFormat?.trim() ?: current.dateFormat
            val defaultStatsRange = command.defaultStatsRange?.trim() ?: current.defaultStatsRange
            val analyticsMetric = command.analyticsMetric?.trim() ?: current.analyticsMetric
            val motionPreference = command.motionPreference?.trim() ?: current.motionPreference
            val errors = linkedMapOf<String, String>()

            if (theme !in AuthService.ALLOWED_THEMES) {
                errors["theme"] = "must be one of: ${AuthService.ALLOWED_THEMES.joinToString(", ")}"
            }
            if (palette !in AuthService.ALLOWED_PALETTES) {
                errors["palette"] = "must be one of: ${AuthService.ALLOWED_PALETTES.joinToString(", ")}"
            }
            if (timeFormat !in AuthService.ALLOWED_TIME_FORMATS) {
                errors["timeFormat"] = "must be one of: ${AuthService.ALLOWED_TIME_FORMATS.joinToString(", ")}"
            }
            if (dateFormat !in AuthService.ALLOWED_DATE_FORMATS) {
                errors["dateFormat"] = "must be one of: ${AuthService.ALLOWED_DATE_FORMATS.joinToString(", ")}"
            }
            if (defaultStatsRange !in AuthService.ALLOWED_STATS_RANGES) {
                errors["defaultStatsRange"] = "must be one of: ${AuthService.ALLOWED_STATS_RANGES.joinToString(", ")}"
            }
            if (analyticsMetric !in AuthService.ALLOWED_ANALYTICS_METRICS) {
                errors["analyticsMetric"] = "must be one of: ${AuthService.ALLOWED_ANALYTICS_METRICS.joinToString(", ")}"
            }
            if (motionPreference !in AuthService.ALLOWED_MOTION_PREFERENCES) {
                errors["motionPreference"] =
                    "must be one of: ${AuthService.ALLOWED_MOTION_PREFERENCES.joinToString(", ")}"
            }
            val timeZone = validateTimeZone(command.timeZone, current.timeZone, errors)

            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid user preferences",
                    fieldErrors = errors,
                )
            }

            UserPreferences(
                theme = theme,
                palette = palette,
                timeFormat = timeFormat,
                dateFormat = dateFormat,
                defaultStatsRange = defaultStatsRange,
                relativeTimestamps = command.relativeTimestamps ?: current.relativeTimestamps,
                analyticsMetric = analyticsMetric,
                motionPreference = motionPreference,
                smoothLiveProgress = command.smoothLiveProgress ?: current.smoothLiveProgress,
                showDashboardHighlights = command.showDashboardHighlights ?: current.showDashboardHighlights,
                timeZone = timeZone,
            )
        }

    private fun validateTimeZone(
        raw: String?,
        current: String?,
        errors: MutableMap<String, String>,
    ): String? =
        when {
            raw == null -> current
            raw.isBlank() -> null
            else -> {
                val trimmed = raw.trim()
                val validIana =
                    if (trimmed in AVAILABLE_IANA_ZONE_IDS) {
                        Either.catch { ZoneId.of(trimmed).id }.getOrNull()
                    } else {
                        null
                    }
                if (validIana == null) {
                    errors["timeZone"] =
                        "must be a valid IANA time zone identifier (e.g. America/New_York, UTC)"
                }
                validIana
            }
        }

    private fun defaultPreferences(): UserPreferences =
        UserPreferences(
            theme = AuthService.DEFAULT_THEME,
            palette = AuthService.DEFAULT_PALETTE,
            timeFormat = AuthService.DEFAULT_TIME_FORMAT,
            dateFormat = AuthService.DEFAULT_DATE_FORMAT,
            defaultStatsRange = AuthService.DEFAULT_STATS_RANGE,
            relativeTimestamps = AuthService.DEFAULT_RELATIVE_TIMESTAMPS,
            analyticsMetric = AuthService.DEFAULT_ANALYTICS_METRIC,
            motionPreference = AuthService.DEFAULT_MOTION_PREFERENCE,
            smoothLiveProgress = AuthService.DEFAULT_SMOOTH_LIVE_PROGRESS,
            showDashboardHighlights = AuthService.DEFAULT_SHOW_DASHBOARD_HIGHLIGHTS,
            timeZone = null,
            updatedAtMs = null,
        )

    companion object {
        private val AVAILABLE_IANA_ZONE_IDS: Set<String> = ZoneId.getAvailableZoneIds()
    }
}
