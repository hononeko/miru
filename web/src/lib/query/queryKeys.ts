import type {
	AnalyticsMetricPreference,
	HeatmapRange,
	InboundWebhookReceiptStatus,
	RequestFunnelRange,
	RequestFunnelRequesterSort,
	StaleMediaSort,
	StatsRange,
	StorageRoiRange,
	TerminationAuditSource,
	TranscodeCausesScope,
	WebhookDeliveryStatus,
	ZombieRequestMediaType,
	ZombieRequestScope,
	ZombieRequestSort
} from '$api/types';
import { buildPersonalHighlightsCacheKey, buildWrappedCacheKey } from '$lib/wrappedHighlights';

export const queryKeys = {
	historyOverview: (
		range: StatsRange,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) => `history:overview:${range}:${metric}:${serverId ?? 'all'}:${tz ?? 'utc'}`,

	historyDailyMedia: (
		date: string,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) => `history:daily-media:${date}:${metric}:${serverId ?? 'all'}:${tz ?? 'utc'}`,

	historyClients: (
		range: StatsRange,
		metric: AnalyticsMetricPreference,
		serverId: string | null
	) => `history:clients:${range}:${metric}:${serverId ?? 'all'}`,

	historyTranscodeCauses: (
		range: StatsRange,
		metric: AnalyticsMetricPreference,
		scope: TranscodeCausesScope,
		serverId: string | null
	) => `history:transcode-causes:${range}:${metric}:${scope}:${serverId ?? 'all'}`,

	historyHeatmap: (
		range: HeatmapRange,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) => `history:heatmap:${range}:${metric}:${serverId ?? 'all'}:${tz ?? 'utc'}`,

	historyLog: (serverId: string | null) => `history:log:${serverId ?? 'all'}`,

	historyLogFiltered: (serverId: string | null, filterSig: string) =>
		`history:log:${serverId ?? 'all'}:${filterSig}`,

	historyUsers: (serverId: string | null) => `history:users:${serverId ?? 'all'}`,

	historyFilterOptions: (serverId: string | null) =>
		`history:filter-options:${serverId ?? 'all'}`,

	historyDetail: (id: string) => `history:detail:${id}`,

	heatmapCellPlays: (date: string, hour: number, serverId: string | null) =>
		`history:heatmap-cell:${date}:${hour}:${serverId ?? 'all'}`,

	users: (serverId: string | null) => `users:${serverId ?? 'all'}`,

	usersUnmerged: () => 'users:unmerged',

	usersAccountsMeta: () => 'users:accounts-meta',

	userDetail: (id: string, serverId: string | null) => `user:detail:${id}:${serverId ?? 'all'}`,

	userStats: (
		id: string,
		range: StatsRange,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) => `user:stats:${id}:${range}:${metric}:${serverId ?? 'all'}:${tz ?? 'utc'}`,

	userDailyMedia: (
		id: string,
		date: string,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) => `user:daily-media:${id}:${date}:${metric}:${serverId ?? 'all'}:${tz ?? 'utc'}`,

	userWrapped: (
		id: string,
		year: number,
		metric: AnalyticsMetricPreference,
		tz: string | null
	) => `user:wrapped:${id}:${year}:${metric}:${tz ?? 'utc'}`,

	wrapped: (
		year: number,
		metric: AnalyticsMetricPreference,
		scopeKey: string,
		tz: string | null
	) => buildWrappedCacheKey(year, metric, scopeKey, tz),

	personalHighlights: (scopeKey: string, tz: string | null) =>
		buildPersonalHighlightsCacheKey(scopeKey, tz),

	libraries: (serverId: string | null) => `libraries:${serverId ?? 'all'}`,

	librariesRecent: (serverId: string | null, bundled = true) =>
		`libraries:recent:${serverId ?? 'all'}:${bundled ? 'bundled' : 'raw'}`,

	librariesHygiene: (serverId: string | null, bundled = true) =>
		`libraries:hygiene:${serverId ?? 'all'}:${bundled ? 'bundled' : 'raw'}`,

	librariesZombieRequests: (
		serverId: string | null,
		unwatchedDays: number,
		scope: ZombieRequestScope,
		requesterId: string | null,
		mediaType: ZombieRequestMediaType | null,
		sort: ZombieRequestSort
	) =>
		`libraries:zombie-requests:${serverId ?? 'all'}:${unwatchedDays}:${scope}:${requesterId ?? 'all'}:${mediaType ?? 'all'}:${sort}`,

	statsRequestFunnel: (
		range: RequestFunnelRange,
		serverId: string | null,
		mediaType: ZombieRequestMediaType | null
	) => `stats:request-funnel:${range}:${serverId ?? 'all'}:${mediaType ?? 'all'}`,

	statsRequestFunnelRequesters: (
		range: RequestFunnelRange,
		serverId: string | null,
		mediaType: ZombieRequestMediaType | null,
		sort: RequestFunnelRequesterSort
	) => `stats:request-funnel-requesters:${range}:${serverId ?? 'all'}:${mediaType ?? 'all'}:${sort}`,

	personalRequestFunnel: (scopeKey: string, range: RequestFunnelRange, limit = 5) =>
		limit === 5
			? `stats:request-funnel-me:${scopeKey}:${range}`
			: `stats:request-funnel-me:${scopeKey}:${range}:limit-${limit}`,

	librariesStorageRoi: (range: StorageRoiRange, serverId: string | null, bundled = true) =>
		`libraries:storage-roi:${range}:${serverId ?? 'all'}:${bundled ? 'bundled' : 'raw'}`,

	libraryBundle: (bundleId: string) => `libraries:bundle:${bundleId}`,

	libraryBundleRecent: (bundleId: string) => `libraries:bundle-recent:${bundleId}`,

	libraryBundleStorageRoi: (bundleId: string, range: StorageRoiRange) =>
		`libraries:bundle-storage-roi:${bundleId}:${range}`,

	libraryBundleStale: (bundleId: string, days: number, sort: StaleMediaSort) =>
		`libraries:bundle-stale:${bundleId}:${days}:${sort}`,

	librarySection: (key: string, serverId: string | null) =>
		`libraries:section:${serverId ?? 'default'}:${key}`,

	librarySectionStorageRoi: (
		key: string,
		serverId: string | null,
		range: StorageRoiRange
	) => `libraries:section-storage-roi:${serverId ?? 'default'}:${key}:${range}`,

	libraryStale: (
		key: string,
		serverId: string | null,
		days: number,
		sort: StaleMediaSort
	) => `libraries:stale:${serverId ?? 'default'}:${key}:${days}:${sort}`,

	liveRecent: (serverId: string | null) => `live:recent:${serverId ?? 'all'}`,

	adminConsole: () => 'admin:console',

	adminSystemHealth: () => 'admin:console:health',

	adminApiKeys: () => 'admin:console:api-keys',

	adminGuardrails: () => 'admin:guardrails',

	adminServers: () => 'admin:console:servers',

	adminImportServerSparseCount: (serverId: string) => `admin:imports:sparse-count:${serverId}`,

	adminServerLibraries: (serverId: string) => `admin:server-libraries:${serverId}`,

	adminLibraryBundles: () => 'admin:bundles',

	adminLibraryBundleSuggestions: () => 'admin:bundles:suggestions',

	adminAudit: (source: 'ALL' | TerminationAuditSource, offset: number) =>
		`admin:audit:${source}:${offset}`,

	adminSystemUpdate: () => 'admin:system-update',

	adminWebhooksTargets: () => 'admin:webhooks:targets',

	adminInboundWebhooks: () => 'admin:webhooks:inbound',

	adminInboundWebhookReceipts: (
		status: 'ALL' | InboundWebhookReceiptStatus,
		endpointId: string,
		offset: number
	) =>
		status === 'ALL' && endpointId === 'ALL' && offset === 0
			? 'admin:webhooks:inbound:receipts:default'
			: `admin:webhooks:inbound:receipts:${status}:${endpointId}:${offset}`,

	adminWebhooksDeliveries: (
		status: 'ALL' | WebhookDeliveryStatus,
		targetId: string,
		offset: number
	) =>
		status === 'ALL' && targetId === 'ALL' && offset === 0
			? 'admin:webhooks:deliveries:default'
			: `admin:webhooks:deliveries:${status}:${targetId}:${offset}`,

	adminWebhooksServers: () => 'admin:webhooks:servers',

	adminJobs: () => 'admin:jobs',

	adminJobRuns: (jobId: string) => `admin:jobs:runs:${jobId}`,

	adminBackups: () => 'admin:backups',
	adminBackupsS3: () => 'admin:backups-s3',
	adminSeerrIntegration: () => 'admin:integrations:seerr',
	adminSeerrInboundWebhook: () => 'admin:integrations:seerr:inbound-webhook',
	adminServerIntegrations: () => 'admin:integrations:servers',
	adminServerInboundWebhook: (sourceType: string, sourceInstanceId: string) =>
		`admin:integrations:servers:inbound-webhook:${sourceType}:${sourceInstanceId}`,
	adminServerCompanionPlugin: (sourceType: string, sourceInstanceId: string) =>
		`admin:integrations:servers:companion-plugin:${sourceType}:${sourceInstanceId}`,
	adminRequestsSummary: () => 'admin:requests:summary',
	adminRequestsList: (filterSig: string) => `admin:requests:list:${filterSig}`,
	adminRequestDetail: (id: string) => `admin:requests:detail:${id}`,
	adminIssuesSummary: () => 'admin:issues:summary',
	adminIssuesList: (filterSig: string) => `admin:issues:list:${filterSig}`,
	adminIssueDetail: (id: string) => `admin:issues:detail:${id}`,
	adminNotificationsPolicy: () => 'admin:notifications:policy',
	accountNotificationPreferences: () => 'account:notifications:preferences',
	selfLinkOptions: () => 'auth:self-link-options'
} as const;
