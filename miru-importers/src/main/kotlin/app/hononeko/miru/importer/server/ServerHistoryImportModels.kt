package app.hononeko.miru.importer.server

import app.hononeko.miru.importer.port.DEFAULT_SERVER_HISTORY_BATCH_SIZE

const val MAX_SERVER_HISTORY_IMPORT_WARNINGS = 50

data class ServerHistoryImportOptions(
    val dryRun: Boolean = false,
    val sinceMs: Long? = null,
    val userIds: Set<String>? = null,
    val deduplicateCrossServer: Boolean = true,
    val watchedThresholdPercent: Int? = null,
    val minPlayDurationSeconds: Int? = null,
    val batchSize: Int = DEFAULT_SERVER_HISTORY_BATCH_SIZE,
)
