package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Composite test-fixture interface combining [MediaServerAdapter] with every optional capability
 * facet so Kotest unit tests using MockK mocks or full-capability fakes can stub and verify all
 * facet operations cleanly.
 */
interface FullMediaServerAdapter :
    MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    HistoryExportCapability,
    ImageScalingCapability,
    RealtimeEventSource {
    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails>

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        super<MediaDetailsCapability>.fetchMediaChildren(ratingKey = ratingKey, allLeaves = allLeaves)
}
