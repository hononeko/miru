package app.hononeko.miru.http

import app.hononeko.miru.analytics.http.ClientStatsResponse
import app.hononeko.miru.analytics.http.DailyMediaResponse
import app.hononeko.miru.analytics.http.HeatmapStatsResponse
import app.hononeko.miru.analytics.http.HistoryDetailResponse
import app.hononeko.miru.analytics.http.HistoryFilterOptionsResponse
import app.hononeko.miru.analytics.http.HistoryListResponse
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.analytics.http.PersonalHighlightsResponse
import app.hononeko.miru.analytics.http.TranscodeCausesStatsResponse
import app.hononeko.miru.analytics.http.UserStatsResponse
import app.hononeko.miru.analytics.http.WrappedStatsResponse
import app.hononeko.miru.analytics.service.PersonalRequestFunnelResult
import app.hononeko.miru.analytics.service.RequestFunnelRequestersResult
import app.hononeko.miru.analytics.service.RequestFunnelResult
import app.hononeko.miru.analytics.service.StatsGranularity
import app.hononeko.miru.analytics.service.TopStatsResult
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.http.auth.MountedApiRoute
import app.hononeko.miru.importer.port.CreateJellystatUploadRequest
import app.hononeko.miru.importer.port.CreateJellystatUploadResponse
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadRequest
import app.hononeko.miru.importer.port.CreatePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.CreateStreamystatsUploadRequest
import app.hononeko.miru.importer.port.CreateStreamystatsUploadResponse
import app.hononeko.miru.importer.port.CreateTautulliUploadRequest
import app.hononeko.miru.importer.port.CreateTautulliUploadResponse
import app.hononeko.miru.importer.port.FinalizeJellystatUploadResponse
import app.hononeko.miru.importer.port.FinalizePlaybackReportingUploadResponse
import app.hononeko.miru.importer.port.FinalizeStreamystatsUploadResponse
import app.hononeko.miru.importer.port.FinalizeTautulliUploadResponse
import app.hononeko.miru.importer.port.InspectTracearrRequest
import app.hononeko.miru.importer.port.InspectTracearrResponse
import app.hononeko.miru.importer.port.JellystatImportJobResponse
import app.hononeko.miru.importer.port.JellystatImportReport
import app.hononeko.miru.importer.port.JellystatUploadChunkResponse
import app.hononeko.miru.importer.port.PlaybackReportingImportJobResponse
import app.hononeko.miru.importer.port.PlaybackReportingImportReport
import app.hononeko.miru.importer.port.PlaybackReportingUploadChunkResponse
import app.hononeko.miru.importer.port.ReconcileApplyJobResponse
import app.hononeko.miru.importer.port.ReconcilePairsPageResponse
import app.hononeko.miru.importer.port.ReconcilePreviewResponse
import app.hononeko.miru.importer.port.RunJellystatImportRequest
import app.hononeko.miru.importer.port.RunPlaybackReportingImportRequest
import app.hononeko.miru.importer.port.RunStreamystatsImportRequest
import app.hononeko.miru.importer.port.RunTautulliImportRequest
import app.hononeko.miru.importer.port.ServerHistoryImportJobResponse
import app.hononeko.miru.importer.port.ServerHistoryPreflightResponse
import app.hononeko.miru.importer.port.SparseNativePlayCountResponse
import app.hononeko.miru.importer.port.StartReconcileApplyRequest
import app.hononeko.miru.importer.port.StartReconcilePreviewRequest
import app.hononeko.miru.importer.port.StartServerHistoryImportRequest
import app.hononeko.miru.importer.port.StartTautulliApiImportRequest
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import app.hononeko.miru.importer.port.StreamystatsImportJobResponse
import app.hononeko.miru.importer.port.StreamystatsImportReport
import app.hononeko.miru.importer.port.StreamystatsInspectResponse
import app.hononeko.miru.importer.port.StreamystatsUploadChunkResponse
import app.hononeko.miru.importer.port.TautulliImportJobResponse
import app.hononeko.miru.importer.port.TautulliImportReport
import app.hononeko.miru.importer.port.TautulliUploadChunkResponse
import app.hononeko.miru.importer.port.TracearrImportJobResponse
import app.hononeko.miru.notification.NotificationAudience
import app.hononeko.miru.notification.NotificationCapabilityGate
import app.hononeko.miru.notification.NotificationCategory
import app.hononeko.miru.notification.NotificationChannel
import app.hononeko.miru.notification.NotificationDeliveryMode
import app.hononeko.miru.notification.NotificationTopic
import app.hononeko.miru.notification.NotificationTopicGroup
import app.hononeko.miru.notification.UserNotificationSeverity
import app.hononeko.miru.notification.WebPushDisabledReason
import app.hononeko.miru.persistence.model.RequestFunnelRange
import app.hononeko.miru.persistence.model.RequestFunnelRequesterSort
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.ZombieRequestScope
import app.hononeko.miru.persistence.model.ZombieRequestSort
import app.hononeko.miru.service.MediaRequestQueueSort
import app.hononeko.miru.service.MediaRequestQueueViewFilter
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

private inline fun <reified Req : Any, reified Resp : Any> jsonRoute(): RouteContract.Json =
    RouteContract.Json(request = serializer<Req>(), response = serializer<Resp>())

private inline fun <reified Resp : Any> jsonGet(): RouteContract.Json =
    RouteContract.Json(request = null, response = serializer<Resp>())

private inline fun <reified Req : Any> jsonReqOnly(): RouteContract.Json =
    RouteContract.Json(request = serializer<Req>(), response = null)

private fun MutableMap<MountedApiRoute, RouteContract>.bind(
    method: String,
    path: String,
    contract: RouteContract,
) {
    val key = MountedApiRoute(method = method, path = path)
    check(put(key, contract) == null) { "Duplicate manifest binding for $method $path" }
}

internal fun buildOpenApiRouteManifest(): Map<MountedApiRoute, RouteContract> =
    buildMap {
        bindSystemAndAuthRoutes()
        bindAdminAccountAndKeyRoutes()
        bindImportRoutes()
        bindServerAndOnboardingRoutes()
        bindOperationsAndIntegrationRoutes()
        bindMediaStreamingAndAnalyticsRoutes()
        bindLibraryAndBundleRoutes()
    }

private fun MutableMap<MountedApiRoute, RouteContract>.bindSystemAndAuthRoutes() {
    bind("GET", "/api/v1/openapi.yaml", RouteContract.Binary)
    bind("GET", "/api/v1/system/capabilities", jsonGet<SystemCapabilitiesResponse>())
    bind("GET", "/api/v1/admin/system/update", jsonGet<SystemUpdateStatusResponse>())
    bind("GET", "/api/v1/auth/providers", jsonGet<AuthProvidersResponse>())
    bind("GET", "/api/v1/auth/oidc/login", RouteContract.NoBody)
    bind("GET", "/api/v1/auth/oidc/callback", RouteContract.NoBody)
    bind("POST", "/api/v1/auth/oidc/logout", jsonGet<OidcLogoutResponse>())
    bind("POST", "/api/v1/auth/setup", jsonRoute<SetupAdminRequest, PrincipalResponse>())
    bind("POST", "/api/v1/auth/login", jsonRoute<LoginRequest, PrincipalResponse>())
    bind("POST", "/api/v1/auth/logout", RouteContract.NoBody)
    bind("GET", "/api/v1/auth/me", jsonGet<PrincipalResponse>())
    bind("PATCH", "/api/v1/auth/me/profile", jsonRoute<UpdateProfileRequest, PrincipalResponse>())
    bind("PUT", "/api/v1/auth/me/avatar", jsonGet<PrincipalResponse>())
    bind("DELETE", "/api/v1/auth/me/avatar", jsonGet<PrincipalResponse>())
    bind("GET", "/api/v1/auth/me/preferences", jsonGet<UserPreferencesResponse>())
    bind("PUT", "/api/v1/auth/me/preferences", jsonRoute<UpdateUserPreferencesRequest, UserPreferencesResponse>())
    bind("GET", "/api/v1/auth/me/media-links/options", jsonGet<SelfLinkOptionsResponse>())
    bind("POST", "/api/v1/auth/me/media-links/start", jsonRoute<StartSelfLinkRequest, StartSelfLinkResponse>())
    bind("POST", "/api/v1/auth/me/media-links/attempts/{attemptId}/poll", jsonGet<PollSelfLinkResponse>())
    bind(
        "POST",
        "/api/v1/auth/me/media-links/attempts/{attemptId}/confirm",
        jsonRoute<ConfirmSelfLinkRequest, ConfirmSelfLinkResponse>(),
    )
    bind("DELETE", "/api/v1/auth/me/media-links/attempts/{attemptId}", RouteContract.NoBody)
    bind("GET", "/api/v1/auth/me/notifications/preferences", jsonGet<AccountNotificationPreferencesResponse>())
    bind(
        "PUT",
        "/api/v1/auth/me/notifications/preferences",
        jsonRoute<UpdateAccountNotificationPreferencesRequest, AccountNotificationPreferencesResponse>(),
    )
    bind("POST", "/api/v1/auth/me/notifications/preferences/reset", jsonGet<AccountNotificationPreferencesResponse>())
    bind("GET", "/api/v1/admin/notifications/policy", jsonGet<AdminNotificationPolicyResponse>())
    bind(
        "PUT",
        "/api/v1/admin/notifications/policy",
        jsonRoute<UpdateAdminNotificationPolicyRequest, AdminNotificationPolicyResponse>(),
    )
    bind("POST", "/api/v1/admin/notifications/policy/reset", jsonGet<AdminNotificationPolicyResponse>())
    bind("GET", "/api/v1/auth/me/push-subscriptions", jsonGet<WebPushConfigResponse>())
    bind("POST", "/api/v1/auth/me/push-subscriptions", jsonRoute<SubscribeWebPushRequest, WebPushSubscriptionDto>())
    bind("POST", "/api/v1/auth/me/push-subscriptions/unsubscribe", jsonReqOnly<UnsubscribeWebPushRequest>())
    bind("POST", "/api/v1/auth/me/push-subscriptions/test", jsonRoute<TestWebPushRequest, TestWebPushResponse>())
    bind("DELETE", "/api/v1/auth/me/push-subscriptions/{id}", RouteContract.NoBody)
    bind("POST", "/api/v1/auth/me/password", jsonReqOnly<ChangePasswordRequest>())
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindAdminAccountAndKeyRoutes() {
    bind("GET", "/api/v1/admin/accounts", jsonGet<AccountListResponse>())
    bind("POST", "/api/v1/admin/accounts", jsonRoute<CreateAccountRequest, AccountResponse>())
    bind("POST", "/api/v1/admin/accounts/unclaimed", jsonRoute<CreateUnclaimedProfileRequest, AccountResponse>())
    bind("POST", "/api/v1/admin/accounts/{id}/activate", jsonRoute<ActivateUnclaimedProfileRequest, AccountResponse>())
    bind("POST", "/api/v1/admin/accounts/{id}/merge", jsonRoute<MergeUnclaimedProfileRequest, AccountResponse>())
    bind("PATCH", "/api/v1/admin/accounts/{id}", jsonRoute<UpdateAccountRequest, AccountResponse>())
    bind("DELETE", "/api/v1/admin/accounts/{id}", RouteContract.NoBody)
    bind("PUT", "/api/v1/admin/accounts/{id}/avatar", jsonGet<AccountResponse>())
    bind("DELETE", "/api/v1/admin/accounts/{id}/avatar", jsonGet<AccountResponse>())
    bind("PUT", "/api/v1/admin/accounts/{id}/media-users", jsonRoute<SetLinkedMediaUsersRequest, AccountResponse>())
    bind("PUT", "/api/v1/admin/accounts/{id}/media-user-link-mode", jsonRoute<SetMediaUserLinkModeRequest, AccountResponse>())
    bind("GET", "/api/v1/admin/api-keys", jsonGet<ApiKeyListResponse>())
    bind("POST", "/api/v1/admin/api-keys", jsonRoute<CreateApiKeyRequest, CreateApiKeyResponse>())
    bind("DELETE", "/api/v1/admin/api-keys/{id}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/api-keys/{id}/rotate", jsonRoute<RotateApiKeyRequest, CreateApiKeyResponse>())
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindImportRoutes() {
    bind("POST", "/api/v1/admin/imports/tautulli", jsonGet<TautulliImportReport>())
    bind("POST", "/api/v1/admin/imports/tautulli/uploads", jsonRoute<CreateTautulliUploadRequest, CreateTautulliUploadResponse>())
    bind("PUT", "/api/v1/admin/imports/tautulli/uploads/{uploadId}/chunks/{index}", jsonGet<TautulliUploadChunkResponse>())
    bind("POST", "/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize", jsonGet<FinalizeTautulliUploadResponse>())
    bind("DELETE", "/api/v1/admin/imports/tautulli/uploads/{uploadId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/tautulli/uploads/{uploadId}/run", jsonRoute<RunTautulliImportRequest, TautulliImportJobResponse>())
    bind("POST", "/api/v1/admin/imports/tautulli/api/jobs", jsonRoute<StartTautulliApiImportRequest, TautulliImportJobResponse>())
    bind("GET", "/api/v1/admin/imports/tautulli/jobs/{jobId}", jsonGet<TautulliImportJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/tautulli/jobs/{jobId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/jellystat", jsonGet<JellystatImportReport>())
    bind("POST", "/api/v1/admin/imports/jellystat/uploads", jsonRoute<CreateJellystatUploadRequest, CreateJellystatUploadResponse>())
    bind("PUT", "/api/v1/admin/imports/jellystat/uploads/{uploadId}/chunks/{index}", jsonGet<JellystatUploadChunkResponse>())
    bind("POST", "/api/v1/admin/imports/jellystat/uploads/{uploadId}/finalize", jsonGet<FinalizeJellystatUploadResponse>())
    bind("DELETE", "/api/v1/admin/imports/jellystat/uploads/{uploadId}", RouteContract.NoBody)
    bind(
        "POST",
        "/api/v1/admin/imports/jellystat/uploads/{uploadId}/run",
        jsonRoute<RunJellystatImportRequest, JellystatImportJobResponse>(),
    )
    bind("GET", "/api/v1/admin/imports/jellystat/jobs/{jobId}", jsonGet<JellystatImportJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/jellystat/jobs/{jobId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/playback-reporting", jsonGet<PlaybackReportingImportReport>())
    bind(
        "POST",
        "/api/v1/admin/imports/playback-reporting/uploads",
        jsonRoute<CreatePlaybackReportingUploadRequest, CreatePlaybackReportingUploadResponse>(),
    )
    bind(
        "PUT",
        "/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/chunks/{index}",
        jsonGet<PlaybackReportingUploadChunkResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/finalize",
        jsonGet<FinalizePlaybackReportingUploadResponse>(),
    )
    bind("DELETE", "/api/v1/admin/imports/playback-reporting/uploads/{uploadId}", RouteContract.NoBody)
    bind(
        "POST",
        "/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/run",
        jsonRoute<RunPlaybackReportingImportRequest, PlaybackReportingImportJobResponse>(),
    )
    bind("GET", "/api/v1/admin/imports/playback-reporting/jobs/{jobId}", jsonGet<PlaybackReportingImportJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/playback-reporting/jobs/{jobId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/tracearr/inspect", jsonRoute<InspectTracearrRequest, InspectTracearrResponse>())
    bind("POST", "/api/v1/admin/imports/tracearr/jobs", jsonRoute<StartTracearrImportRequest, TracearrImportJobResponse>())
    bind("GET", "/api/v1/admin/imports/tracearr/jobs/{jobId}", jsonGet<TracearrImportJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/tracearr/jobs/{jobId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/streamystats", jsonGet<StreamystatsImportReport>())
    bind(
        "POST",
        "/api/v1/admin/imports/streamystats/uploads",
        jsonRoute<CreateStreamystatsUploadRequest, CreateStreamystatsUploadResponse>(),
    )
    bind("PUT", "/api/v1/admin/imports/streamystats/uploads/{uploadId}/chunks/{index}", jsonGet<StreamystatsUploadChunkResponse>())
    bind("POST", "/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize", jsonGet<FinalizeStreamystatsUploadResponse>())
    bind("DELETE", "/api/v1/admin/imports/streamystats/uploads/{uploadId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/streamystats/uploads/{uploadId}/inspect", jsonGet<StreamystatsInspectResponse>())
    bind(
        "POST",
        "/api/v1/admin/imports/streamystats/uploads/{uploadId}/run",
        jsonRoute<RunStreamystatsImportRequest, StreamystatsImportJobResponse>(),
    )
    bind("GET", "/api/v1/admin/imports/streamystats/jobs/{jobId}", jsonGet<StreamystatsImportJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/streamystats/jobs/{jobId}", RouteContract.NoBody)
    bind("GET", "/api/v1/admin/imports/servers/{serverRef}/preflight", jsonGet<ServerHistoryPreflightResponse>())
    bind("GET", "/api/v1/admin/imports/servers/{serverRef}/sparse-count", jsonGet<SparseNativePlayCountResponse>())
    bind(
        "POST",
        "/api/v1/admin/imports/servers/{serverRef}/jobs",
        jsonRoute<StartServerHistoryImportRequest, ServerHistoryImportJobResponse>(),
    )
    bind("GET", "/api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}", jsonGet<ServerHistoryImportJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/imports/reconcile/preview", jsonRoute<StartReconcilePreviewRequest, ReconcilePreviewResponse>())
    bind("GET", "/api/v1/admin/imports/reconcile/previews/{previewId}", jsonGet<ReconcilePreviewResponse>())
    bind("DELETE", "/api/v1/admin/imports/reconcile/previews/{previewId}", RouteContract.NoBody)
    bind("GET", "/api/v1/admin/imports/reconcile/previews/{previewId}/pairs", jsonGet<ReconcilePairsPageResponse>())
    bind("POST", "/api/v1/admin/imports/reconcile/apply", jsonRoute<StartReconcileApplyRequest, ReconcileApplyJobResponse>())
    bind("GET", "/api/v1/admin/imports/reconcile/jobs/{jobId}", jsonGet<ReconcileApplyJobResponse>())
    bind("DELETE", "/api/v1/admin/imports/reconcile/jobs/{jobId}", RouteContract.NoBody)
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindServerAndOnboardingRoutes() {
    bind("GET", "/api/v1/servers", jsonGet<MediaServersResponse>())
    bind("GET", "/api/v1/admin/servers", jsonGet<AdminServersResponse>())
    bind("POST", "/api/v1/admin/servers/probe", jsonRoute<ProbeMediaServerRequest, ProbeMediaServerResponse>())
    bind("POST", "/api/v1/admin/servers/connect", jsonRoute<ConnectMediaServerRequest, ConnectMediaServerResponse>())
    bind("POST", "/api/v1/admin/servers/{id}/disconnect", jsonGet<DisconnectServerResponse>())
    bind("GET", "/api/v1/admin/servers/{id}/libraries", jsonGet<AdminServerLibrariesResponse>())
    bind(
        "PUT",
        "/api/v1/admin/servers/{id}/excluded-libraries",
        jsonRoute<UpdateExcludedLibrariesRequest, UpdateExcludedLibrariesResponse>(),
    )
    bind("PATCH", "/api/v1/admin/servers/{id}", jsonRoute<UpdateMediaServerRequest, AdminServerStatusDto>())
    bind("DELETE", "/api/v1/admin/servers/{id}", jsonGet<RemoveServerResponse>())
    bind("POST", "/api/v1/admin/plex/oauth/start", jsonGet<PlexOAuthStartResponse>())
    bind("GET", "/api/v1/admin/plex/oauth/poll/{pinId}", jsonGet<PlexOAuthPollResponse>())
    bind("GET", "/api/v1/admin/plex/oauth/servers", jsonGet<PlexDiscoveredServersResponse>())
    bind("POST", "/api/v1/admin/plex/oauth/libraries", jsonRoute<PlexProbeLibrariesRequest, PlexDiscoveredLibrariesResponse>())
    bind("POST", "/api/v1/admin/plex/oauth/select", jsonRoute<PlexSelectServerRequest, PlexSelectServerResponse>())
    bind("POST", "/api/v1/admin/jellyfin/quick-connect", jsonRoute<JellyfinQuickConnectStartRequest, JellyfinQuickConnectStartResponse>())
    bind("GET", "/api/v1/admin/jellyfin/quick-connect/{attemptId}", jsonGet<JellyfinQuickConnectPollResponse>())
    bind("DELETE", "/api/v1/admin/jellyfin/quick-connect/{attemptId}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/jellyfin/quick-connect/{attemptId}/libraries", jsonGet<JellyfinQuickConnectPollResponse>())
    bind(
        "POST",
        "/api/v1/admin/jellyfin/quick-connect/{attemptId}/complete",
        jsonRoute<JellyfinQuickConnectCompleteRequest, JellyfinQuickConnectPollResponse>(),
    )
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindOperationsAndIntegrationRoutes() {
    bind("GET", "/api/v1/admin/guardrails", jsonGet<GuardrailRulesResponse>())
    bind("PUT", "/api/v1/admin/guardrails/{ruleType}", jsonRoute<UpdateGuardrailRuleRequest, GuardrailRuleDto>())
    bind("GET", "/api/v1/admin/guardrails/audit", jsonGet<TerminationAuditListResponse>())
    bind("GET", "/api/v1/admin/webhooks", jsonGet<WebhookTargetsResponse>())
    bind("POST", "/api/v1/admin/webhooks", jsonRoute<CreateWebhookTargetRequest, WebhookTargetDto>())
    bind("PATCH", "/api/v1/admin/webhooks/{id}", jsonRoute<UpdateWebhookTargetRequest, WebhookTargetDto>())
    bind("DELETE", "/api/v1/admin/webhooks/{id}", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/webhooks/test", jsonRoute<TestWebhookDraftRequest, WebhookDeliveryDto>())
    bind("POST", "/api/v1/admin/webhooks/{id}/test", jsonGet<WebhookDeliveryDto>())
    bind("GET", "/api/v1/admin/webhooks/deliveries", jsonGet<WebhookDeliveriesResponse>())
    bind("POST", "/api/v1/webhooks/inbound/{endpointId}", jsonGet<InboundWebhookReceiptResponse>())
    bind("GET", "/api/v1/admin/webhooks/inbound", jsonGet<InboundWebhookListResponse>())
    bind("GET", "/api/v1/admin/webhooks/inbound/receipts", jsonGet<InboundWebhookReceiptListResponse>())
    bind(
        "POST",
        "/api/v1/admin/webhooks/inbound",
        jsonRoute<CreateInboundWebhookEndpointRequest, CreateInboundWebhookEndpointResponse>(),
    )
    bind(
        "PATCH",
        "/api/v1/admin/webhooks/inbound/{id}",
        jsonRoute<UpdateInboundWebhookEndpointRequest, InboundWebhookEndpointDto>(),
    )
    bind("POST", "/api/v1/admin/webhooks/inbound/{id}/rotate-secret", jsonGet<RotateInboundWebhookSecretResponse>())
    bind("DELETE", "/api/v1/admin/webhooks/inbound/{id}", RouteContract.NoBody)
    bind("GET", "/api/v1/admin/jobs", jsonGet<ScheduledJobsResponse>())
    bind("PATCH", "/api/v1/admin/jobs/{id}", jsonRoute<UpdateScheduledJobRequest, ScheduledJobDto>())
    bind("POST", "/api/v1/admin/jobs/{id}/run", jsonGet<ScheduledJobRunDto>())
    bind("GET", "/api/v1/admin/jobs/{id}/runs", jsonGet<ScheduledJobRunsResponse>())
    bind("GET", "/api/v1/admin/backups", jsonGet<BackupOverviewResponse>())
    bind("POST", "/api/v1/admin/backups", jsonRoute<CreateBackupRequest, BackupRecordDto>())
    bind("PATCH", "/api/v1/admin/backups/policy", jsonRoute<UpdateBackupPolicyRequest, BackupOverviewResponse>())
    bind("GET", "/api/v1/admin/backups/s3", jsonGet<BackupS3ConfigResponse>())
    bind("PUT", "/api/v1/admin/backups/s3", jsonRoute<UpsertBackupS3ConfigRequest, BackupS3ConfigResponse>())
    bind("DELETE", "/api/v1/admin/backups/s3", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/backups/s3/test", jsonRoute<TestBackupS3Request, BackupS3TestResponse>())
    bind("GET", "/api/v1/admin/backups/{id}/download", RouteContract.Binary)
    bind("POST", "/api/v1/admin/backups/{id}/verify", jsonGet<BackupVerificationResponse>())
    bind("POST", "/api/v1/admin/backups/{id}/upload-s3", jsonGet<BackupRecordDto>())
    bind("DELETE", "/api/v1/admin/backups/{id}", RouteContract.NoBody)
    bindExternalAndServerIntegrationRoutes()
    bind("GET", "/api/v1/admin/requests", jsonGet<MediaRequestListResponse>())
    bind("GET", "/api/v1/admin/requests/config", jsonGet<MediaRequestConfigResponse>())
    bind(
        "PUT",
        "/api/v1/admin/requests/config/{sourceType}/{sourceInstanceId}",
        jsonRoute<UpdateMediaRequestSourceConfigRequest, MediaRequestSourceConfigDto>(),
    )
    bind("GET", "/api/v1/admin/requests/summary", jsonGet<MediaRequestSummaryResponse>())
    bind("POST", "/api/v1/admin/requests/sync", jsonGet<MediaRequestSyncResponse>())
    bind("GET", "/api/v1/admin/requests/{id}", jsonGet<MediaRequestDetailResponse>())
    bind("GET", "/api/v1/admin/requests/{id}/poster", RouteContract.Binary)
    bind("POST", "/api/v1/admin/requests/{id}/approve", jsonGet<MediaRequestItemDto>())
    bind("POST", "/api/v1/admin/requests/{id}/decline", jsonRoute<MediaRequestDecisionRequest, MediaRequestItemDto>())
    bind("POST", "/api/v1/admin/requests/{id}/retry", jsonGet<MediaRequestItemDto>())
    bind("POST", "/api/v1/admin/requests/{id}/cancel", jsonRoute<MediaRequestDecisionRequest, MediaRequestItemDto>())
    bindReportedIssuesAndTrackerRoutes()
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindExternalAndServerIntegrationRoutes() {
    bind("GET", "/api/v1/admin/integrations/seerr", jsonGet<SeerrConfigResponse>())
    bind("PUT", "/api/v1/admin/integrations/seerr", jsonRoute<UpsertSeerrConfigRequest, SeerrConfigResponse>())
    bind("DELETE", "/api/v1/admin/integrations/seerr", RouteContract.NoBody)
    bind("POST", "/api/v1/admin/integrations/seerr/test", jsonRoute<TestSeerrConnectionRequest, ExternalIntegrationTestResponse>())
    bind("GET", "/api/v1/admin/integrations/seerr/inbound-webhook", jsonGet<SeerrInboundWebhookStatusResponse>())
    bind(
        "PUT",
        "/api/v1/admin/integrations/seerr/inbound-webhook",
        jsonRoute<AutoConfigureSeerrInboundWebhookRequest, AutoConfigureSeerrInboundWebhookResponse>(),
    )
    bind("DELETE", "/api/v1/admin/integrations/seerr/inbound-webhook", jsonGet<RemoveSeerrInboundWebhookResponse>())
    bind(
        "POST",
        "/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure",
        jsonRoute<AutoConfigureSeerrInboundWebhookRequest, AutoConfigureSeerrInboundWebhookResponse>(),
    )
    bind("POST", "/api/v1/admin/integrations/seerr/inbound-webhook/test", jsonGet<TestSeerrInboundWebhookResponse>())
    bind("POST", "/api/v1/admin/integrations/seerr/inbound-webhook/rotate-secret", jsonGet<InboundWebhookEndpointDto>())
    bind("GET", "/api/v1/admin/integrations/servers", jsonGet<ServerIntegrationsConfigResponse>())
    bind(
        "PUT",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}",
        jsonRoute<UpdateServerIntegrationConfigRequest, ServerIntegrationConfigDto>(),
    )
    bind(
        "GET",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook",
        jsonGet<ServerInboundWebhookStatusResponse>(),
    )
    bind(
        "PUT",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook",
        jsonRoute<AutoConfigureServerInboundWebhookRequest, AutoConfigureServerInboundWebhookResponse>(),
    )
    bind(
        "DELETE",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook",
        jsonGet<RemoveServerInboundWebhookResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/auto-configure",
        jsonRoute<AutoConfigureServerInboundWebhookRequest, AutoConfigureServerInboundWebhookResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/test",
        jsonGet<TestServerInboundWebhookResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/rotate-secret",
        jsonGet<InboundWebhookEndpointDto>(),
    )
    bind(
        "GET",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin",
        jsonGet<ServerCompanionPluginStatusResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin/pair",
        jsonRoute<PairServerCompanionPluginRequest, PairServerCompanionPluginResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin/test",
        jsonGet<TestServerCompanionPluginResponse>(),
    )
    bind(
        "DELETE",
        "/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin",
        jsonGet<UnpairServerCompanionPluginResponse>(),
    )
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindReportedIssuesAndTrackerRoutes() {
    bind(
        "POST",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/test",
        jsonGet<IssueTrackerTestResponseDto>(),
    )
    bind(
        "POST",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/issues",
        jsonRoute<CreateTrackerIssueRequestDto, CreateTrackerIssueResponseDto>(),
    )
    bind(
        "POST",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/issues/find",
        jsonRoute<CreateTrackerIssueRequestDto, FindTrackerIssueResponseDto>(),
    )
    bind(
        "POST",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/issues/batch",
        jsonRoute<GetTrackerIssuesRequestDto, GetTrackerIssuesResponseDto>(),
    )
    bind(
        "POST",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/issues/{externalId}/status",
        jsonRoute<SetTrackerIssueStatusRequestDto, SetTrackerIssueStatusResponseDto>(),
    )
    bind(
        "POST",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/issues/{externalId}/messages",
        jsonRoute<PostTrackerMessageRequestDto, PostTrackerMessageResponseDto>(),
    )
    bind(
        "GET",
        "/api/v1/webhooks/inbound/{endpointId}/issue-tracker/issues/{externalId}/messages",
        jsonGet<GetTrackerMessagesResponseDto>(),
    )
    bind("GET", "/api/v1/admin/issues", jsonGet<ReportedIssueListResponse>())
    bind("GET", "/api/v1/admin/issues/summary", jsonGet<ReportedIssueSummaryResponse>())
    bind("POST", "/api/v1/admin/issues/sync", jsonGet<ReportedIssueSyncResponse>())
    bind("GET", "/api/v1/admin/issues/{id}", jsonGet<ReportedIssueDetailResponse>())
    bind(
        "POST",
        "/api/v1/admin/issues/{id}/resolve",
        jsonRoute<ReportedIssueActionRequest, ReportedIssueDetailResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/issues/{id}/dismiss",
        jsonRoute<ReportedIssueActionRequest, ReportedIssueDetailResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/issues/{id}/reopen",
        jsonGet<ReportedIssueDetailResponse>(),
    )
    bind(
        "POST",
        "/api/v1/admin/issues/{id}/replies",
        jsonRoute<ReportedIssueReplyRequest, ReportedIssueDetailResponse>(),
    )
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindMediaStreamingAndAnalyticsRoutes() {
    bind("GET", "/api/v1/media/resolve", jsonGet<MediaResolveResponse>())
    bind("GET", "/api/v1/media/{ratingKey}/children", jsonGet<MediaChildrenResponse>())
    bind("GET", "/api/v1/media/{ratingKey}/stats", jsonGet<MediaStatsResponse>())
    bind("GET", "/api/v1/media/{ratingKey}", jsonGet<MediaDetailsResponse>())
    bind("GET", "/api/v1/media/{ratingKey}/thumb", RouteContract.Binary)
    bind("GET", "/api/v1/media/{ratingKey}/art", RouteContract.Binary)
    bind("GET", "/api/v1/users/{id}/avatar", RouteContract.Binary)
    bind("GET", "/api/v1/streams", jsonGet<ActiveStreamsResponse>())
    bind("GET", "/api/v1/streams/events", RouteContract.Sse)
    bind("POST", "/api/v1/streams/{sessionId}/terminate", jsonRoute<TerminateStreamRequest, TerminateStreamResponse>())
    bind("GET", "/api/v1/users", jsonGet<UsersListResponse>())
    bind("GET", "/api/v1/users/{id}", jsonGet<UserDetailResponse>())
    bind(
        "PATCH",
        "/api/v1/users/{id}",
        RouteContract.Json(
            request = serializer<UpdateUserRequest>(),
            response = serializer<UserDetailResponse>(),
            requiredPatchFields = setOf("displayName"),
        ),
    )
    bind(
        "PUT",
        "/api/v1/users/{id}/tracking",
        RouteContract.Json(
            request = serializer<UpdateUserTrackingRequest>(),
            response = serializer<UpdateUserTrackingResponse>(),
            requiredPatchFields = setOf("trackingIgnored"),
        ),
    )
    bind("GET", "/api/v1/history", jsonGet<HistoryListResponse>())
    bind("GET", "/api/v1/history/filter-options", jsonGet<HistoryFilterOptionsResponse>())
    bind("GET", "/api/v1/history/{id}", jsonGet<HistoryDetailResponse>())
    bind("GET", "/api/v1/stats/overview", jsonGet<OverviewStatsResponse>())
    bind("GET", "/api/v1/stats/overview/daily-media", jsonGet<DailyMediaResponse>())
    bind("GET", "/api/v1/stats/users/{userId}/daily-media", jsonGet<DailyMediaResponse>())
    bind("GET", "/api/v1/stats/top", jsonGet<TopStatsResult>())
    bind("GET", "/api/v1/stats/heatmap", jsonGet<HeatmapStatsResponse>())
    bind("GET", "/api/v1/stats/clients", jsonGet<ClientStatsResponse>())
    bind("GET", "/api/v1/stats/transcode-causes", jsonGet<TranscodeCausesStatsResponse>())
    bind("GET", "/api/v1/stats/highlights/current", jsonGet<PersonalHighlightsResponse>())
    bind("GET", "/api/v1/stats/wrapped/{year}", jsonGet<WrappedStatsResponse>())
    bind("GET", "/api/v1/users/{id}/stats", jsonGet<UserStatsResponse>())
    bind("GET", "/api/v1/stats/request-funnel", jsonGet<RequestFunnelResult>())
    bind("GET", "/api/v1/stats/request-funnel/requesters", jsonGet<RequestFunnelRequestersResult>())
    bind("GET", "/api/v1/stats/request-funnel/me", jsonGet<PersonalRequestFunnelResult>())
}

private fun MutableMap<MountedApiRoute, RouteContract>.bindLibraryAndBundleRoutes() {
    bind("GET", "/api/v1/libraries", jsonGet<LibraryListResponse>())
    bind("GET", "/api/v1/libraries/recent", jsonGet<CrossLibraryRecentListResponse>())
    bind("GET", "/api/v1/libraries/hygiene", jsonGet<LibraryHygieneSummaryResponse>())
    bind("GET", "/api/v1/libraries/zombie-requests", jsonGet<ZombieRequestsResponse>())
    bind("GET", "/api/v1/libraries/storage-roi", jsonGet<LibraryStorageRoiResponse>())
    bind("GET", "/api/v1/libraries/bundles/{id}", jsonGet<LibraryBundleDetailResponse>())
    bind("GET", "/api/v1/libraries/bundles/{id}/recent", jsonGet<BundleRecentListResponse>())
    bind("GET", "/api/v1/libraries/bundles/{id}/storage-roi", jsonGet<BundleStorageRoiResponse>())
    bind("GET", "/api/v1/libraries/bundles/{id}/stale", jsonGet<BundleStaleMediaListResponse>())
    bind("GET", "/api/v1/admin/library-bundles", jsonGet<AdminLibraryBundlesResponse>())
    bind("POST", "/api/v1/admin/library-bundles", jsonRoute<CreateLibraryBundleRequest, AdminLibraryBundleDto>())
    bind("GET", "/api/v1/admin/library-bundles/suggestions", jsonGet<AdminLibraryBundleSuggestionsResponse>())
    bind("PATCH", "/api/v1/admin/library-bundles/{id}", jsonRoute<UpdateLibraryBundleRequest, AdminLibraryBundleDto>())
    bind("DELETE", "/api/v1/admin/library-bundles/{id}", RouteContract.NoBody)
    bind("GET", "/api/v1/libraries/{id}", jsonGet<LibrarySectionResponse>())
    bind("GET", "/api/v1/libraries/{id}/stats", jsonGet<LibraryStatsResponse>())
    bind("GET", "/api/v1/libraries/{id}/recent", jsonGet<RecentMediaListResponse>())
    bind("GET", "/api/v1/libraries/{id}/storage-roi", jsonGet<SectionStorageRoiResponse>())
    bind("GET", "/api/v1/libraries/{id}/stale", jsonGet<StaleMediaListResponse>())
    bind("POST", "/api/v1/libraries/sync", jsonGet<LibrarySyncResponse>())
}

internal fun buildWireValueEnumsManifest(): Map<String, Set<String>> =
    mapOf(
        "WebhookEventType" to WebhookEventType.entries.map { it.eventKey }.toSet(),
        "InboundWebhookAuthMode" to InboundWebhookAuthMode.entries.map { it.wireValue }.toSet(),
        "InboundWebhookTopic" to InboundWebhookTopic.entries.map { it.wireValue }.toSet(),
        "TranscodeCauseCode" to TranscodeCause.entries.map { it.code }.toSet(),
        "StatsGranularity" to StatsGranularity.entries.map { it.code }.toSet(),
        "UserNotificationSeverity" to UserNotificationSeverity.entries.map { it.wireValue }.toSet(),
        "UserNotificationChannel" to NotificationChannel.entries.map { it.wireValue }.toSet(),
        "NotificationDeliveryMode" to NotificationDeliveryMode.entries.map { it.wireValue }.toSet(),
        "NotificationCategory" to NotificationCategory.entries.map { it.wireValue }.toSet(),
        "NotificationTopicGroup" to NotificationTopicGroup.entries.map { it.wireValue }.toSet(),
        "NotificationAudience" to NotificationAudience.entries.map { it.wireValue }.toSet(),
        "NotificationCapabilityGate" to NotificationCapabilityGate.entries.map { it.wireValue }.toSet(),
        "WebPushDisabledReason" to WebPushDisabledReason.entries.map { it.wireValue }.toSet(),
        "NotificationTopic" to NotificationTopic.entries.map { it.wireValue }.toSet(),
        "RequestFunnelRange" to RequestFunnelRange.entries.map { it.wireValue }.toSet(),
        "RequestFunnelRequesterSort" to RequestFunnelRequesterSort.entries.map { it.wireValue }.toSet(),
        "MediaRequestQueueSort" to MediaRequestQueueSort.entries.map { it.wireValue }.toSet(),
        "MediaRequestQueueViewFilter" to MediaRequestQueueViewFilter.entries.map { it.wireValue }.toSet(),
        "ZombieRequestScope" to ZombieRequestScope.entries.map { it.wireValue }.toSet(),
        "ZombieRequestSort" to ZombieRequestSort.entries.map { it.wireValue }.toSet(),
    )

internal fun buildSseEventSchemasManifest(): Map<String, KSerializer<*>> =
    mapOf(
        "ActiveStreamsResponse" to serializer<ActiveStreamsResponse>(),
        "SessionStartedEventDto" to serializer<SessionStartedEventDto>(),
        "SessionUpdatedEventDto" to serializer<SessionUpdatedEventDto>(),
        "SessionStoppedEventDto" to serializer<SessionStoppedEventDto>(),
        "HeartbeatEventDto" to serializer<HeartbeatEventDto>(),
        "MediaServersResponse" to serializer<MediaServersResponse>(),
        "UserNotificationEventDto" to serializer<UserNotificationEventDto>(),
    )
