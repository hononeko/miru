package app.hononeko.miru.persistence.repository

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository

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
