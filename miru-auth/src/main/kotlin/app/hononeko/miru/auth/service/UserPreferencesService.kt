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

            if (theme !in ALLOWED_THEMES) {
                errors["theme"] = "must be one of: ${ALLOWED_THEMES.joinToString(", ")}"
            }
            if (palette !in ALLOWED_PALETTES) {
                errors["palette"] = "must be one of: ${ALLOWED_PALETTES.joinToString(", ")}"
            }
            if (timeFormat !in ALLOWED_TIME_FORMATS) {
                errors["timeFormat"] = "must be one of: ${ALLOWED_TIME_FORMATS.joinToString(", ")}"
            }
            if (dateFormat !in ALLOWED_DATE_FORMATS) {
                errors["dateFormat"] = "must be one of: ${ALLOWED_DATE_FORMATS.joinToString(", ")}"
            }
            if (defaultStatsRange !in ALLOWED_STATS_RANGES) {
                errors["defaultStatsRange"] = "must be one of: ${ALLOWED_STATS_RANGES.joinToString(", ")}"
            }
            if (analyticsMetric !in ALLOWED_ANALYTICS_METRICS) {
                errors["analyticsMetric"] = "must be one of: ${ALLOWED_ANALYTICS_METRICS.joinToString(", ")}"
            }
            if (motionPreference !in ALLOWED_MOTION_PREFERENCES) {
                errors["motionPreference"] =
                    "must be one of: ${ALLOWED_MOTION_PREFERENCES.joinToString(", ")}"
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
            theme = DEFAULT_THEME,
            palette = DEFAULT_PALETTE,
            timeFormat = DEFAULT_TIME_FORMAT,
            dateFormat = DEFAULT_DATE_FORMAT,
            defaultStatsRange = DEFAULT_STATS_RANGE,
            relativeTimestamps = DEFAULT_RELATIVE_TIMESTAMPS,
            analyticsMetric = DEFAULT_ANALYTICS_METRIC,
            motionPreference = DEFAULT_MOTION_PREFERENCE,
            smoothLiveProgress = DEFAULT_SMOOTH_LIVE_PROGRESS,
            showDashboardHighlights = DEFAULT_SHOW_DASHBOARD_HIGHLIGHTS,
            timeZone = null,
            updatedAtMs = null,
        )

    companion object {
        const val DEFAULT_THEME = "system"
        const val DEFAULT_PALETTE = "hononeko"
        const val DEFAULT_TIME_FORMAT = "24h"
        const val DEFAULT_DATE_FORMAT = "iso"
        const val DEFAULT_STATS_RANGE = "30d"
        const val DEFAULT_RELATIVE_TIMESTAMPS = true
        const val DEFAULT_ANALYTICS_METRIC = "plays"
        const val DEFAULT_MOTION_PREFERENCE = "system"
        const val DEFAULT_SMOOTH_LIVE_PROGRESS = true
        const val DEFAULT_SHOW_DASHBOARD_HIGHLIGHTS = true

        val ALLOWED_THEMES = listOf("system", "dark", "light")
        val ALLOWED_PALETTES =
            listOf("hononeko", "monochrome", "oled-cobalt", "kintsugi", "catppuccin", "nord", "gruvbox", "rose-pine")
        val ALLOWED_TIME_FORMATS = listOf("24h", "12h")
        val ALLOWED_DATE_FORMATS = listOf("iso", "mdy", "dmy")
        val ALLOWED_STATS_RANGES = listOf("7d", "30d", "90d", "all")
        val ALLOWED_ANALYTICS_METRICS = listOf("plays", "duration")
        val ALLOWED_MOTION_PREFERENCES = listOf("system", "full", "reduced")

        private val AVAILABLE_IANA_ZONE_IDS: Set<String> = ZoneId.getAvailableZoneIds()
    }
}
