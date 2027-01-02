package app.hononeko.miru.persistence.table

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object MediaServersTable : Table("media_servers") {
    val id = text("id")
    val slug = text("slug").uniqueIndex()
    val name = text("name")
    val serverType = text("server_type")
    val machineId = text("machine_id").uniqueIndex()
    val baseUrl = text("base_url")
    val externalUrl = text("external_url").nullable()
    val encryptedToken = text("encrypted_token").nullable()
    val clientIdentifier = text("client_identifier").nullable()
    val pollIntervalSeconds = integer("poll_interval_seconds").nullable()
    val websocketEnabled = bool("websocket_enabled").nullable()
    val allowSelfLinking = bool("allow_self_linking").default(false)
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object UsersTable : Table("users") {
    val id = text("id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val externalUserId = text("external_user_id")
    val username = text("username")
    val displayName = text("display_name").nullable()
    val email = text("email").nullable()
    val thumbUrl = text("thumb_url").nullable()
    val isAdmin = bool("is_admin").default(false)
    val lastSeenAtMs = long("last_seen_at_ms").nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")
    val deactivatedAtMs = long("deactivated_at_ms").nullable()
    val alias = text("alias").nullable()
    val trackingIgnored = bool("tracking_ignored").default(false)

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(serverId, externalUserId)
    }
}

object ActiveSessionsTable : Table("active_sessions") {
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val sessionKey = text("session_key")
    val ratingKey = text("rating_key")
    val sessionId = text("session_id").nullable()
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaType = text("media_type")
    val title = text("title")
    val parentTitle = text("parent_title").nullable()
    val grandparentTitle = text("grandparent_title").nullable()
    val parentIndex = integer("parent_index").nullable()
    val mediaIndex = integer("media_index").nullable()
    val year = integer("year").nullable()
    val thumbPath = text("thumb_path").nullable()
    val librarySectionKey = text("library_section_key").nullable()
    val durationMs = long("duration_ms")
    val initialViewOffsetMs = long("initial_view_offset_ms").nullable()
    val viewOffsetMs = long("view_offset_ms")
    val state = text("state")
    val streamDecision = text("stream_decision")
    val videoDecision = text("video_decision").nullable()
    val audioDecision = text("audio_decision").nullable()
    val hwTranscode = bool("hw_transcode").default(false)
    val videoCodec = text("video_codec").nullable()
    val audioCodec = text("audio_codec").nullable()
    val videoResolution = text("video_resolution").nullable()
    val bandwidthKbps = integer("bandwidth_kbps").nullable()
    val transcodeVideoCodec = text("transcode_video_codec").nullable()
    val transcodeAudioCodec = text("transcode_audio_codec").nullable()
    val container = text("container").nullable()
    val transcodeContainer = text("transcode_container").nullable()
    val subtitleDecision = text("subtitle_decision").nullable()
    val subtitleCodec = text("subtitle_codec").nullable()
    val transcodeVideoResolution = text("transcode_video_resolution").nullable()
    val audioChannels = integer("audio_channels").nullable()
    val transcodeAudioChannels = integer("transcode_audio_channels").nullable()
    val hdrToneMapped = bool("hdr_tone_mapped").default(false)
    val serverTranscodeReasons = text("server_transcode_reasons").nullable()
    val playerName = text("player_name").nullable()
    val playerPlatform = text("player_platform").nullable()
    val playerProduct = text("player_product").nullable()
    val playerMachineId = text("player_machine_id").nullable()
    val ipAddress = text("ip_address").nullable()
    val location = text("location").nullable()
    val startedAtMs = long("started_at_ms")
    val lastSeenAtMs = long("last_seen_at_ms")
    val pausedDurationSec = integer("paused_duration_sec").default(0)
    val pausedAtMs = long("paused_at_ms").nullable()
    val missedPolls = integer("missed_polls").default(0)
    val providerGuid = text("provider_guid").nullable()
    val grandparentProviderGuid = text("grandparent_provider_guid").nullable()

    override val primaryKey = PrimaryKey(serverId, sessionKey, ratingKey)
}

object HistoryDeviceDimTable : Table("history_device_dim") {
    val id = integer("id").autoIncrement()
    val fingerprint = text("fingerprint").uniqueIndex()
    val playerName = text("player_name").nullable()
    val playerProduct = text("player_product").nullable()
    val playerPlatform = text("player_platform").nullable()
    val normalizedPlatform = text("normalized_platform")
    val playerMachineId = text("player_machine_id").nullable()

    override val primaryKey = PrimaryKey(id)
}

object HistoryStreamProfileDimTable : Table("history_stream_profile_dim") {
    val id = integer("id").autoIncrement()
    val fingerprint = text("fingerprint").uniqueIndex()
    val mediaType = text("media_type")
    val streamDecision = text("stream_decision")
    val videoDecision = text("video_decision").nullable()
    val audioDecision = text("audio_decision").nullable()
    val hwTranscode = bool("hw_transcode").default(false)
    val videoCodec = text("video_codec").nullable()
    val audioCodec = text("audio_codec").nullable()
    val videoResolution = text("video_resolution").nullable()
    val transcodeVideoCodec = text("transcode_video_codec").nullable()
    val transcodeAudioCodec = text("transcode_audio_codec").nullable()
    val transcodeVideoResolution = text("transcode_video_resolution").nullable()
    val container = text("container").nullable()
    val transcodeContainer = text("transcode_container").nullable()
    val subtitleDecision = text("subtitle_decision").nullable()
    val subtitleCodec = text("subtitle_codec").nullable()
    val audioChannels = integer("audio_channels").nullable()
    val transcodeAudioChannels = integer("transcode_audio_channels").nullable()
    val hdrToneMapped = bool("hdr_tone_mapped").default(false)
    val serverTranscodeReasons = text("server_transcode_reasons").nullable()
    val primaryTranscodeCause = text("primary_transcode_cause").nullable()
    val transcodeCauses = text("transcode_causes").nullable()

    override val primaryKey = PrimaryKey(id)
}

object HistoryStreamProfileCausesTable : Table("history_stream_profile_causes") {
    val profileId = integer("profile_id").references(HistoryStreamProfileDimTable.id, onDelete = ReferenceOption.CASCADE)
    val causeCode = text("cause_code")

    override val primaryKey = PrimaryKey(profileId, causeCode)
}

object HistoryMediaDimTable : Table("history_media_dim") {
    val id = long("id").autoIncrement()
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val fingerprint = text("fingerprint").uniqueIndex()
    val ratingKey = text("rating_key")
    val mediaType = text("media_type")
    val title = text("title")
    val parentTitle = text("parent_title").nullable()
    val grandparentTitle = text("grandparent_title").nullable()
    val parentIndex = integer("parent_index").nullable()
    val mediaIndex = integer("media_index").nullable()
    val year = integer("year").nullable()
    val thumbPath = text("thumb_path").nullable()
    val librarySectionKey = text("library_section_key").nullable()
    val durationMs = long("duration_ms")
    val mediaEntityId = long("media_entity_id").nullable()

    override val primaryKey = PrimaryKey(id)
}

object PlaybackHistoryTable : Table("playback_history") {
    val id = text("id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val externalImportKey = text("external_import_key").nullable().uniqueIndex()
    val liveSessionKey = text("live_session_key").nullable()
    val ratingKey = text("rating_key")
    val viewOffsetMs = long("view_offset_ms")
    val watchedDurationSec = integer("watched_duration_sec")
    val pausedDurationSec = integer("paused_duration_sec").default(0)
    val completionPercent = double("completion_percent")
    val isWatched = bool("is_watched").default(false)
    val bandwidthKbps = integer("bandwidth_kbps").nullable()
    val ipAddress = text("ip_address").nullable()
    val location = text("location").nullable()
    val deviceDimId = integer("device_dim_id").references(HistoryDeviceDimTable.id)
    val streamProfileDimId = integer("stream_profile_dim_id").references(HistoryStreamProfileDimTable.id)
    val mediaDimId = long("media_dim_id").references(HistoryMediaDimTable.id, onDelete = ReferenceOption.CASCADE)
    val startedAtMs = long("started_at_ms")
    val stoppedAtMs = long("stopped_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object LibrarySectionsTable : Table("library_sections") {
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val sectionKey = text("section_key")
    val title = text("title")
    val sectionType = text("section_type")
    val itemCount = integer("item_count").default(0)
    val childCount = integer("child_count").default(0)
    val leafCount = integer("leaf_count").default(0)
    val totalSizeBytes = long("total_size_bytes").default(0L)
    val totalDurationMs = long("total_duration_ms").default(0L)
    val lastSyncedAtMs = long("last_synced_at_ms").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(serverId, sectionKey)
}

object ServerExcludedLibrariesTable : Table("server_excluded_libraries") {
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val sectionKey = text("section_key")
    val excludedAtMs = long("excluded_at_ms")

    override val primaryKey = PrimaryKey(serverId, sectionKey)
}

object LibrarySnapshotsTable : Table("library_snapshots") {
    val id = text("id")
    val serverId = text("server_id")
    val sectionKey = text("section_key")
    val capturedAtMs = long("captured_at_ms")
    val itemCount = integer("item_count")
    val childCount = integer("child_count")
    val leafCount = integer("leaf_count")
    val totalSizeBytes = long("total_size_bytes")
    val totalDurationMs = long("total_duration_ms")
    val aggregatesJson = text("aggregates_json").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        foreignKey(
            serverId,
            sectionKey,
            target = LibrarySectionsTable.primaryKey,
            onDelete = ReferenceOption.CASCADE,
        )
    }
}

object MediaItemsCacheTable : Table("media_items_cache") {
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val ratingKey = text("rating_key")
    val sectionKey = text("section_key")
    val mediaType = text("media_type")
    val title = text("title")
    val parentTitle = text("parent_title").nullable()
    val grandparentTitle = text("grandparent_title").nullable()
    val year = integer("year").nullable()
    val thumbPath = text("thumb_path").nullable()
    val durationMs = long("duration_ms").nullable()
    val fileSizeBytes = long("file_size_bytes").nullable()
    val videoResolution = text("video_resolution").nullable()
    val videoCodec = text("video_codec").nullable()
    val audioCodec = text("audio_codec").nullable()
    val addedAtMs = long("added_at_ms")
    val updatedAtMs = long("updated_at_ms")
    val grandparentRatingKey = text("grandparent_rating_key").nullable()
    val genresJson = text("genres_json").nullable()
    val directorsJson = text("directors_json").nullable()
    val castJson = text("cast_json").nullable()
    val studio = text("studio").nullable()
    val hasEnrichedMetadata = bool("has_enriched_metadata").default(false)
    val metadataSyncedAtMs = long("metadata_synced_at_ms").nullable()
    val providerGuid = text("provider_guid").nullable()
    val externalGuidsJson = text("external_guids_json").nullable()
    val grandparentProviderGuid = text("grandparent_provider_guid").nullable()
    val grandparentExternalGuidsJson = text("grandparent_external_guids_json").nullable()
    val parentIndex = integer("parent_index").nullable()
    val mediaIndex = integer("media_index").nullable()

    override val primaryKey = PrimaryKey(serverId, ratingKey)
}

object UserLibraryAccessTable : Table("user_library_access") {
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val externalUserId = text("external_user_id")
    val allLibraries = bool("all_libraries").default(false)
    val sectionKeysJson = text("section_keys_json").default("[]")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(serverId, externalUserId)
}

object UserLibraryAccessSectionsTable : Table("user_library_access_sections") {
    val serverId = text("server_id")
    val externalUserId = text("external_user_id")
    val sectionKey = text("section_key")

    override val primaryKey = PrimaryKey(serverId, externalUserId, sectionKey)

    init {
        foreignKey(
            serverId,
            externalUserId,
            target = UserLibraryAccessTable.primaryKey,
            onDelete = ReferenceOption.CASCADE,
        )
    }
}

object GuardrailRulesTable : Table("guardrail_rules") {
    val ruleType = text("rule_type")
    val mode = text("mode")
    val thresholdInt = integer("threshold_int").nullable()
    val message = text("message")
    val updatedAtMs = long("updated_at_ms")
    val updatedBy = text("updated_by").nullable()

    override val primaryKey = PrimaryKey(ruleType)
}

object StreamTerminationAuditTable : Table("stream_termination_audit") {
    val id = text("id")
    val createdAtMs = long("created_at_ms")
    val serverId = text("server_id").nullable()
    val sessionId = text("session_id")
    val sessionKey = text("session_key").nullable()
    val auditSource = text("source")
    val action = text("action")
    val ruleType = text("rule_type").nullable()
    val actorAccountId = text("actor_account_id").nullable()
    val actorName = text("actor_name")
    val targetUserId = text("target_user_id").nullable()
    val targetUsername = text("target_username").nullable()
    val mediaRatingKey = text("media_rating_key").nullable()
    val mediaTitle = text("media_title")
    val streamDecision = text("stream_decision").nullable()
    val videoResolution = text("video_resolution").nullable()
    val reason = text("reason")
    val errorDetail = text("error_detail").nullable()
    val idempotencyKey = text("idempotency_key").nullable()

    override val primaryKey = PrimaryKey(id)
}

object DailyPlaybackRollupsTable : Table("daily_playback_rollups") {
    val utcDay = long("utc_day")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)

    override val primaryKey = PrimaryKey(utcDay, serverId, userId)
}

object DailyDecisionRollupsTable : Table("daily_decision_rollups") {
    val utcDay = long("utc_day")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val streamDecision = text("stream_decision")
    val hwTranscode = bool("hw_transcode").default(false)
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val completionPercentBp = long("completion_percent_bp").default(0L)
    val completionExcludedPlays = long("completion_excluded_plays").default(0L)

    override val primaryKey = PrimaryKey(utcDay, serverId, userId, streamDecision, hwTranscode)
}

object DailyMediaRollupsTable : Table("daily_media_rollups") {
    val utcDay = long("utc_day")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaType = text("media_type")
    val mediaKey = text("media_key")
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val watchRatioBp = long("watch_ratio_bp").default(0L)

    override val primaryKey = PrimaryKey(utcDay, serverId, userId, mediaType, mediaKey)
}

object ServerDailyMediaRollupsTable : Table("server_daily_media_rollups") {
    val utcDay = long("utc_day")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaType = text("media_type")
    val mediaKey = text("media_key")
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val watchRatioBp = long("watch_ratio_bp").default(0L)

    override val primaryKey = PrimaryKey(utcDay, serverId, mediaType, mediaKey)
}

object HourlyPlaybackRollupsTable : Table("hourly_playback_rollups") {
    val utcHour = long("utc_hour")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)

    override val primaryKey = PrimaryKey(utcHour, serverId, userId)
}

object ServerHourlyPlaybackRollupsTable : Table("server_hourly_playback_rollups") {
    val utcHour = long("utc_hour")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)

    override val primaryKey = PrimaryKey(utcHour, serverId)
}

object MonthlyStreamTechRollupsTable : Table("monthly_stream_tech_rollups") {
    val utcMonth = integer("utc_month")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val deviceDimId = integer("device_dim_id").references(HistoryDeviceDimTable.id)
    val streamProfileDimId = integer("stream_profile_dim_id").references(HistoryStreamProfileDimTable.id)
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)

    override val primaryKey = PrimaryKey(utcMonth, serverId, userId, deviceDimId, streamProfileDimId)
}

object MonthlyDecisionRollupsTable : Table("monthly_decision_rollups") {
    val utcMonth = integer("utc_month")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val streamDecision = text("stream_decision")
    val hwTranscode = bool("hw_transcode").default(false)
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val completionPercentBp = long("completion_percent_bp").default(0L)

    override val primaryKey = PrimaryKey(utcMonth, serverId, userId, streamDecision, hwTranscode)
}

object MonthlyDimensionRollupsTable : Table("monthly_dimension_rollups") {
    val utcMonth = integer("utc_month")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val dimensionType = text("dimension_type")
    val dimensionKey = text("dimension_key")
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)

    override val primaryKey = PrimaryKey(utcMonth, serverId, userId, dimensionType, dimensionKey)
}

object MonthlyMediaRollupsTable : Table("monthly_media_rollups") {
    val utcMonth = integer("utc_month")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val userId = text("user_id").references(UsersTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaType = text("media_type")
    val mediaKey = text("media_key")
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val watchRatioBp = long("watch_ratio_bp").default(0L)
    val mediaEntityId = long("media_entity_id").nullable()

    override val primaryKey = PrimaryKey(utcMonth, serverId, userId, mediaType, mediaKey)
}

object ServerMonthlyMediaRollupsTable : Table("server_monthly_media_rollups") {
    val utcMonth = integer("utc_month")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaType = text("media_type")
    val mediaKey = text("media_key")
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val watchRatioBp = long("watch_ratio_bp").default(0L)
    val mediaEntityId = long("media_entity_id").nullable()

    override val primaryKey = PrimaryKey(utcMonth, serverId, mediaType, mediaKey)
}

object YearlyMediaRollupsTable : Table("yearly_media_rollups") {
    val utcYear = integer("utc_year")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val mediaType = text("media_type")
    val mediaKey = text("media_key")
    val playCount = long("play_count").default(0L)
    val watchDurationSec = long("watch_duration_sec").default(0L)
    val completedPlays = long("completed_plays").default(0L)
    val watchRatioBp = long("watch_ratio_bp").default(0L)
    val mediaEntityId = long("media_entity_id").nullable()

    override val primaryKey = PrimaryKey(utcYear, serverId, mediaType, mediaKey)
}

object StatsRollupStateTable : Table("stats_rollup_state") {
    val id = integer("id")
    val rollupVersion = integer("rollup_version")
    val historyRowCount = long("history_row_count").default(0L)
    val historyMaxStoppedAtMs = long("history_max_stopped_at_ms").nullable()
    val historySumWatchedSec = long("history_sum_watched_sec").default(0L)
    val historySumCompletionBp = long("history_sum_completion_bp").default(0L)
    val reconciledAtMs = long("reconciled_at_ms").default(0L)
    val rebuildTargetVersion = integer("rebuild_target_version").nullable()
    val rebuildCursorStoppedAtMs = long("rebuild_cursor_stopped_at_ms").nullable()
    val rebuildCursorId = text("rebuild_cursor_id").nullable()
    val rebuildProcessedRows = long("rebuild_processed_rows").default(0L)
    val rebuildMaxStoppedAtMs = long("rebuild_max_stopped_at_ms").nullable()
    val rebuildSumWatchedSec = long("rebuild_sum_watched_sec").default(0L)
    val rebuildSumCompletionBp = long("rebuild_sum_completion_bp").default(0L)
    val enrichmentVersion = integer("enrichment_version").default(1)

    override val primaryKey = PrimaryKey(id)
}

object WrappedInsightsSnapshotsTable : Table("wrapped_insights_snapshots") {
    val viewerScopeKey = text("viewer_scope_key")
    val utcYear = integer("utc_year")
    val timeZoneId = text("time_zone_id")
    val detectorVersion = integer("detector_version")
    val payloadJson = text("payload_json")
    val computedAtMs = long("computed_at_ms")
    val sourcePlayCount = long("source_play_count")
    val sourceMaxStoppedAtMs = long("source_max_stopped_at_ms").nullable()

    override val primaryKey = PrimaryKey(viewerScopeKey, utcYear, timeZoneId)
}

object PersonalHighlightsSnapshotsTable : Table("personal_highlights_snapshots") {
    val viewerScopeKey = text("viewer_scope_key")
    val windowKey = text("window_key")
    val timeZoneId = text("time_zone_id")
    val detectorVersion = integer("detector_version")
    val payloadJson = text("payload_json")
    val computedAtMs = long("computed_at_ms")
    val sourcePlayCount = long("source_play_count")
    val sourceMaxStoppedAtMs = long("source_max_stopped_at_ms").nullable()

    override val primaryKey = PrimaryKey(viewerScopeKey, windowKey, timeZoneId)
}

object ReleaseCheckStateTable : Table("release_check_state") {
    val id = integer("id")
    val latestVersion = text("latest_version")
    val latestTagName = text("latest_tag_name")
    val latestName = text("latest_name")
    val latestBody = text("latest_body")
    val latestHtmlUrl = text("latest_html_url")
    val latestPublishedAtMs = long("latest_published_at_ms").nullable()
    val checkedAtMs = long("checked_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object TelemetryStateTable : Table("telemetry_state") {
    val id = integer("id")
    val installationId = text("installation_id")
    val lastSentAtMs = long("last_sent_at_ms").nullable()
    val lastSentVersion = text("last_sent_version").nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object BackupSettingsTable : Table("backup_settings") {
    val id = integer("id")
    val retentionCount = integer("retention_count").nullable()
    val retentionDays = integer("retention_days").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object BackupS3ConfigTable : Table("backup_s3_config") {
    val id = integer("id")
    val enabled = bool("enabled")
    val endpoint = text("endpoint")
    val region = text("region")
    val bucket = text("bucket")
    val prefix = text("prefix")
    val forcePathStyle = bool("force_path_style")
    val storageMode = text("storage_mode")
    val clientEncryption = bool("client_encryption")
    val encryptedAccessKeyId = text("encrypted_access_key_id")
    val encryptedSecretAccessKey = text("encrypted_secret_access_key")
    val retentionCount = integer("retention_count").nullable()
    val retentionDays = integer("retention_days").nullable()
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object ExternalIntegrationsTable : Table("external_integrations") {
    val id = text("id")
    val integrationType = text("integration_type").uniqueIndex()
    val baseUrl = text("base_url")
    val encryptedSecret = text("encrypted_secret").nullable()
    val configJson = text("config_json").default("{}")
    val enabled = bool("enabled").default(true)
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object MediaRequestsCacheTable : Table("media_requests_cache") {
    val id = text("id")
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val externalRequestId = text("external_request_id")
    val requestStatus = text("request_status")
    val mediaStatus = text("media_status")
    val is4k = bool("is_4k").default(false)
    val mediaType = text("media_type")
    val title = text("title").nullable()
    val year = integer("year").nullable()
    val seasonsJson = text("seasons_json").default("[]")
    val tmdbId = long("tmdb_id").nullable()
    val tvdbId = long("tvdb_id").nullable()
    val ratingKey = text("rating_key").nullable()
    val ratingKey4k = text("rating_key_4k").nullable()
    val jellyfinMediaId = text("jellyfin_media_id").nullable()
    val jellyfinMediaId4k = text("jellyfin_media_id_4k").nullable()
    val mediaEntityId = long("media_entity_id").nullable()
    val externalRequesterId = text("external_requester_id").nullable()
    val miruUserId = text("miru_user_id").references(UsersTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val miruAccountId = text("miru_account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val requesterDisplayName = text("requester_display_name").nullable()
    val sourceOrigin = text("source_origin").default("unknown")
    val mirroredProviderHint = text("mirrored_provider_hint").nullable()
    val mirroredExternalId = text("mirrored_external_id").nullable()
    val detailJson = text("detail_json").default("{}")
    val requestedAtMs = long("requested_at_ms")
    val approvedAtMs = long("approved_at_ms").nullable()
    val availableAtMs = long("available_at_ms").nullable()
    val updatedAtMs = long("updated_at_ms").nullable()
    val syncedAtMs = long("synced_at_ms")

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(sourceType, sourceInstanceId, externalRequestId)
    }
}

object MediaRequestSourceStatusTable : Table("media_request_source_status") {
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val requestsEnabled = bool("requests_enabled").default(true)
    val accessMode = text("access_mode")
    val effectiveDecisionsJson = text("effective_decisions_json").default("[]")
    val needsApprovalCount = integer("needs_approval_count").nullable()
    val inProgressCount = integer("in_progress_count").nullable()
    val failedCount = integer("failed_count").nullable()
    val doneCount = integer("done_count").nullable()
    val lastSyncedAtMs = long("last_synced_at_ms").nullable()
    val lastError = text("last_error").nullable()

    override val primaryKey = PrimaryKey(sourceType, sourceInstanceId)
}

object MediaRequestSourceSettingsTable : Table("media_request_source_settings") {
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val syncEnabled = bool("sync_enabled").default(true)
    val allowTriage = bool("allow_triage").default(true)
    val showExternalUrlToViewers = bool("show_external_url_to_viewers").default(false)
    val baselineRequired = bool("baseline_required").default(false)
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(sourceType, sourceInstanceId)
}

object ReportedIssuesCacheTable : Table("reported_issues_cache") {
    val id = text("id")
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val externalIssueId = text("external_issue_id")
    val revision = text("revision").nullable()
    val status = text("status")
    val category = text("category")
    val mediaType = text("media_type")
    val title = text("title").nullable()
    val episodeTitle = text("episode_title").nullable()
    val year = integer("year").nullable()
    val seasonNumber = integer("season_number").nullable()
    val episodeNumber = integer("episode_number").nullable()
    val tmdbId = long("tmdb_id").nullable()
    val tvdbId = long("tvdb_id").nullable()
    val imdbId = text("imdb_id").nullable()
    val sourceContentId = text("source_content_id").nullable()
    val sourceSeriesId = text("source_series_id").nullable()
    val mediaEntityId = long("media_entity_id").nullable()
    val miruUserId = text("miru_user_id").references(UsersTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val miruAccountId = text("miru_account_id").references(AuthAccountsTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val reporterDisplayName = text("reporter_display_name").nullable()
    val reportCount = integer("report_count").default(1)
    val summaryText = text("summary_text").nullable()
    val resolutionNote = text("resolution_note").nullable()
    val mirroredProviderHint = text("mirrored_provider_hint").nullable()
    val mirroredExternalId = text("mirrored_external_id").nullable()
    val mirroredExternalUrl = text("mirrored_external_url").nullable()
    val playbackSessionId = text("playback_session_id").nullable()
    val detailJson = text("detail_json").default("{}")
    val reportedAtMs = long("reported_at_ms")
    val updatedAtMs = long("updated_at_ms")
    val resolvedAtMs = long("resolved_at_ms").nullable()
    val firstSeenAtMs = long("first_seen_at_ms")
    val syncedAtMs = long("synced_at_ms")
    val filingRef = text("filing_ref").nullable()
    val statusGeneration = long("status_generation").default(0L)
    val trackerManaged = bool("tracker_managed").default(false)

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(sourceType, sourceInstanceId, externalIssueId)
    }
}

object ReportedIssueSourceStatusTable : Table("reported_issue_source_status") {
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val reportingEnabled = bool("reporting_enabled").default(false)
    val accessMode = text("access_mode")
    val effectiveDecisionsJson = text("effective_decisions_json").default("[]")
    val openCount = integer("open_count").nullable()
    val resolvedCount = integer("resolved_count").nullable()
    val dismissedCount = integer("dismissed_count").nullable()
    val lastSyncedAtMs = long("last_synced_at_ms").nullable()
    val lastError = text("last_error").nullable()

    override val primaryKey = PrimaryKey(sourceType, sourceInstanceId)
}

object ReportedIssueSourceSettingsTable : Table("reported_issue_source_settings") {
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val enabled = bool("enabled").default(true)
    val baselineRequired = bool("baseline_required").default(false)
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(sourceType, sourceInstanceId)
}

object ReportedIssueTrackerFilingsTable : Table("reported_issue_tracker_filings") {
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE).nullable()
    val filingRef = text("filing_ref")
    val issueId = text("issue_id").references(ReportedIssuesCacheTable.id, onDelete = ReferenceOption.SET_NULL).nullable()
    val siloIssueId = text("silo_issue_id").nullable()
    val state = text("state")
    val settledAtMs = long("settled_at_ms").nullable()
    val createdAtMs = long("created_at_ms")

    override val primaryKey = PrimaryKey(sourceType, sourceInstanceId, filingRef)
}

object ReportedIssueTrackerMessagesTable : Table("reported_issue_tracker_messages") {
    val cursorId = long("cursor_id").autoIncrement()
    val externalMessageId = text("external_message_id").uniqueIndex()
    val issueId = text("issue_id").references(ReportedIssuesCacheTable.id, onDelete = ReferenceOption.CASCADE)
    val sourceType = text("source_type")
    val sourceInstanceId = text("source_instance_id")
    val direction = text("direction")
    val siloMessageId = text("silo_message_id").nullable()
    val siloSeq = long("silo_seq").nullable()
    val authorRole = text("author_role")
    val authorLabel = text("author_label").nullable()
    val body = text("body")
    val reporterVisible = bool("reporter_visible").default(true)
    val createdAtMs = long("created_at_ms")

    override val primaryKey = PrimaryKey(cursorId)
}

object LibraryBundlesTable : Table("library_bundles") {
    val id = text("id")
    val name = text("name")
    val sectionType = text("section_type")
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object LibraryBundleMembersTable : Table("library_bundle_members") {
    val bundleId = text("bundle_id").references(LibraryBundlesTable.id, onDelete = ReferenceOption.CASCADE)
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)
    val sectionKey = text("section_key")
    val createdAtMs = long("created_at_ms")

    override val primaryKey = PrimaryKey(serverId, sectionKey)
}
