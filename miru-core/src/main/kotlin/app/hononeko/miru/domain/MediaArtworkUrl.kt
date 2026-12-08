package app.hononeko.miru.domain

import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.HexFormat

private const val VERSION_TAG_HASH_LENGTH = 12
private const val PLEX_STATIC_UPLOAD_SEGMENT = "upload"

private val LIBRARY_ARTWORK_PATH =
    Regex("^/library/metadata/([A-Za-z0-9_-]+)/(thumb|art)(?:/([^/?#]+))?/?(?:\\?.*)?$")
private val JELLYFIN_ARTWORK_PATH =
    Regex("^/Items/([A-Za-z0-9_-]+)/Images/(Primary|Backdrop)(?:/[^/?#]+)?/?(?:\\?(.*))?$")
private val SILO_ARTWORK_PATH =
    Regex("^/api/v2/item-posters/([A-Za-z0-9_-]+)/?(?:\\?(.*))?$")

private val sha256ThreadLocal: ThreadLocal<MessageDigest> =
    ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
private val hexFormat: HexFormat = HexFormat.of()

fun buildDirectMediaArtworkUrl(
    ratingKey: String,
    kind: String,
    serverId: String? = null,
    version: String? = null,
): String {
    val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
    val normalizedVersion = version?.trim()?.takeIf { it.isNotEmpty() }
    val base = "/api/v1/media/$ratingKey/$kind"
    val params = ArrayList<String>(2)
    if (normalizedServerId != null) {
        params += "serverId=${URLEncoder.encode(normalizedServerId, StandardCharsets.UTF_8)}"
    }
    if (normalizedVersion != null) {
        params += "v=${URLEncoder.encode(normalizedVersion, StandardCharsets.UTF_8)}"
    }
    return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
}

/**
 * Proxy URL for a media item's artwork (`thumb` or `art`). Media servers often point child items
 * (episodes, seasons, music tracks) at their parent's artwork path (`/library/metadata/<parentKey>/<kind>/<rev>`
 * for Plex or `/Items/<parentKey>/Images/(Primary|Backdrop)?tag=<tag>` for Jellyfin), so the rating key
 * and optional short content revision hash (`?v=<tagHash>`) come from the path when it matches the requested kind.
 */
fun buildMediaArtworkUrl(
    ratingKey: String,
    artworkPath: String?,
    kind: String,
    serverId: String? = null,
): String? {
    val path = artworkPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val plexMatch = LIBRARY_ARTWORK_PATH.matchEntire(path)
    var versionTag: String? = null
    val targetKey =
        if (plexMatch != null && plexMatch.groupValues[2] == kind) {
            val rawRevision = plexMatch.groupValues[3].trim()
            if (rawRevision.isNotEmpty() && !rawRevision.equals(PLEX_STATIC_UPLOAD_SEGMENT, ignoreCase = true)) {
                versionTag = shortArtworkVersionHash(rawRevision)
            }
            plexMatch.groupValues[1]
        } else {
            val jfMatch = JELLYFIN_ARTWORK_PATH.matchEntire(path)
            val jfKind = jfMatch?.groupValues?.getOrNull(2)?.let { if (it == "Primary") "thumb" else "art" }
            if (jfMatch != null && jfKind == kind) {
                val queryTag = extractQueryParam(jfMatch.groupValues[3], "tag")
                if (queryTag != null) {
                    versionTag = shortArtworkVersionHash(queryTag)
                }
                jfMatch.groupValues[1]
            } else {
                val siloMatch = SILO_ARTWORK_PATH.matchEntire(path)
                val siloQuery = siloMatch?.groupValues?.getOrNull(2)
                val siloKind =
                    if (extractQueryParam(siloQuery, "kind").equals("backdrop", ignoreCase = true)) "art" else "thumb"
                if (siloMatch != null && siloKind == kind) {
                    val stableRevision = extractQueryParam(siloQuery, "v") ?: extractQueryParam(siloQuery, "tag")
                    if (stableRevision != null) {
                        versionTag = shortArtworkVersionHash(stableRevision)
                    }
                    siloMatch.groupValues[1]
                } else {
                    ratingKey
                }
            }
        }
    return buildDirectMediaArtworkUrl(
        ratingKey = targetKey,
        kind = kind,
        serverId = serverId,
        version = versionTag,
    )
}

fun buildThumbUrl(
    ratingKey: String,
    thumbPath: String?,
    serverId: String? = null,
): String? = buildMediaArtworkUrl(ratingKey = ratingKey, artworkPath = thumbPath, kind = "thumb", serverId = serverId)

fun shortArtworkVersionHash(rawRevision: String): String {
    val md = sha256ThreadLocal.get()
    md.reset()
    return hexFormat.formatHex(md.digest(rawRevision.toByteArray(Charsets.UTF_8))).take(VERSION_TAG_HASH_LENGTH)
}

fun String?.normalizedDisplayName(): String? = this?.trim()?.takeIf { it.isNotEmpty() }

private fun extractQueryParam(
    rawQuery: String?,
    name: String,
): String? {
    if (rawQuery.isNullOrBlank()) return null
    for (pair in rawQuery.split('&')) {
        val idx = pair.indexOf('=')
        if (idx <= 0) continue
        val key = pair.substring(0, idx)
        if (key == name) {
            val rawValue = pair.substring(idx + 1)
            val decoded =
                runCatching { URLDecoder.decode(rawValue, StandardCharsets.UTF_8) }
                    .getOrDefault(rawValue)
                    .trim()
            if (decoded.isNotEmpty()) return decoded
        }
    }
    return null
}
