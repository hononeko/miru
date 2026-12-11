package app.hononeko.miru.importer.core

import app.hononeko.miru.analytics.persistence.PersonalHighlightsSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRepository
import org.slf4j.Logger

/**
 * Lifecycle contract implemented by async background import job managers so leader election and
 * application shutdown manage every importer uniformly without source-specific wiring.
 */
interface ImportJobLifecycle {
    val shutdownTaskName: String

    fun start()

    suspend fun stop()
}

/**
 * Builds the shared post-import invalidation hook that clears persisted Wrapped / Timely Personal
 * Highlights snapshots and runs query-planner optimization after any non-dry-run import commits plays.
 */
fun createPostImportInvalidator(
    wrappedSnapshotRepository: WrappedSnapshotRepository?,
    personalHighlightsSnapshotRepository: PersonalHighlightsSnapshotRepository?,
    onHistoryOptimized: suspend () -> Unit = {},
    logger: Logger? = null,
): suspend () -> Unit =
    {
        wrappedSnapshotRepository?.deleteAll()?.fold(
            ifLeft = { error ->
                logger?.warn("Failed to invalidate Wrapped snapshots after import: {}", error.message)
                Unit
            },
            ifRight = {},
        )
        personalHighlightsSnapshotRepository?.deleteAll()?.fold(
            ifLeft = { error ->
                logger?.warn("Failed to invalidate Personal Highlights snapshots after import: {}", error.message)
                Unit
            },
            ifRight = {},
        )
        onHistoryOptimized()
    }
