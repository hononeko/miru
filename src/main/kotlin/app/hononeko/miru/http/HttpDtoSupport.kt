package app.hononeko.miru.http

private val LIBRARY_ARTWORK_PATH =
    Regex("^/library/metadata/([A-Za-z0-9_-]+)/(thumb|art)(?:/[^/?#]+)?/?(?:\\?.*)?$")
private val JELLYFIN_ARTWORK_PATH =
    Regex("^/Items/([A-Za-z0-9_-]+)/Images/(Primary|Backdrop)(?:/[^/?#]+)?/?(?:\\?.*)?$")

/**
 * Proxy URL for a media item's artwork (`thumb` or `art`). Media servers often point child items
 * (episodes, seasons, music tracks) at their parent's artwork path (`/library/metadata/<parentKey>/<kind>/...`
 * for Plex or `/Items/<parentKey>/Images/(Primary|Backdrop)` for Jellyfin), so the rating key comes
 * from the path when it names one for the requested kind.
 */
internal fun buildMediaArtworkUrl(
    ratingKey: String,
    artworkPath: String?,
    kind: String,
): String? {
    val path = artworkPath?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val plexMatch = LIBRARY_ARTWORK_PATH.matchEntire(path)
    val targetKey =
        if (plexMatch != null && plexMatch.groupValues[2] == kind) {
            plexMatch.groupValues[1]
        } else {
            val jfMatch = JELLYFIN_ARTWORK_PATH.matchEntire(path)
            val jfKind = jfMatch?.groupValues?.getOrNull(2)?.let { if (it == "Primary") "thumb" else "art" }
            if (jfMatch != null && jfKind == kind) {
                jfMatch.groupValues[1]
            } else {
                ratingKey
            }
        }
    return "/api/v1/media/$targetKey/$kind"
}

internal fun buildThumbUrl(
    ratingKey: String,
    thumbPath: String?,
): String? = buildMediaArtworkUrl(ratingKey = ratingKey, artworkPath = thumbPath, kind = "thumb")

internal fun String?.normalizedDisplayName(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
