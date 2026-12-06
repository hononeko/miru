package app.hononeko.miru.http

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.PlayerPlatformNormalizer
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.service.TautulliActivity
import app.hononeko.miru.service.TautulliActivitySession
import app.hononeko.miru.service.TautulliHistory
import app.hononeko.miru.service.TautulliHistoryRow
import app.hononeko.miru.service.TautulliHomeStat
import app.hononeko.miru.service.TautulliHomeStatRow
import app.hononeko.miru.service.TautulliItemUserStat
import app.hononeko.miru.service.TautulliLibrariesTable
import app.hononeko.miru.service.TautulliLibraryTableRow
import app.hononeko.miru.service.TautulliMediaStat
import app.hononeko.miru.service.TautulliServerInfo
import app.hononeko.miru.service.TautulliUserInfo
import app.hononeko.miru.service.TautulliUserStat
import app.hononeko.miru.service.TautulliWatchTime
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.math.roundToInt

/**
 * The version of Tautulli whose API this follows. Tools compare it with the version they need: Kometa, for example, only
 * filters by library section from 2.12 on.
 */
internal const val TAUTULLI_COMPAT_VERSION = "v2.19.1"

private const val MILLIS_PER_SECOND = 1_000L
private const val PERCENT_SCALE = 100.0
private const val LIVE_TV = "live_tv"
private const val QUARTER = 0.25

internal fun tautulliEnvelope(
    result: String,
    message: String?,
    data: JsonElement,
): JsonObject =
    buildJsonObject {
        put(
            "response",
            buildJsonObject {
                put("result", result)
                put("message", message)
                put("data", data)
            },
        )
    }

internal fun tautulliInfoJson(appVersion: String): JsonObject =
    buildJsonObject {
        put("tautulli_install_type", "miru")
        put("tautulli_version", TAUTULLI_COMPAT_VERSION)
        put("tautulli_branch", "miru")
        put("tautulli_commit", "")
        put("tautulli_platform", "Miru")
        put("tautulli_platform_release", appVersion)
        put("tautulli_platform_version", appVersion)
        put("tautulli_platform_linux_distro", "")
        put("tautulli_platform_device_name", "Miru")
        put("tautulli_python_version", "")
    }

internal fun List<TautulliHomeStat>.toTautulliJson(byDuration: Boolean): JsonArray =
    buildJsonArray {
        for (homeStat in this@toTautulliJson) {
            add(
                buildJsonObject {
                    put("stat_id", homeStat.stat.id)
                    if (!homeStat.stat.popular) {
                        put("stat_type", if (byDuration) "total_duration" else "total_plays")
                    }
                    put("stat_title", homeStat.stat.title)
                    putJsonArray("rows") {
                        homeStat.rows.forEach { row -> add(row.toTautulliJson(popular = homeStat.stat.popular)) }
                    }
                },
            )
        }
    }

private fun TautulliHomeStatRow.toTautulliJson(popular: Boolean): JsonObject =
    when (this) {
        is TautulliMediaStat -> toTautulliJson(popular)
        is TautulliUserStat -> toTautulliJson()
    }

private fun TautulliUserStat.toTautulliJson(): JsonObject =
    buildJsonObject {
        put("title", "")
        put("year", "")
        put("total_plays", plays)
        put("total_duration", durationSec)
        put("users_watched", "")
        put("rating_key", "")
        put("grandparent_rating_key", "")
        put("last_play", lastStartedAtMs / MILLIS_PER_SECOND)
        put("grandparent_thumb", "")
        put("thumb", "")
        put("art", "")
        put("section_id", "")
        put("media_type", "")
        put("content_rating", "")
        put("rating", "")
        putJsonArray("labels") { }
        put("user", user.username)
        put("user_id", tautulliId(user.externalUserId))
        put("friendly_name", user.shownName ?: user.username)
        put("user_thumb", externalThumbUrl(user.thumbUrl))
        put("platform", "")
        put("live", 0)
        put("guid", "")
        put("row_id", "")
    }

private fun TautulliMediaStat.toTautulliJson(popular: Boolean): JsonObject =
    buildJsonObject {
        put("title", title)
        put("year", year)
        put("total_plays", plays)
        if (popular) {
            put("users_watched", users)
        } else {
            put("total_duration", durationSec)
            put("users_watched", "")
        }
        put("rating_key", tautulliId(ratingKey))
        put("grandparent_rating_key", if (mediaType == "movie") JsonPrimitive("") else tautulliId(ratingKey))
        put("last_play", lastStartedAtMs / MILLIS_PER_SECOND)
        put("grandparent_thumb", "")
        put("thumb", thumbPath.orEmpty())
        put("art", "")
        put("section_id", tautulliId(sectionKey))
        put("media_type", mediaType)
        put("content_rating", "")
        put("rating", "")
        putJsonArray("labels") { }
        put("user", "")
        put("friendly_name", "")
        put("platform", "")
        put("live", 0)
        put("guid", "")
        put("row_id", "")
    }

internal fun TautulliHistory.toTautulliJson(
    draw: Int,
    watchedThresholdPercent: Int,
): JsonObject =
    buildJsonObject {
        put("recordsFiltered", filteredCount)
        put("recordsTotal", totalCount)
        put("draw", draw)
        putJsonArray("data") {
            rows.forEach { row -> add(row.toTautulliJson(watchedThresholdPercent)) }
        }
    }

private fun TautulliHistoryRow.toTautulliJson(watchedThresholdPercent: Int): JsonObject {
    val media = play.media
    val isLive = media.mediaType == LIVE_TV
    val startedAtSec = play.startedAtMs / MILLIS_PER_SECOND
    val username = user?.username.orEmpty()
    return buildJsonObject {
        put("reference_id", play.id)
        put("row_id", play.id)
        put("id", play.id)
        put("date", startedAtSec)
        put("started", startedAtSec)
        put("stopped", play.stoppedAtMs / MILLIS_PER_SECOND)
        put("duration", play.watchedDurationSec)
        put("play_duration", play.watchedDurationSec)
        put("paused_counter", play.pausedDurationSec)
        put("user_id", tautulliId(user?.externalUserId))
        put("user", username)
        put("friendly_name", user?.shownName ?: username)
        put("user_thumb", "")
        put("user_is_archived", 0)
        put("library_is_archived", 0)
        put("platform", play.player.playerPlatform.orEmpty())
        put("product", play.player.playerProduct.orEmpty())
        put("player", play.player.playerName.orEmpty())
        put("ip_address", play.player.ipAddress.orEmpty())
        put("live", if (isLive) 1 else 0)
        put("machine_id", play.player.playerMachineId.orEmpty())
        put("location", play.player.location.orEmpty())
        put("secure", JsonNull)
        put("relayed", JsonNull)
        put("media_type", if (isLive) "episode" else media.mediaType)
        put("rating_key", tautulliId(media.ratingKey))
        put("parent_rating_key", "")
        put("grandparent_rating_key", grandparentRatingKey?.let(::tautulliId) ?: JsonPrimitive(""))
        put("full_title", listOfNotNull(media.grandparentTitle, media.title).joinToString(" - "))
        put("title", media.title)
        put("parent_title", media.parentTitle.orEmpty())
        put("grandparent_title", media.grandparentTitle.orEmpty())
        put("original_title", "")
        put("year", media.year)
        put("media_index", media.mediaIndex)
        put("parent_media_index", media.parentIndex)
        put("thumb", media.thumbPath.orEmpty())
        put("originally_available_at", "")
        put("guid", "")
        put("transcode_decision", tautulliTranscodeDecision(play.streamTech.streamDecision))
        put("percent_complete", if (isLive) 100 else play.completionPercent.roundToInt())
        put("watched_status", play.tautulliWatchedStatus(watchedThresholdPercent))
        // Miru keeps a resumed play as one
        put("group_count", 1)
        put("group_ids", play.id)
        put("state", JsonNull)
        put("session_key", JsonNull)
    }
}

internal fun List<TautulliWatchTime>.toWatchTimeJson(): JsonArray =
    buildJsonArray {
        for (window in this@toWatchTimeJson) {
            add(
                buildJsonObject {
                    put("query_days", window.queryDays)
                    put("total_time", window.totalTimeSec)
                    put("total_plays", window.totalPlays)
                },
            )
        }
    }

internal fun List<TautulliItemUserStat>.toUserStatsJson(): JsonArray =
    buildJsonArray {
        for (stat in this@toUserStatsJson) {
            val user = stat.user
            add(
                buildJsonObject {
                    put("friendly_name", user.shownName ?: user.username)
                    put("user_id", tautulliId(user.externalUserId))
                    // A Plex avatar is a plex.tv URL; anything else would not load outside Miru
                    put("user_thumb", externalThumbUrl(user.thumbUrl))
                    put("username", user.username)
                    put("total_plays", stat.totalPlays)
                    put("total_time", stat.totalTimeSec)
                },
            )
        }
    }

/** Tautulli's IDs are numbers, and tools compare them as such. */
internal fun tautulliId(raw: String?): JsonElement =
    when {
        raw.isNullOrBlank() -> JsonNull
        else -> raw.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(raw)
    }

private fun tautulliTranscodeDecision(streamDecision: String): String = tautulliStreamDecision(streamDecision)

private fun tautulliStreamDecision(raw: String?): String =
    when (raw?.trim()?.lowercase()) {
        "direct_play", "directplay", "direct play" -> "direct play"
        "direct_stream", "directstream", "direct stream", "copy" -> "copy"
        "transcode" -> "transcode"
        null, "" -> ""
        else -> raw.trim().lowercase()
    }

private fun externalThumbUrl(thumbUrl: String?): String =
    thumbUrl?.takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty()

/** 1 when watched, else how many quarters of the way to the threshold the play got. */
private fun PlaybackHistoryRecord.tautulliWatchedStatus(watchedThresholdPercent: Int): JsonPrimitive {
    if (isWatched || media.mediaType == LIVE_TV) return JsonPrimitive(1)
    val quarters = (completionPercent / (watchedThresholdPercent * QUARTER)).toInt().coerceIn(0, 3)
    return if (quarters == 0) JsonPrimitive(0) else JsonPrimitive(quarters * QUARTER)
}


internal fun MediaItemDetails.toTautulliMetadata(): JsonObject =
    buildJsonObject {
        put("rating_key", ratingKey)
        put("parent_rating_key", parentRatingKey.orEmpty())
        put("grandparent_rating_key", grandparentRatingKey.orEmpty())
        put("media_type", mediaType.name.lowercase())
        put("title", title)
        put("added_at", addedAtEpochSeconds?.toString().orEmpty())
    }

internal fun List<MediaItemDetails>.toTautulliChildren(): JsonObject =
    buildJsonObject {
        put("children_count", size)
        put("children_list", JsonArray(map { it.toTautulliMetadata() }))
    }

internal fun List<TautulliUserInfo>.toTautulliUsers(): JsonArray =
    buildJsonArray {
        forEachIndexed { index, info ->
            val user = info.user
            add(
                buildJsonObject {
                    put("row_id", index + 1)
                    put("user_id", tautulliId(user.externalUserId))
                    put("username", user.username)
                    put("friendly_name", user.shownName ?: user.username)
                    put("thumb", externalThumbUrl(user.thumbUrl))
                    put("email", user.email.orEmpty())
                    put("is_active", 1)
                    put("is_admin", if (user.isAdmin) 1 else 0)
                    put("is_home_user", 0)
                    put("is_allow_sync", 0)
                    put("is_restricted", 0)
                    put("do_notify", 1)
                    put("keep_history", 1)
                    put("allow_guest", 0)
                    putJsonArray("shared_libraries") {
                        info.sharedLibraries.forEach { add(it) }
                    }
                },
            )
        }
    }

internal fun TautulliActivity.toTautulliActivity(): JsonObject {
    if (filtered) {
        return matchedSession?.toTautulliActivitySession() ?: JsonObject(emptyMap())
    }
    var directPlayCount = 0
    var directStreamCount = 0
    var transcodeCount = 0
    var lanBandwidth = 0
    var wanBandwidth = 0
    val serializedSessions =
        buildJsonArray {
            for (item in sessions) {
                when (tautulliStreamDecision(item.session.streamTech.streamDecision)) {
                    "direct play" -> directPlayCount++
                    "copy" -> directStreamCount++
                    "transcode" -> transcodeCount++
                }
                val bandwidth = sessionBandwidthKbps(item)
                if (normalizedSessionLocation(item) == "lan") {
                    lanBandwidth += bandwidth
                } else {
                    wanBandwidth += bandwidth
                }
                add(item.toTautulliActivitySession())
            }
        }
    return buildJsonObject {
        put("stream_count", sessions.size)
        put("stream_count_direct_play", directPlayCount)
        put("stream_count_direct_stream", directStreamCount)
        put("stream_count_transcode", transcodeCount)
        put("total_bandwidth", lanBandwidth + wanBandwidth)
        put("lan_bandwidth", lanBandwidth)
        put("wan_bandwidth", wanBandwidth)
        put("sessions", serializedSessions)
    }
}

private fun TautulliActivitySession.toTautulliActivitySession(): JsonObject {
    val media = session.media
    val tech = session.streamTech
    val isLive = media.mediaType == LIVE_TV
    val username = user?.username.orEmpty()
    val transcodeDecision = tautulliStreamDecision(tech.streamDecision)
    val videoDecision = resolveTrackDecision(tech.videoDecision, transcodeDecision, isAudioOnly = media.mediaType == "track")
    val audioDecision = resolveTrackDecision(tech.audioDecision, transcodeDecision, isAudioOnly = false)
    val hwTranscode = tech.hwTranscode || liveTech?.isHwTranscode == true
    val throttled = liveTech?.transcodeSpeed?.let { it < 1.0 } == true
    val location = normalizedSessionLocation(this)
    val bandwidth = sessionBandwidthKbps(this)
    val progressPercent =
        if (media.durationMs > 0L) {
            ((session.viewOffsetMs.toDouble() / media.durationMs.toDouble()) * PERCENT_SCALE).roundToInt().coerceIn(0, 100)
        } else {
            0
        }
    val container = (liveTech?.container ?: tech.container).orEmpty()
    val streamContainer = (liveTech?.transcodeContainer ?: tech.transcodeContainer ?: container.ifEmpty { null }).orEmpty()
    return buildJsonObject {
        put("session_key", session.sessionKey)
        put("session_id", session.sessionId.orEmpty())
        put("user_id", tautulliId(user?.externalUserId))
        put("username", username)
        put("user", username)
        put("friendly_name", user?.shownName ?: username)
        put("user_thumb", externalThumbUrl(user?.thumbUrl))
        put("state", session.state.trim().lowercase().ifEmpty { "playing" })
        put("duration", media.durationMs)
        put("view_offset", session.viewOffsetMs)
        put("progress_percent", progressPercent)
        put("media_type", if (isLive) "episode" else media.mediaType)
        put("rating_key", tautulliId(media.ratingKey))
        put("parent_rating_key", "")
        put("grandparent_rating_key", grandparentRatingKey?.let(::tautulliId) ?: JsonPrimitive(""))
        put("title", media.title)
        put("parent_title", media.parentTitle.orEmpty())
        put("grandparent_title", media.grandparentTitle.orEmpty())
        put("full_title", listOfNotNull(media.grandparentTitle?.takeIf(String::isNotBlank), media.title).joinToString(" - "))
        put("year", media.year?.let(::JsonPrimitive) ?: JsonPrimitive(""))
        put("media_index", media.mediaIndex?.let(::JsonPrimitive) ?: JsonPrimitive(""))
        put("parent_media_index", media.parentIndex?.let(::JsonPrimitive) ?: JsonPrimitive(""))
        put("section_id", tautulliId(media.librarySectionKey))
        put("library_name", libraryName.orEmpty())
        put("thumb", media.thumbPath.orEmpty())
        put("live", if (isLive) 1 else 0)
        put("transcode_decision", transcodeDecision)
        put("video_decision", videoDecision)
        put("audio_decision", audioDecision)
        put("stream_video_decision", videoDecision)
        put("stream_audio_decision", audioDecision)
        put("video_resolution", tech.videoResolution.orEmpty())
        put(
            "stream_video_resolution",
            (liveTech?.transcodeVideoResolution ?: tech.transcodeVideoResolution ?: tech.videoResolution).orEmpty(),
        )
        put("video_codec", tech.videoCodec.orEmpty())
        put("audio_codec", tech.audioCodec.orEmpty())
        put("stream_video_codec", (liveTech?.transcodeVideoCodec ?: tech.transcodeVideoCodec ?: tech.videoCodec).orEmpty())
        put("stream_audio_codec", (liveTech?.transcodeAudioCodec ?: tech.transcodeAudioCodec ?: tech.audioCodec).orEmpty())
        put("container", container)
        put("stream_container", streamContainer)
        put("transcode_progress", liveTech?.transcodeProgress?.roundToInt() ?: 0)
        put("transcode_speed", liveTech?.transcodeSpeed ?: 0.0)
        put("transcode_throttled", if (throttled) 1 else 0)
        put("transcode_hw_decoding", if (hwTranscode) 1 else 0)
        put("transcode_hw_encoding", if (hwTranscode) 1 else 0)
        put("bandwidth", bandwidth)
        put("location", location)
        put("local", if (location == "lan") "1" else "0")
        put("ip_address", session.player.ipAddress.orEmpty())
        put(
            "platform",
            PlayerPlatformNormalizer
                .resolvePlatform(
                    platform = session.player.playerPlatform,
                    product = session.player.playerProduct,
                    title = session.player.playerName,
                ).orEmpty(),
        )
        put("product", session.player.playerProduct.orEmpty())
        put("player", session.player.playerName.orEmpty())
        put("machine_id", session.player.playerMachineId.orEmpty())
    }
}

private fun resolveTrackDecision(
    trackDecision: String?,
    overallDecision: String,
    isAudioOnly: Boolean,
): String {
    val mapped = tautulliStreamDecision(trackDecision)
    if (mapped.isNotEmpty()) return mapped
    if (isAudioOnly) return ""
    return if (overallDecision == "direct play") "direct play" else ""
}

private fun sessionBandwidthKbps(item: TautulliActivitySession): Int =
    (item.liveTech?.bitrateKbps ?: item.session.streamTech.bandwidthKbps ?: 0).coerceAtLeast(0)

private fun normalizedSessionLocation(item: TautulliActivitySession): String =
    when (item.session.player.location?.trim()?.lowercase()) {
        "lan" -> "lan"
        else -> "wan"
    }

internal fun TautulliServerInfo.toTautulliServerInfo(): JsonObject =
    buildJsonObject {
        put("pms_identifier", identifier)
        put("pms_name", name)
        put("pms_platform", platform)
        put("pms_version", version)
        put("pms_ip", ip)
        put("pms_port", port)
        put("pms_ssl", if (ssl) 1 else 0)
        put("pms_url", url)
        put("pms_url_manual", 0)
        put("pms_is_remote", 0)
        put("pms_plexpass", 0)
    }

internal fun List<LibrarySectionRecord>.toTautulliLibraries(): JsonArray =
    buildJsonArray {
        for (section in this@toTautulliLibraries) {
            add(
                buildJsonObject {
                    put("section_id", tautulliId(section.sectionKey))
                    put("section_name", section.title)
                    put("section_type", section.sectionType)
                    put("count", section.itemCount)
                    put("parent_count", section.childCount)
                    put("child_count", section.leafCount)
                    put("is_active", 1)
                    put("thumb", "")
                    put("art", "")
                    put("agent", "")
                },
            )
        }
    }

internal fun List<LibrarySectionRecord>.toTautulliLibraryNames(): JsonArray =
    buildJsonArray {
        for (section in this@toTautulliLibraryNames) {
            add(
                buildJsonObject {
                    put("section_id", tautulliId(section.sectionKey))
                    put("section_name", section.title)
                    put("section_type", section.sectionType)
                    put("agent", "")
                    put("is_archived", 0)
                },
            )
        }
    }

internal fun TautulliLibrariesTable.toTautulliLibrariesTable(draw: Int): JsonObject =
    buildJsonObject {
        put("draw", draw)
        put("recordsTotal", totalCount)
        put("recordsFiltered", filteredCount)
        putJsonArray("data") {
            rows.forEach { row -> add(row.toTautulliJson()) }
        }
    }

private fun TautulliLibraryTableRow.toTautulliJson(): JsonObject =
    buildJsonObject {
        put("row_id", rowId)
        put("server_id", section.serverId)
        put("section_id", tautulliId(section.sectionKey))
        put("section_name", section.title)
        put("section_type", section.sectionType)
        put("count", section.itemCount)
        put("parent_count", section.childCount)
        put("child_count", section.leafCount)
        put("plays", plays)
        put("duration", durationSec)
        put("last_accessed", lastStartedAtMs?.let { JsonPrimitive(it / MILLIS_PER_SECOND) } ?: JsonNull)
        put("last_played", lastPlayedTitle)
        put("rating_key", lastRatingKey?.let(::tautulliId) ?: JsonPrimitive(""))
        put("media_type", lastMediaType?.let { if (it == LIVE_TV) "episode" else it }.orEmpty())
        put("is_active", 1)
        put("is_archived", 0)
        put("keep_history", 1)
    }
