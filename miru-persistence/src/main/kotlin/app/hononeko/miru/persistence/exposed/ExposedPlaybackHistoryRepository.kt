package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.ImportHistoryQueryRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.PlaybackWriteRepository
import org.jetbrains.exposed.v1.jdbc.Database

class ExposedPlaybackHistoryRepository private constructor(
    private val writeRepository: PlaybackWriteRepository,
    private val readRepository: HistoryReadRepository,
    private val importReadRepository: ImportHistoryQueryRepository,
    private val analyticsQueries: AnalyticsQueryRepository,
) : PlaybackHistoryRepository,
    PlaybackWriteRepository by writeRepository,
    HistoryReadRepository by readRepository,
    ImportHistoryQueryRepository by importReadRepository,
    AnalyticsQueryRepository by analyticsQueries {
    private constructor(
        writeRepository: PlaybackWriteRepository,
        exposedReadRepository: ExposedHistoryReadRepository,
        analyticsQueries: AnalyticsQueryRepository,
    ) : this(
        writeRepository = writeRepository,
        readRepository = exposedReadRepository,
        importReadRepository = exposedReadRepository,
        analyticsQueries = analyticsQueries,
    )

    constructor(
        database: Database,
        readDatabase: Database = database,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
        checkpointWal: (suspend () -> Unit)? = null,
    ) : this(
        writeRepository = ExposedPlaybackWriteRepository(database, readDatabase, dimensionStore, checkpointWal),
        exposedReadRepository = ExposedHistoryReadRepository(readDatabase, dimensionStore),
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
