package app.hononeko.miru.persistence.repository

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.analytics.persistence.ExposedAnalyticsQueryRepository
import app.hononeko.miru.persistence.DatabaseHandle
import org.jetbrains.exposed.v1.jdbc.Database

/**
 * Composite playback history repository uniting the CQRS write port ([PlaybackWriteRepository]),
 * read-only history query port ([HistoryReadRepository]), and analytics query port
 * ([AnalyticsQueryRepository]).
 *
 * Production consumers depend strictly on their narrow CQRS port:
 * - Live session tracking, bulk imports, and rollup maintenance -> [PlaybackWriteRepository]
 * - History browsing, media/user/compat reads -> [HistoryReadRepository]
 * - Stats, Wrapped, and Highlights services -> [AnalyticsQueryRepository]
 */
interface PlaybackHistoryRepository :
    PlaybackWriteRepository,
    HistoryReadRepository,
    AnalyticsQueryRepository

class ExposedPlaybackHistoryRepository private constructor(
    private val writeRepository: PlaybackWriteRepository,
    private val readRepository: HistoryReadRepository,
    private val analyticsQueries: AnalyticsQueryRepository,
) : PlaybackHistoryRepository,
    PlaybackWriteRepository by writeRepository,
    HistoryReadRepository by readRepository,
    AnalyticsQueryRepository by analyticsQueries {
    constructor(
        database: Database,
        readDatabase: Database = database,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
        checkpointWal: (suspend () -> Unit)? = null,
    ) : this(
        writeRepository = ExposedPlaybackWriteRepository(database, readDatabase, dimensionStore, checkpointWal),
        readRepository = ExposedHistoryReadRepository(readDatabase, dimensionStore),
        analyticsQueries = ExposedAnalyticsQueryRepository(readDatabase, dimensionStore),
    )

    constructor(
        handle: DatabaseHandle,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        dimensionStore = dimensionStore,
        checkpointWal = { handle.checkpointWalPassive() },
    )
}
