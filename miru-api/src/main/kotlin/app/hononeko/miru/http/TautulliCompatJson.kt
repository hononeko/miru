package app.hononeko.miru.http

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.domain.PlayerPlatformNormalizer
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

internal fun StreamingJsonWriter.writeTautulliEnvelope(
    result: String,
    message: String?,
    writeData: StreamingJsonWriter.() -> Unit,
) {
    obj {
        field("response") {
            obj {
                field("result", result)
                field("message", message)
                field("data", writeData)
            }
        }
    }
}

internal fun StreamingJsonWriter.writeTautulliInfo(appVersion: String) {
    obj {
        field("tautulli_install_type", "miru")
        field("tautulli_version", TAUTULLI_COMPAT_VERSION)
        field("tautulli_branch", "miru")
        field("tautulli_commit", "")
        field("tautulli_platform", "Miru")
        field("tautulli_platform_release", appVersion)
        field("tautulli_platform_version", appVersion)
        field("tautulli_platform_linux_distro", "")
        field("tautulli_platform_device_name", "Miru")
        field("tautulli_python_version", "")
    }
}

internal fun StreamingJsonWriter.writeTautulliHomeStats(
    stats: List<TautulliHomeStat>,
    byDuration: Boolean,
) {
    arr {
        for (homeStat in stats) {
            obj {
                field("stat_id", homeStat.stat.id)
                if (!homeStat.stat.popular) {
                    field("stat_type", if (byDuration) "total_duration" else "total_plays")
                }
                field("stat_title", homeStat.stat.title)
                field("rows") {
                    arr {
                        for (row in homeStat.rows) {
                            writeTautulliHomeStatRow(row, popular = homeStat.stat.popular)
                        }
                    }
                }
            }
        }
    }
}

private fun StreamingJsonWriter.writeTautulliHomeStatRow(
    row: TautulliHomeStatRow,
    popular: Boolean,
) {
    when (row) {
        is TautulliMediaStat -> writeTautulliMediaStat(row, popular)
        is TautulliUserStat -> writeTautulliUserStat(row)
    }
}

private fun StreamingJsonWriter.writeTautulliUserStat(stat: TautulliUserStat) {
    obj {
        field("title", "")
        field("year", "")
        field("total_plays", stat.plays)
        field("total_duration", stat.durationSec)
        field("users_watched", "")
        field("rating_key", "")
        field("grandparent_rating_key", "")
        field("last_play", stat.lastStartedAtMs / MILLIS_PER_SECOND)
        field("grandparent_thumb", "")
        field("thumb", "")
        field("art", "")
        field("section_id", "")
        field("media_type", "")
        field("content_rating", "")
        field("rating", "")
        field("labels") { arr { } }
        field("user", stat.user.username)
        field("user_id") { writeTautulliId(stat.user.externalUserId) }
        field("friendly_name", stat.user.shownName ?: stat.user.username)
        field("user_thumb", externalThumbUrl(stat.user.thumbUrl))
        field("platform", "")
        field("live", 0)
        field("guid", "")
        field("row_id", "")
    }
}

private fun StreamingJsonWriter.writeTautulliMediaStat(
    stat: TautulliMediaStat,
    popular: Boolean,
) {
    obj {
        field("title", stat.title)
        field("year", stat.year)
        field("total_plays", stat.plays)
        if (popular) {
            field("users_watched", stat.users)
        } else {
            field("total_duration", stat.durationSec)
            field("users_watched", "")
        }
        field("rating_key") { writeTautulliId(stat.ratingKey) }
        field("grandparent_rating_key") {
            if (stat.mediaType == "movie") value("") else writeTautulliId(stat.ratingKey)
        }
        field("last_play", stat.lastStartedAtMs / MILLIS_PER_SECOND)
        field("grandparent_thumb", "")
        field("thumb", stat.thumbPath.orEmpty())
        field("art", "")
        field("section_id") { writeTautulliId(stat.sectionKey) }
        field("media_type", stat.mediaType)
        field("content_rating", "")
        field("rating", "")
        field("labels") { arr { } }
        field("user", "")
        field("friendly_name", "")
        field("platform", "")
        field("live", 0)
        field("guid", "")
        field("row_id", "")
    }
}

internal fun StreamingJsonWriter.writeTautulliHistory(
    history: TautulliHistory,
    draw: Int,
    watchedThresholdPercent: Int,
) {
    obj {
        field("recordsFiltered", history.filteredCount)
        field("recordsTotal", history.totalCount)
        field("draw", draw)
        field("data") {
            arr {
                for (row in history.rows) {
                    writeTautulliHistoryRow(row, watchedThresholdPercent)
                }
            }
        }
    }
}

private fun StreamingJsonWriter.writeTautulliHistoryRow(
    row: TautulliHistoryRow,
    watchedThresholdPercent: Int,
) {
    val play = row.play
    val media = play.media
    val isLive = media.mediaType == LIVE_TV
    val startedAtSec = play.startedAtMs / MILLIS_PER_SECOND
    val username = row.user?.username.orEmpty()
    val fullTitle =
        if (media.grandparentTitle != null) "${media.grandparentTitle} - ${media.title}" else media.title
    obj {
        field("reference_id", play.id)
        field("row_id", play.id)
        field("id", play.id)
        field("date", startedAtSec)
        field("started", startedAtSec)
        field("stopped", play.stoppedAtMs / MILLIS_PER_SECOND)
        field("duration", play.watchedDurationSec)
        field("play_duration", play.watchedDurationSec)
        field("paused_counter", play.pausedDurationSec)
        field("user_id") { writeTautulliId(row.user?.externalUserId) }
        field("user", username)
        field("friendly_name", row.user?.shownName ?: username)
        field("user_thumb", "")
        field("user_is_archived", 0)
        field("library_is_archived", 0)
        field("platform", play.player.playerPlatform.orEmpty())
        field("product", play.player.playerProduct.orEmpty())
        field("player", play.player.playerName.orEmpty())
        field("ip_address", play.player.ipAddress.orEmpty())
        field("live", if (isLive) 1 else 0)
        field("machine_id", play.player.playerMachineId.orEmpty())
        field("location", play.player.location.orEmpty())
        fieldNull("secure")
        fieldNull("relayed")
        field("media_type", if (isLive) "episode" else media.mediaType)
        field("rating_key") { writeTautulliId(media.ratingKey) }
        field("parent_rating_key", "")
        field("grandparent_rating_key") {
            val gpKey = row.grandparentRatingKey
            if (gpKey != null) writeTautulliId(gpKey) else value("")
        }
        field("full_title", fullTitle)
        field("title", media.title)
        field("parent_title", media.parentTitle.orEmpty())
        field("grandparent_title", media.grandparentTitle.orEmpty())
        field("original_title", "")
        field("year", media.year)
        field("media_index", media.mediaIndex)
        field("parent_media_index", media.parentIndex)
        field("thumb", media.thumbPath.orEmpty())
        field("originally_available_at", "")
        field("guid", "")
        field("transcode_decision", tautulliTranscodeDecision(play.streamTech.streamDecision))
        field("percent_complete", if (isLive) 100 else play.completionPercent.roundToInt())
        field("watched_status") { writeTautulliWatchedStatus(play, watchedThresholdPercent) }
        // Miru keeps a resumed play as one
        field("group_count", 1)
        field("group_ids", play.id)
        fieldNull("state")
        fieldNull("session_key")
    }
}

internal fun StreamingJsonWriter.writeWatchTimeStats(windows: List<TautulliWatchTime>) {
    arr {
        for (window in windows) {
            obj {
                field("query_days", window.queryDays)
                field("total_time", window.totalTimeSec)
                field("total_plays", window.totalPlays)
            }
        }
    }
}

internal fun StreamingJsonWriter.writeItemUserStats(stats: List<TautulliItemUserStat>) {
    arr {
        for (stat in stats) {
            val user = stat.user
            obj {
                field("friendly_name", user.shownName ?: user.username)
                field("user_id") { writeTautulliId(user.externalUserId) }
                // A Plex avatar is a plex.tv URL; anything else would not load outside Miru
                field("user_thumb", externalThumbUrl(user.thumbUrl))
                field("username", user.username)
                field("total_plays", stat.totalPlays)
                field("total_time", stat.totalTimeSec)
            }
        }
    }
}

/** Tautulli's IDs are numbers, and tools compare them as such. */
internal fun StreamingJsonWriter.writeTautulliId(raw: String?) {
    if (raw.isNullOrBlank()) {
        valueNull()
    } else {
        val asLong = raw.toLongOrNull()
        if (asLong != null) value(asLong) else value(raw)
    }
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
private fun StreamingJsonWriter.writeTautulliWatchedStatus(
    play: PlaybackHistoryRecord,
    watchedThresholdPercent: Int,
) {
    if (play.isWatched || play.media.mediaType == LIVE_TV) {
        value(1)
        return
    }
    val quarters = (play.completionPercent / (watchedThresholdPercent * QUARTER)).toInt().coerceIn(0, 3)
    if (quarters == 0) value(0) else value(quarters * QUARTER)
}

internal fun StreamingJsonWriter.writeTautulliMetadata(item: MediaItemDetails) {
    obj {
        field("rating_key", item.ratingKey)
        field("parent_rating_key", item.parentRatingKey.orEmpty())
        field("grandparent_rating_key", item.grandparentRatingKey.orEmpty())
        field("media_type", item.mediaType.name.lowercase())
        field("title", item.title)
        field("added_at", item.addedAtEpochSeconds?.toString().orEmpty())
    }
}

internal fun StreamingJsonWriter.writeTautulliChildren(items: List<MediaItemDetails>) {
    obj {
        field("children_count", items.size)
        field("children_list") {
            arr {
                for (item in items) {
                    writeTautulliMetadata(item)
                }
            }
        }
    }
}

internal fun StreamingJsonWriter.writeTautulliUsers(users: List<TautulliUserInfo>) {
    arr {
        users.forEachIndexed { index, info ->
            val user = info.user
            obj {
                field("row_id", index + 1)
                field("user_id") { writeTautulliId(user.externalUserId) }
                field("username", user.username)
                field("friendly_name", user.shownName ?: user.username)
                field("thumb", externalThumbUrl(user.thumbUrl))
                field("email", user.email.orEmpty())
                field("is_active", 1)
                field("is_admin", if (user.isAdmin) 1 else 0)
                field("is_home_user", 0)
                field("is_allow_sync", 0)
                field("is_restricted", 0)
                field("do_notify", if (user.trackingIgnored) 0 else 1)
                field("keep_history", if (user.trackingIgnored) 0 else 1)
                field("allow_guest", 0)
                field("shared_libraries") {
                    arr {
                        for (section in info.sharedLibraries) {
                            value(section)
                        }
                    }
                }
            }
        }
    }
}

internal fun StreamingJsonWriter.writeTautulliActivity(activity: TautulliActivity) {
    if (activity.filtered) {
        val matched = activity.matchedSession
        if (matched != null) {
            writeTautulliActivitySession(matched)
        } else {
            obj { }
        }
        return
    }
    var directPlayCount = 0
    var directStreamCount = 0
    var transcodeCount = 0
    var lanBandwidth = 0
    var wanBandwidth = 0
    for (item in activity.sessions) {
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
    }
    obj {
        field("stream_count", activity.sessions.size)
        field("stream_count_direct_play", directPlayCount)
        field("stream_count_direct_stream", directStreamCount)
        field("stream_count_transcode", transcodeCount)
        field("total_bandwidth", lanBandwidth + wanBandwidth)
        field("lan_bandwidth", lanBandwidth)
        field("wan_bandwidth", wanBandwidth)
        field("sessions") {
            arr {
                for (item in activity.sessions) {
                    writeTautulliActivitySession(item)
                }
            }
        }
    }
}

private fun StreamingJsonWriter.writeTautulliActivitySession(item: TautulliActivitySession) {
    val session = item.session
    val media = session.media
    val tech = session.streamTech
    val isLive = media.mediaType == LIVE_TV
    val username = item.user?.username.orEmpty()
    val transcodeDecision = tautulliStreamDecision(tech.streamDecision)
    val videoDecision = resolveTrackDecision(tech.videoDecision, transcodeDecision, isAudioOnly = media.mediaType == "track")
    val audioDecision = resolveTrackDecision(tech.audioDecision, transcodeDecision, isAudioOnly = false)
    val hwTranscode = tech.hwTranscode || item.liveTech?.isHwTranscode == true
    val throttled = item.liveTech?.transcodeSpeed?.let { it < 1.0 } == true
    val location = normalizedSessionLocation(item)
    val bandwidth = sessionBandwidthKbps(item)
    val progressPercent =
        if (media.durationMs > 0L) {
            ((session.viewOffsetMs.toDouble() / media.durationMs.toDouble()) * PERCENT_SCALE).roundToInt().coerceIn(0, 100)
        } else {
            0
        }
    val container = (item.liveTech?.container ?: tech.container).orEmpty()
    val streamContainer = (item.liveTech?.transcodeContainer ?: tech.transcodeContainer ?: container.ifEmpty { null }).orEmpty()
    val fullTitle =
        media.grandparentTitle?.takeIf(String::isNotBlank)?.let { "$it - ${media.title}" } ?: media.title
    obj {
        field("session_key", session.sessionKey)
        field("session_id", session.sessionId.orEmpty())
        field("user_id") { writeTautulliId(item.user?.externalUserId) }
        field("username", username)
        field("user", username)
        field("friendly_name", item.user?.shownName ?: username)
        field("user_thumb", externalThumbUrl(item.user?.thumbUrl))
        field("state", session.state.trim().lowercase().ifEmpty { "playing" })
        field("duration", media.durationMs)
        field("view_offset", session.viewOffsetMs)
        field("progress_percent", progressPercent)
        field("media_type", if (isLive) "episode" else media.mediaType)
        field("rating_key") { writeTautulliId(media.ratingKey) }
        field("parent_rating_key", "")
        field("grandparent_rating_key") {
            val gpKey = item.grandparentRatingKey
            if (gpKey != null) writeTautulliId(gpKey) else value("")
        }
        field("title", media.title)
        field("parent_title", media.parentTitle.orEmpty())
        field("grandparent_title", media.grandparentTitle.orEmpty())
        field("full_title", fullTitle)
        field("year") {
            val yr = media.year
            if (yr != null) value(yr) else value("")
        }
        field("media_index") {
            val idx = media.mediaIndex
            if (idx != null) value(idx) else value("")
        }
        field("parent_media_index") {
            val pIdx = media.parentIndex
            if (pIdx != null) value(pIdx) else value("")
        }
        field("section_id") { writeTautulliId(media.librarySectionKey) }
        field("library_name", item.libraryName.orEmpty())
        field("thumb", media.thumbPath.orEmpty())
        field("live", if (isLive) 1 else 0)
        field("transcode_decision", transcodeDecision)
        field("video_decision", videoDecision)
        field("audio_decision", audioDecision)
        field("stream_video_decision", videoDecision)
        field("stream_audio_decision", audioDecision)
        field("video_resolution", tech.videoResolution.orEmpty())
        field(
            "stream_video_resolution",
            (item.liveTech?.transcodeVideoResolution ?: tech.transcodeVideoResolution ?: tech.videoResolution).orEmpty(),
        )
        field("video_codec", tech.videoCodec.orEmpty())
        field("audio_codec", tech.audioCodec.orEmpty())
        field("stream_video_codec", (item.liveTech?.transcodeVideoCodec ?: tech.transcodeVideoCodec ?: tech.videoCodec).orEmpty())
        field("stream_audio_codec", (item.liveTech?.transcodeAudioCodec ?: tech.transcodeAudioCodec ?: tech.audioCodec).orEmpty())
        field("container", container)
        field("stream_container", streamContainer)
        field("transcode_progress", item.liveTech?.transcodeProgress?.roundToInt() ?: 0)
        field("transcode_speed", item.liveTech?.transcodeSpeed ?: 0.0)
        field("transcode_throttled", if (throttled) 1 else 0)
        field("transcode_hw_decoding", if (hwTranscode) 1 else 0)
        field("transcode_hw_encoding", if (hwTranscode) 1 else 0)
        field("bandwidth", bandwidth)
        field("location", location)
        field("local", if (location == "lan") "1" else "0")
        field("ip_address", session.player.ipAddress.orEmpty())
        field(
            "platform",
            PlayerPlatformNormalizer
                .resolvePlatform(
                    platform = session.player.playerPlatform,
                    product = session.player.playerProduct,
                    title = session.player.playerName,
                ).orEmpty(),
        )
        field("product", session.player.playerProduct.orEmpty())
        field("player", session.player.playerName.orEmpty())
        field("machine_id", session.player.playerMachineId.orEmpty())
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

internal fun StreamingJsonWriter.writeTautulliServerInfo(info: TautulliServerInfo) {
    obj {
        field("pms_identifier", info.identifier)
        field("pms_name", info.name)
        field("pms_platform", info.platform)
        field("pms_version", info.version)
        field("pms_ip", info.ip)
        field("pms_port", info.port)
        field("pms_ssl", if (info.ssl) 1 else 0)
        field("pms_url", info.url)
        field("pms_url_manual", 0)
        field("pms_is_remote", 0)
        field("pms_plexpass", 0)
    }
}

internal fun StreamingJsonWriter.writeTautulliLibraries(sections: List<LibrarySectionRecord>) {
    arr {
        for (section in sections) {
            obj {
                field("section_id") { writeTautulliId(section.sectionKey) }
                field("section_name", section.title)
                field("section_type", section.sectionType)
                field("count", section.itemCount)
                field("parent_count", section.childCount)
                field("child_count", section.leafCount)
                field("is_active", 1)
                field("thumb", "")
                field("art", "")
                field("agent", "")
            }
        }
    }
}

internal fun StreamingJsonWriter.writeTautulliLibraryNames(sections: List<LibrarySectionRecord>) {
    arr {
        for (section in sections) {
            obj {
                field("section_id") { writeTautulliId(section.sectionKey) }
                field("section_name", section.title)
                field("section_type", section.sectionType)
                field("agent", "")
                field("is_archived", 0)
            }
        }
    }
}

internal fun StreamingJsonWriter.writeTautulliLibrariesTable(
    table: TautulliLibrariesTable,
    draw: Int,
) {
    obj {
        field("draw", draw)
        field("recordsTotal", table.totalCount)
        field("recordsFiltered", table.filteredCount)
        field("data") {
            arr {
                for (row in table.rows) {
                    writeTautulliLibraryTableRow(row)
                }
            }
        }
    }
}

private fun StreamingJsonWriter.writeTautulliLibraryTableRow(row: TautulliLibraryTableRow) {
    obj {
        field("row_id", row.rowId)
        field("server_id", row.section.serverId)
        field("section_id") { writeTautulliId(row.section.sectionKey) }
        field("section_name", row.section.title)
        field("section_type", row.section.sectionType)
        field("count", row.section.itemCount)
        field("parent_count", row.section.childCount)
        field("child_count", row.section.leafCount)
        field("plays", row.plays)
        field("duration", row.durationSec)
        field("last_accessed", row.lastStartedAtMs?.let { it / MILLIS_PER_SECOND })
        field("last_played", row.lastPlayedTitle)
        field("rating_key") {
            val rk = row.lastRatingKey
            if (rk != null) writeTautulliId(rk) else value("")
        }
        field("media_type", row.lastMediaType?.let { if (it == LIVE_TV) "episode" else it }.orEmpty())
        field("is_active", 1)
        field("is_archived", 0)
        field("keep_history", 1)
    }
}
