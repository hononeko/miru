package app.hononeko.miru.domain

private const val MIN_4K_HEIGHT = 2160

/**
 * Returns true when a normalized video resolution label represents 4K / UHD / 2160p or higher.
 */
fun is4kResolution(videoResolution: String?): Boolean {
    val norm = videoResolution?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    if (norm == "4k" || norm == "uhd" || norm == "8k") {
        return true
    }
    val numeric = norm.removeSuffix("p").removeSuffix("i").toIntOrNull()
    return numeric != null && numeric >= MIN_4K_HEIGHT
}
