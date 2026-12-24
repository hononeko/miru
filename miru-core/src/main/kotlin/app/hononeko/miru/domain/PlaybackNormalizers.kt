package app.hononeko.miru.domain

const val MOVIE_KEY_YEAR_SEPARATOR = '\u001F'
const val DIMENSION_PAIR_SEPARATOR = '\u001F'

fun normalizeMovieKey(
    title: String,
    year: Int?,
): String {
    val normalizedTitle = title.trim().lowercase()
    return if (year != null && year > 0) {
        "$normalizedTitle$MOVIE_KEY_YEAR_SEPARATOR$year"
    } else {
        normalizedTitle
    }
}

fun parseMovieKey(mediaKey: String): Pair<String, Int?> {
    val sepIdx = mediaKey.lastIndexOf(MOVIE_KEY_YEAR_SEPARATOR)
    return if (sepIdx >= 0) {
        val title = mediaKey.substring(0, sepIdx)
        val year = mediaKey.substring(sepIdx + 1).toIntOrNull()?.takeIf { it > 0 }
        title to year
    } else {
        mediaKey to null
    }
}

fun normalizeShowTitle(
    grandparentTitle: String?,
    title: String,
): String = grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: title.trim()

fun normalizeShowKey(
    grandparentTitle: String?,
    title: String,
): String = normalizeShowTitle(grandparentTitle, title).lowercase()

fun normalizeLiveTvChannelTitle(
    grandparentTitle: String?,
    title: String,
): String = grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: title.trim()

fun normalizeLiveTvChannelKey(
    grandparentTitle: String?,
    title: String,
): String = normalizeLiveTvChannelTitle(grandparentTitle, title).lowercase()

fun normalizeTrackKey(
    artist: String?,
    title: String,
): String {
    val normalizedArtist = artist?.trim()?.lowercase().orEmpty()
    val normalizedTitle = title.trim().lowercase()
    return "$normalizedArtist$MOVIE_KEY_YEAR_SEPARATOR$normalizedTitle"
}

fun formatPlatformKey(
    resolvedPlatform: String?,
    playerProduct: String?,
): String =
    resolvedPlatform
        ?: playerProduct?.trim()?.takeIf { it.isNotEmpty() && !it.equals("unknown", ignoreCase = true) }
        ?: "Unknown"

fun formatPlayerPlatformKey(
    clientKey: String,
    resolvedPlatform: String?,
): String {
    val player = clientKey.replace(DIMENSION_PAIR_SEPARATOR, ' ')
    val platform = resolvedPlatform?.replace(DIMENSION_PAIR_SEPARATOR, ' ').orEmpty()
    return "$player$DIMENSION_PAIR_SEPARATOR$platform"
}

fun normalizePlatformKey(
    playerPlatform: String?,
    playerProduct: String?,
    playerName: String? = null,
): String =
    formatPlatformKey(
        resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = playerPlatform,
                product = playerProduct,
                title = playerName,
            ),
        playerProduct = playerProduct,
    )

fun normalizeClientKey(
    playerProduct: String?,
    playerName: String?,
): String =
    playerProduct?.trim()?.takeIf { it.isNotEmpty() }
        ?: playerName?.trim()?.takeIf { it.isNotEmpty() }
        ?: "Unknown"

fun normalizePlayerPlatformKey(
    playerPlatform: String?,
    playerProduct: String?,
    playerName: String? = null,
): String =
    formatPlayerPlatformKey(
        clientKey = normalizeClientKey(playerProduct, playerName),
        resolvedPlatform =
            PlayerPlatformNormalizer.resolvePlatform(
                platform = playerPlatform,
                product = playerProduct,
                title = playerName,
            ),
    )

fun parsePlayerPlatformKey(dimensionKey: String): Pair<String, String?> {
    val sepIdx = dimensionKey.indexOf(DIMENSION_PAIR_SEPARATOR)
    return if (sepIdx >= 0) {
        val player = dimensionKey.substring(0, sepIdx).ifBlank { "Unknown" }
        val platform = dimensionKey.substring(sepIdx + 1).takeIf { it.isNotBlank() }
        player to platform
    } else {
        dimensionKey.ifBlank { "Unknown" } to null
    }
}
