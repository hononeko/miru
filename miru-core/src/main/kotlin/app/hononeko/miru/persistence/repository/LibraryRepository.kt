package app.hononeko.miru.persistence.repository

/**
 * Composite library repository uniting the 4 narrow CQRS ports:
 * - [LibraryCatalogRepository] — section/snapshot CRUD, cache upserts/pruning, enrichment tracking
 * - [LibraryAccessRepository] — per-user library shares and section-key resolution
 * - [LibraryAnalyticsRepository] — growth timelines, recently added, stale hygiene, Storage ROI, bundles
 * - [MediaGraphReadRepository] — Canonical Media Graph, cached hierarchy, availability, live targets, hydration
 *
 * Production consumers should depend on the narrowest port(s) they require; this composite is retained
 * for persistence composition, write-through cache invalidation decorators, and multi-facet callers.
 */
interface LibraryRepository :
    LibraryCatalogRepository,
    LibraryAccessRepository,
    LibraryAnalyticsRepository,
    MediaGraphReadRepository
