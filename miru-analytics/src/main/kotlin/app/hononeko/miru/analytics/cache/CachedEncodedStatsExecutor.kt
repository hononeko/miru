package app.hononeko.miru.analytics.cache

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either

/**
 * Reusable plan pairing a cacheable query's endpoint metadata, key+context resolver, and compute
 * function so `getX` and `getXEncoded` share one definition without duplicated boilerplate.
 */
class CachedStatsPlan<C, T : Any>(
    val endpoint: String = "other",
    val range: String? = null,
    val resolveKeyAndContext: suspend Raise<MiruError>.(generation: Long) -> Pair<StatsCacheKey<T>, C>,
    val compute: suspend (C?) -> Either<MiruError, T>,
)

/**
 * Shared cache + concurrency bulkhead + latency telemetry executor for analytics endpoints that
 * expose both a typed domain result (`Either<MiruError, T>`) and a pre-encoded HTTP fast-path
 * (`Either<MiruError, StatsHttpResponse<T>>`).
 *
 * Centralizing both execution modes eliminates duplicated `getX` / `getXEncoded` cache wiring in
 * `AnalyticsScopeSupport`, `StatsOverviewService`, and `LibraryQueryService`.
 */
class CachedEncodedStatsExecutor(
    private val statsCache: StatsResultCache?,
    private val readBulkhead: AnalyticsReadBulkhead? = statsCache?.readBulkhead,
    private val analyticsTelemetry: AnalyticsQueryTelemetry? = statsCache?.analyticsTelemetry,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    suspend fun <C, T : Any> executePlan(plan: CachedStatsPlan<C, T>): Either<MiruError, T> =
        executeWithContext(
            endpoint = plan.endpoint,
            range = plan.range,
            resolveKeyAndContext = plan.resolveKeyAndContext,
            compute = plan.compute,
        )

    suspend fun <C, T : Any> executePlanEncoded(plan: CachedStatsPlan<C, T>): Either<MiruError, StatsHttpResponse<T>> =
        executeEncodedWithContext(
            endpoint = plan.endpoint,
            range = plan.range,
            resolveKeyAndContext = plan.resolveKeyAndContext,
            compute = plan.compute,
        )
    /**
     * Executes a cacheable stats query returning a decoded domain model [T].
     * If [resolveKeyAndContext] fails, falls through to [compute]`(null)` so the authoritative
     * validation/RBAC error surfaces without polluting the cache.
     */
    suspend fun <C, T : Any> executeWithContext(
        endpoint: String = "other",
        range: String? = null,
        resolveKeyAndContext: suspend Raise<MiruError>.(generation: Long) -> Pair<StatsCacheKey<T>, C>,
        compute: suspend (C?) -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        val cache =
            statsCache?.takeIf { it.enabled }
                ?: return measure(endpoint, range) { runGuarded(endpoint) { compute(null) } }
        val generation = cache.currentGeneration()
        val resolved =
            either { resolveKeyAndContext(generation) }.getOrNull()
                ?: return measure(endpoint, range) { runGuarded(endpoint) { compute(null) } }
        return measure(resolved.first.endpoint.label, resolved.first.period) {
            cache.getOrCompute(resolved.first, nowMs = clock(), compute = { compute(resolved.second) })
        }
    }

    /** Pre-encoded HTTP fast-path counterpart of [executeWithContext]. */
    suspend fun <C, T : Any> executeEncodedWithContext(
        endpoint: String = "other",
        range: String? = null,
        resolveKeyAndContext: suspend Raise<MiruError>.(generation: Long) -> Pair<StatsCacheKey<T>, C>,
        compute: suspend (C?) -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> {
        val cache =
            statsCache?.takeIf { it.enabled }
                ?: return measure(endpoint, range) { runGuarded(endpoint) { compute(null) }.map { StatsHttpResponse.Direct(it) } }
        val generation = cache.currentGeneration()
        val resolved =
            either { resolveKeyAndContext(generation) }.getOrNull()
                ?: return measure(endpoint, range) { runGuarded(endpoint) { compute(null) }.map { StatsHttpResponse.Direct(it) } }
        return measure(resolved.first.endpoint.label, resolved.first.period) {
            cache.getOrComputeEncoded(resolved.first, nowMs = clock(), compute = { compute(resolved.second) })
        }
    }

    /** Context-free convenience variant of [executeWithContext]. */
    suspend fun <T : Any> execute(
        endpoint: String = "other",
        range: String? = null,
        resolveKey: suspend Raise<MiruError>.(generation: Long) -> StatsCacheKey<T>,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        executeWithContext(
            endpoint = endpoint,
            range = range,
            resolveKeyAndContext = { generation -> resolveKey(generation) to Unit },
            compute = { compute() },
        )

    /** Context-free pre-encoded convenience variant of [executeEncodedWithContext]. */
    suspend fun <T : Any> executeEncoded(
        endpoint: String = "other",
        range: String? = null,
        resolveKey: suspend Raise<MiruError>.(generation: Long) -> StatsCacheKey<T>,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> =
        executeEncodedWithContext(
            endpoint = endpoint,
            range = range,
            resolveKeyAndContext = { generation -> resolveKey(generation) to Unit },
            compute = { compute() },
        )

    /**
     * Executes a query whose pre-validated cache key is already built from a captured generation
     * (failing fast on validation/RBAC errors before entering telemetry/cache).
     */
    suspend fun <T : Any> executeDirect(
        endpoint: String,
        rangeLabel: String,
        nowMs: Long = clock(),
        buildKey: (generation: Long) -> StatsCacheKey<T>,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        val cache = statsCache?.takeIf { it.enabled }
        val generation = cache?.currentGeneration()
        return measure(endpoint, rangeLabel) {
            if (cache == null || generation == null) {
                runGuarded(endpoint, compute)
            } else {
                cache.getOrCompute(buildKey(generation), nowMs = nowMs, compute = compute)
            }
        }
    }

    /** Pre-encoded HTTP fast-path counterpart of [executeDirect]. */
    suspend fun <T : Any> executeDirectEncoded(
        endpoint: String,
        rangeLabel: String,
        nowMs: Long = clock(),
        buildKey: (generation: Long) -> StatsCacheKey<T>,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> {
        val cache = statsCache?.takeIf { it.enabled }
        val generation = cache?.currentGeneration()
        return measure(endpoint, rangeLabel) {
            if (cache == null || generation == null) {
                runGuarded(endpoint, compute).map { StatsHttpResponse.Direct(it) }
            } else {
                cache.getOrComputeEncoded(buildKey(generation), nowMs = nowMs, compute = compute)
            }
        }
    }

    /** Uncached guarded + measured execution for non-cacheable queries. */
    suspend fun <T : Any> executeUncachedEncoded(
        endpoint: String,
        range: String?,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> =
        measure(endpoint, range) {
            runGuarded(endpoint, compute).map { StatsHttpResponse.Direct(it) }
        }

    private suspend fun <T> measure(
        endpoint: String,
        range: String?,
        block: suspend () -> T,
    ): T = analyticsTelemetry?.measure(endpoint, range, block) ?: block()

    private suspend fun <T : Any> runGuarded(
        operation: String,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> = readBulkhead?.withPermit(operation, compute) ?: compute()
}
