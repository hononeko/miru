package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import org.jetbrains.exposed.v1.jdbc.Database

/**
 * Thin delegating composite facade implementing [LibraryRepository] over the 4 concrete narrow
 * Exposed repositories ([ExposedLibraryCatalogRepository], [ExposedLibraryAccessRepository],
 * [ExposedLibraryAnalyticsRepository], [ExposedMediaGraphReadRepository]).
 */
class ExposedLibraryRepository private constructor(
    private val catalogRepository: ExposedLibraryCatalogRepository,
    private val accessRepository: ExposedLibraryAccessRepository,
    private val analyticsRepository: ExposedLibraryAnalyticsRepository,
    private val mediaGraphRepository: ExposedMediaGraphReadRepository,
) : LibraryRepository,
    LibraryCatalogRepository by catalogRepository,
    LibraryAccessRepository by accessRepository,
    LibraryAnalyticsRepository by analyticsRepository,
    MediaGraphReadRepository by mediaGraphRepository {
    private constructor(
        database: Database,
        readDatabase: Database,
        mediaGraphRepository: ExposedMediaGraphReadRepository,
    ) : this(
        catalogRepository =
            ExposedLibraryCatalogRepository(
                database = database,
                readDatabase = readDatabase,
                onDeepSyncStateChanged = mediaGraphRepository::invalidateDeepSyncCache,
            ),
        accessRepository = ExposedLibraryAccessRepository(database = database, readDatabase = readDatabase),
        analyticsRepository = ExposedLibraryAnalyticsRepository(readDatabase = readDatabase),
        mediaGraphRepository = mediaGraphRepository,
    )

    constructor(
        database: Database,
        readDatabase: Database = database,
        isCacheActive: () -> Boolean = { false },
    ) : this(
        database = database,
        readDatabase = readDatabase,
        mediaGraphRepository = ExposedMediaGraphReadRepository(readDatabase = readDatabase, isCacheActive = isCacheActive),
    )

    constructor(
        handle: DatabaseHandle,
        isCacheActive: () -> Boolean = { false },
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        isCacheActive = isCacheActive,
    )

    fun invalidateDeepSyncCache() {
        mediaGraphRepository.invalidateDeepSyncCache()
    }
}
