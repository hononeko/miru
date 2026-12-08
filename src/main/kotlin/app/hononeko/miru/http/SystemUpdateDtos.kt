package app.hononeko.miru.http

import app.hononeko.miru.service.ReleaseInfo
import app.hononeko.miru.service.SystemUpdateStatus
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

internal fun ReleaseInfo.toDto(): ReleaseInfoDto =
    ReleaseInfoDto(
        version = version,
        tagName = tagName,
        name = name,
        body = body,
        htmlUrl = htmlUrl,
        publishedAtMs = publishedAtMs,
    )

internal fun SystemUpdateStatus.toResponse(): SystemUpdateStatusResponse =
    SystemUpdateStatusResponse(
        currentVersion = currentVersion,
        updateAvailable = updateAvailable,
        latestRelease = latestRelease?.toDto(),
        checkedAtMs = checkedAtMs,
    )
