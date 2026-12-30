package app.hononeko.miru.metrics

import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.analytics.cache.AnalyticsQueryTelemetry
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.port.WritePriority
import app.hononeko.miru.session.ReconcileTrigger

/**
 * Strictly bounded Prometheus label normalizers and deterministic server label disambiguator
 * shared by Miru's domain meter binders.
 */
object MetricTagNormalizer {
    private const val DEFAULT_SERVER_LABEL = "unknown"
    private const val UNKNOWN_VALUE = "unknown"
    private const val OTHER_VALUE = "other"

    private val VALID_CORE_WRITE_OPERATIONS = CoreWriteOperation.entries.map { it.label }.toSet()
    private val VALID_WRITE_PRIORITIES = WritePriority.entries.map { it.name.lowercase() }.toSet()
    private val VALID_RECONCILE_TRIGGERS = ReconcileTrigger.entries.map { it.name.lowercase() }.toSet()
    private val VALID_BACKUP_TRIGGERS = BackupTrigger.entries.map { it.wireValue }.toSet()
    private val VALID_STATS_ENDPOINTS: Set<String> = AnalyticsQueryTelemetry.ALL_STATS_CACHE_ENDPOINT_LABELS
    private val VALID_DECISIONS = StreamDecision.entries.map { it.name.lowercase() }.toSet()
    private val VALID_LOCATIONS = StreamLocation.entries.map { it.name.lowercase() }.toSet()
    private val VALID_MEDIA_TYPES = MediaType.entries.map { it.name.lowercase() }.toSet()
    private val VALID_SECTION_TYPES = LibrarySectionType.entries.map { it.name.lowercase() }.toSet()
    private val INBOUND_CLASSIFIER_REGEX = Regex("^[a-z0-9_-]{1,32}$")

    fun normalizeCoreWriteOperation(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_CORE_WRITE_OPERATIONS) candidate else OTHER_VALUE
    }

    fun normalizeWritePriority(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_WRITE_PRIORITIES) candidate else WritePriority.HIGH.name.lowercase()
    }

    fun normalizeReconcileTrigger(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_RECONCILE_TRIGGERS) candidate else OTHER_VALUE
    }

    fun normalizeBackupTrigger(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_BACKUP_TRIGGERS) candidate else BackupTrigger.MANUAL.wireValue
    }

    fun normalizeStatsEndpoint(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_STATS_ENDPOINTS) candidate else OTHER_VALUE
    }

    fun normalizeDecision(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_DECISIONS) candidate else UNKNOWN_VALUE
    }

    fun normalizeLocation(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_LOCATIONS) candidate else UNKNOWN_VALUE
    }

    fun normalizeMediaType(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_MEDIA_TYPES) candidate else UNKNOWN_VALUE
    }

    fun normalizeSectionType(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (candidate in VALID_SECTION_TYPES) candidate else OTHER_VALUE
    }

    fun disambiguateServerLabels(serverNamesById: Map<String, String>): Map<String, String> {
        val trimmedById =
            serverNamesById.mapValues { (id, name) ->
                name.trim().ifEmpty { id.trim().ifEmpty { DEFAULT_SERVER_LABEL } }
            }
        val idsByName = linkedMapOf<String, MutableList<String>>()
        for ((id, name) in trimmedById) {
            idsByName.getOrPut(name) { mutableListOf() } += id
        }
        val result = linkedMapOf<String, String>()
        for ((name, ids) in idsByName) {
            if (ids.size == 1) {
                result[ids.first()] = name
            } else {
                val sortedIds = ids.sorted()
                var prefixLen = 4
                while (prefixLen < 36 && sortedIds.map { it.take(prefixLen) }.distinct().size < sortedIds.size) {
                    prefixLen += 4
                }
                for (id in sortedIds) {
                    result[id] = "$name (${id.take(prefixLen)})"
                }
            }
        }
        return result
    }

    fun normalizeInboundClassifier(raw: String?): String {
        val candidate = raw?.trim()?.lowercase().orEmpty()
        return if (INBOUND_CLASSIFIER_REGEX.matches(candidate)) candidate else UNKNOWN_VALUE
    }

    fun normalizeLibraryLabel(
        title: String,
        sectionKey: String,
    ): String =
        title.trim().takeIf { it.isNotEmpty() }
            ?: sectionKey.trim().takeIf { it.isNotEmpty() }
            ?: UNKNOWN_VALUE
}
