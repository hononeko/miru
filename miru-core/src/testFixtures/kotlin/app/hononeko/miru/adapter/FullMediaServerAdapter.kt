package app.hononeko.miru.adapter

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
    RealtimeEventSource
