package app.hononeko.miru.http

import kotlinx.serialization.Serializable

@Serializable
data class ReleaseInfoDto(
    val version: String,
    val tagName: String,
    val name: String,
    val body: String,
    val htmlUrl: String,
    val publishedAtMs: Long? = null,
)

@Serializable
data class SystemUpdateStatusResponse(
    val currentVersion: String,
    val updateAvailable: Boolean,
    val latestRelease: ReleaseInfoDto? = null,
    val checkedAtMs: Long? = null,
)
