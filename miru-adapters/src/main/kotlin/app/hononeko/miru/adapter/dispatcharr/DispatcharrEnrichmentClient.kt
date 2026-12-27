package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import org.slf4j.LoggerFactory
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private const val CATCHUP_EPG_CACHE_TTL_MS = 60L * 1_000L
private const val CATCHUP_EPG_FAIL_OPEN_MAX_AGE_MS = 5L * 60L * 1_000L
private const val MAX_CATCHUP_EPG_CACHE_ENTRIES = 512
private const val VOD_LOGO_CACHE_TTL_MS = 10L * 60L * 1_000L
private const val MAX_VOD_LOGO_CACHE_ENTRIES = 512
private const val ENRICHMENT_CACHE_INITIAL_CAPACITY = 64
private const val MAX_CATCHUP_PROGRAMS_BATCH = 50
private const val VOD_LOGO_SEARCH_PAGE_SIZE = 10
private const val MAX_VOD_LOGO_LOOKUPS_PER_POLL = 10
private const val MAX_VOD_LOGO_URL_LENGTH = 2_048
private const val ASCII_SPACE_CODE = 0x20
private const val ASCII_DEL_CODE = 0x7F
private const val CATCHUP_PROGRAMS_PATH = "/proxy/catchup/programs/"
private const val VOD_LOGOS_PATH = "/api/vod/vodlogos/"

/**
 * Bounded, fail-open enrichment helper for optional Dispatcharr endpoints:
 * - `POST /proxy/catchup/programs/` (batch EPG metadata for active timeshift/catch-up sessions)
 * - `GET /api/vod/vodlogos/?search=...` (exact-URL lookup mapping `content_metadata.logo_url` to
 *   a same-origin `/api/vod/vodlogos/{id}/cache` numeric ID without ever fetching arbitrary URLs)
 *
 * Both endpoints stickily disable themselves if an older Dispatcharr returns `404` or Django's
 * React SPA HTML catch-all, while continuing fail-open on transient errors.
 */
internal class DispatcharrEnrichmentClient(
    private val authSession: DispatcharrAuthSession,
    private val clock: () -> Long,
) {
    private data class CachedCatchupProgram(
        val program: DispatcharrCatchupProgramDto?,
        val cachedAtMs: Long,
    ) {
        fun isFresh(nowMs: Long): Boolean = nowMs - cachedAtMs < CATCHUP_EPG_CACHE_TTL_MS

        fun isUsableFailOpen(nowMs: Long): Boolean =
            program != null && nowMs - cachedAtMs < CATCHUP_EPG_FAIL_OPEN_MAX_AGE_MS
    }

    private data class CachedVodLogoLookup(
        val logoId: Int?,
        val cachedAtMs: Long,
    ) {
        fun isFresh(nowMs: Long): Boolean = nowMs - cachedAtMs < VOD_LOGO_CACHE_TTL_MS
    }

    private val logger = LoggerFactory.getLogger(DispatcharrEnrichmentClient::class.java)

    @Volatile
    private var catchupProgramsUnsupported: Boolean = false

    @Volatile
    private var vodLogosUnsupported: Boolean = false

    private val catchupProgramCache =
        BoundedTtlCache<String, CachedCatchupProgram>(
            maxEntries = MAX_CATCHUP_EPG_CACHE_ENTRIES,
            clock = clock,
            initialCapacity = ENRICHMENT_CACHE_INITIAL_CAPACITY,
        )

    private val vodLogoCache =
        BoundedTtlCache<String, CachedVodLogoLookup>(
            maxEntries = MAX_VOD_LOGO_CACHE_ENTRIES,
            clock = clock,
            initialCapacity = ENRICHMENT_CACHE_INITIAL_CAPACITY,
        )

    suspend fun loadCatchupPrograms(
        sessions: List<DispatcharrTimeshiftSessionDto>,
        channelsByUuid: Map<String, DispatcharrChannelDto>,
    ): Map<String, DispatcharrCatchupProgramDto> {
        if (catchupProgramsUnsupported || sessions.isEmpty()) return emptyMap()
        val channelsById =
            channelsByUuid.values
                .mapNotNull { ch -> ch.id?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }?.let { it to ch } }
                .toMap()

        val nowMs = clock()
        val resolved = LinkedHashMap<String, DispatcharrCatchupProgramDto>()
        val staleRequests = ArrayList<DispatcharrCatchupProgramRequestItemDto>()
        val cacheKeyBySessionId = LinkedHashMap<String, String>()

        for (session in sessions) {
            if (session.connections.isEmpty()) continue
            val sessionId = session.sessionId.trim()
            if (sessionId.isEmpty() || sessionId in cacheKeyBySessionId) continue
            val programmeStart = session.programmeStart?.trim().orEmpty()
            val channelUuid =
                (
                    session.channelUuid?.trim()?.takeIf { it.isNotEmpty() }
                        ?: session.channelId?.contentOrNull?.trim()?.let { channelsById[it]?.uuid?.trim() }
                            ?.takeIf { it.isNotEmpty() }
                ).orEmpty()
            if (programmeStart.isEmpty() || channelUuid.isEmpty()) continue

            val cacheKey = "$sessionId|$channelUuid|$programmeStart"
            cacheKeyBySessionId[sessionId] = cacheKey
            val cached = catchupProgramCache.get(cacheKey)
            if (cached != null && cached.isFresh(nowMs)) {
                cached.program?.let { resolved[sessionId] = it }
            } else if (staleRequests.size < MAX_CATCHUP_PROGRAMS_BATCH) {
                staleRequests +=
                    DispatcharrCatchupProgramRequestItemDto(
                        sessionId = sessionId,
                        channelUuid = channelUuid,
                        programmeStart = programmeStart,
                    )
            }
        }
        if (staleRequests.isEmpty()) return resolved

        val payload = DispatcharrJson.encodeToString(DispatcharrCatchupProgramsRequestDto(sessions = staleRequests))
        val raw =
            authSession.postJson(CATCHUP_PROGRAMS_PATH, payload, resourceHint = "catchup programs").fold(
                ifLeft = { err ->
                    // Django's SPA TemplateView catch-all returns 405 Method Not Allowed for unknown POST routes.
                    val isUnsupported =
                        err is MiruError.NotFound ||
                            (err is MiruError.UpstreamUnavailable && err.httpStatusCode == HttpStatusCode.MethodNotAllowed.value)
                    if (isUnsupported) {
                        catchupProgramsUnsupported = true
                    } else {
                        logger.debug("Dispatcharr catch-up EPG lookup failed (continuing fail-open): {}", err.message)
                        collectFailOpenCatchupPrograms(staleRequests, cacheKeyBySessionId, nowMs, resolved)
                    }
                    return resolved
                },
                ifRight = { it },
            )

        val decoded = decodeCatchupPrograms(raw)
        if (decoded == null) {
            if (isHtmlResponse(raw)) {
                catchupProgramsUnsupported = true
            } else {
                logger.warn("Dispatcharr catch-up EPG response decode failed (continuing fail-open)")
                collectFailOpenCatchupPrograms(staleRequests, cacheKeyBySessionId, nowMs, resolved)
            }
            return resolved
        }

        val fetchedBySessionId =
            decoded.sessions
                .mapNotNull { prog ->
                    val sid = prog.sessionId?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    sid to prog
                }.toMap()
        val updatedAtMs = clock()
        for (req in staleRequests) {
            val cacheKey = cacheKeyBySessionId[req.sessionId] ?: continue
            val prog = fetchedBySessionId[req.sessionId]?.takeIf { !it.title.isNullOrBlank() }
            catchupProgramCache.put(
                cacheKey,
                CachedCatchupProgram(program = prog, cachedAtMs = updatedAtMs),
            )
            if (prog != null) {
                resolved[req.sessionId] = prog
            }
        }
        return resolved
    }

    suspend fun loadVodLogoIds(vodStats: DispatcharrVodStatsResponseDto): Map<String, Int> {
        if (vodLogosUnsupported || vodStats.vodConnections.isEmpty()) return emptyMap()
        val distinctUrls = LinkedHashSet<String>()
        for (group in vodStats.vodConnections) {
            group.contentMetadata?.logoUrl?.trim()?.takeIf(::isSafeVodLogoSearchUrl)?.let(distinctUrls::add)
            for (conn in group.connections) {
                conn.contentMetadata?.logoUrl?.trim()?.takeIf(::isSafeVodLogoSearchUrl)?.let(distinctUrls::add)
            }
        }
        if (distinctUrls.isEmpty()) return emptyMap()

        val nowMs = clock()
        val resolved = LinkedHashMap<String, Int>()
        var uncachedLookups = 0
        for (logoUrl in distinctUrls) {
            if (vodLogosUnsupported) break
            val cached = vodLogoCache.get(logoUrl)
            if (cached != null && cached.isFresh(nowMs)) {
                cached.logoId?.let { resolved[logoUrl] = it }
                continue
            }
            if (uncachedLookups >= MAX_VOD_LOGO_LOOKUPS_PER_POLL) continue
            uncachedLookups++
            val fetchedId = fetchVodLogoId(logoUrl) ?: continue
            resolved[logoUrl] = fetchedId
        }
        return resolved
    }

    private fun isSafeVodLogoSearchUrl(raw: String): Boolean =
        raw.isNotEmpty() &&
            raw.length <= MAX_VOD_LOGO_URL_LENGTH &&
            raw.none { it.code < ASCII_SPACE_CODE || it.code == ASCII_DEL_CODE }

    private suspend fun fetchVodLogoId(logoUrl: String): Int? {
        val encoded = URLEncoder.encode(logoUrl, StandardCharsets.UTF_8)
        val path = "$VOD_LOGOS_PATH?search=$encoded&page_size=$VOD_LOGO_SEARCH_PAGE_SIZE"
        val raw =
            authSession.getJson(path, resourceHint = "vod logos").fold(
                ifLeft = { err ->
                    if (err is MiruError.NotFound) {
                        vodLogosUnsupported = true
                    } else {
                        logger.debug("Dispatcharr VOD logo lookup failed (continuing fail-open): {}", err.message)
                    }
                    return null
                },
                ifRight = { it },
            )
        val logos = decodeVodLogos(raw)
        if (logos == null) {
            if (isHtmlResponse(raw)) {
                vodLogosUnsupported = true
            }
            return null
        }
        val matchedId =
            logos
                .firstOrNull { dto -> dto.id > 0 && dto.url?.trim() == logoUrl }
                ?.id
        vodLogoCache.put(logoUrl, CachedVodLogoLookup(logoId = matchedId, cachedAtMs = clock()))
        return matchedId
    }

    private fun collectFailOpenCatchupPrograms(
        requests: List<DispatcharrCatchupProgramRequestItemDto>,
        cacheKeyBySessionId: Map<String, String>,
        nowMs: Long,
        target: MutableMap<String, DispatcharrCatchupProgramDto>,
    ) {
        for (req in requests) {
            val cacheKey = cacheKeyBySessionId[req.sessionId] ?: continue
            val entry = catchupProgramCache.get(cacheKey) ?: continue
            if (entry.isUsableFailOpen(nowMs)) {
                entry.program?.let { target[req.sessionId] = it }
            } else {
                catchupProgramCache.remove(cacheKey)
            }
        }
    }

    private fun decodeCatchupPrograms(raw: String): DispatcharrCatchupProgramsResponseDto? {
        val obj = Either.catch { DispatcharrJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return null
        if ("sessions" !in obj) return null
        return Either.catch { DispatcharrJson.decodeFromString<DispatcharrCatchupProgramsResponseDto>(raw) }.getOrNull()
    }

    private fun decodeVodLogos(raw: String): List<DispatcharrVodLogoDto>? {
        val element = Either.catch { DispatcharrJson.parseToJsonElement(raw) }.getOrNull() ?: return null
        return when (element) {
            is JsonArray -> Either.catch { DispatcharrJson.decodeFromString<List<DispatcharrVodLogoDto>>(raw) }.getOrNull()
            is JsonObject -> {
                if ("results" !in element) {
                    null
                } else {
                    Either.catch { DispatcharrJson.decodeFromString<DispatcharrPaginatedVodLogosDto>(raw).results }.getOrNull()
                }
            }
            else -> null
        }
    }

    private fun isHtmlResponse(raw: String): Boolean {
        val prefix = raw.trimStart().take(32).lowercase()
        return prefix.startsWith("<!doctype html") || prefix.startsWith("<html")
    }
}
