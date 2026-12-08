package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Outbound port for fetching raw GitHub latest-release JSON so [ReleaseCheckService] stays
 * framework-free in `:miru-core`.
 */
fun interface ReleaseFeedFetcher {
    suspend fun fetchLatestReleaseJson(
        releaseApiUrl: String,
        currentVersion: String,
    ): Either<MiruError.UpstreamUnavailable, String>
}
