package app.hononeko.miru.importer

const val DEFAULT_TAUTULLI_API_PAGE_SIZE = 1_000
const val MAX_TAUTULLI_IMPORT_WARNINGS = 50

data class TautulliUserRow(
    val userId: String?,
    val username: String?,
    val friendlyName: String?,
    val email: String?,
    val thumb: String?,
    val isAdmin: Boolean,
)

data class TautulliHistoryRow(
    val id: Long,
    val referenceId: Long?,
    val started: Long?,
    val stopped: Long?,
    val pausedCounter: Long?,
    val viewOffset: Long?,
    val watchedStatus: Int? = null,
    val userId: String?,
    val user: String?,
    val ratingKey: String?,
    val mediaType: String?,
    val sectionId: String?,
    val player: String?,
    val product: String?,
    val platform: String?,
    val platformVersion: String? = null,
    val machineId: String?,
    val ipAddress: String?,
    val location: String?,
    val title: String?,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val parentMediaIndex: Int?,
    val mediaIndex: Int?,
    val fullTitle: String?,
    val year: Int?,
    val thumb: String?,
    val duration: Long?,
    val transcodeDecision: String?,
    val videoDecision: String?,
    val audioDecision: String?,
    val transcodeHwDecoding: Int?,
    val transcodeHwEncoding: Int?,
    val videoCodec: String?,
    val audioCodec: String?,
    val videoResolution: String?,
    val streamVideoResolution: String?,
    val streamVideoCodec: String?,
    val streamAudioCodec: String?,
    val container: String? = null,
    val streamContainer: String? = null,
    val transcodeContainer: String? = null,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val streamSubtitleDecision: String? = null,
    val subtitleCodec: String? = null,
    val streamSubtitleCodec: String? = null,
    val audioChannels: Int? = null,
    val streamAudioChannels: Int? = null,
    val videoDynamicRange: String? = null,
    val streamVideoDynamicRange: String? = null,
    val bandwidth: Int?,
    val bitrate: Int?,
    val live: Boolean = false,
)

data class TautulliApiHistoryRow(
    val referenceId: Long?,
    val rowId: Long?,
    val id: Long?,
    val date: Long?,
    val started: Long?,
    val stopped: Long?,
    val playDurationSec: Long?,
    val durationSec: Long?,
    val pausedCounterSec: Long?,
    val percentComplete: Double?,
    val watchedStatus: Double?,
    val userId: String?,
    val user: String?,
    val friendlyName: String?,
    val ratingKey: String?,
    val mediaType: String?,
    val sectionId: String?,
    val title: String?,
    val parentTitle: String?,
    val grandparentTitle: String?,
    val fullTitle: String?,
    val parentMediaIndex: Int?,
    val mediaIndex: Int?,
    val year: Int?,
    val thumb: String?,
    val guid: String?,
    val live: Boolean = false,
    val player: String?,
    val product: String?,
    val platform: String?,
    val machineId: String?,
    val ipAddress: String?,
    val location: String?,
    val transcodeDecision: String?,
    val state: String?,
)

data class TautulliApiHistoryPage(
    val recordsFiltered: Int?,
    val recordsTotal: Int?,
    val rows: List<TautulliApiHistoryRow>,
)

data class HistoryStreamSummary(
    val historyRowsRead: Int,
    val malformedRows: Int,
)

fun MutableList<String>.addBoundedWarning(message: String) {
    if (size < MAX_TAUTULLI_IMPORT_WARNINGS) {
        add(message)
    }
}
