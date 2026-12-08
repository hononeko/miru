package app.hononeko.miru.http

import app.hononeko.miru.domain.buildDirectMediaArtworkUrl as domainBuildDirectMediaArtworkUrl
import app.hononeko.miru.domain.buildMediaArtworkUrl as domainBuildMediaArtworkUrl
import app.hononeko.miru.domain.buildThumbUrl as domainBuildThumbUrl
import app.hononeko.miru.domain.normalizedDisplayName as domainNormalizedDisplayName
import app.hononeko.miru.domain.shortArtworkVersionHash as domainShortArtworkVersionHash

internal fun buildDirectMediaArtworkUrl(
    ratingKey: String,
    kind: String,
    serverId: String? = null,
    version: String? = null,
): String = domainBuildDirectMediaArtworkUrl(ratingKey = ratingKey, kind = kind, serverId = serverId, version = version)

internal fun buildMediaArtworkUrl(
    ratingKey: String,
    artworkPath: String?,
    kind: String,
    serverId: String? = null,
): String? = domainBuildMediaArtworkUrl(ratingKey = ratingKey, artworkPath = artworkPath, kind = kind, serverId = serverId)

internal fun buildThumbUrl(
    ratingKey: String,
    thumbPath: String?,
    serverId: String? = null,
): String? = domainBuildThumbUrl(ratingKey = ratingKey, thumbPath = thumbPath, serverId = serverId)

internal fun shortArtworkVersionHash(rawRevision: String): String = domainShortArtworkVersionHash(rawRevision)

internal fun String?.normalizedDisplayName(): String? = domainNormalizedDisplayName()
