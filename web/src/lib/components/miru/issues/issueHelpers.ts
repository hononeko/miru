import type {
	ReportedIssueCountsDto,
	ReportedIssueDetailResponse,
	ReportedIssueItemDto,
	ReportedIssueListResponse,
	ReportedIssueSourceInfoDto,
	ReportedIssueSubtitleDto,
	ReportedIssueVersionDto
} from '$api/types';
import type { BadgeTone } from '$components/ui/badgeTones';
import { safeHttpUrl } from '$lib/utils';

export type IssueDecisionKind = 'resolve' | 'dismiss' | 'reopen' | 'reply';

export type IssueDecisionResult =
	| { ok: true; detail: ReportedIssueDetailResponse }
	| { ok: false; error: string };

export type IssueStatusFilter = 'open' | 'resolved' | 'dismissed' | 'all';
export type IssueCategoryFilter =
	| 'all'
	| 'video'
	| 'audio'
	| 'subtitles'
	| 'metadata'
	| 'version'
	| 'other';
export type IssueSort = 'reported_desc' | 'updated_desc';

export interface IssueStatusDisplay {
	label: string;
	tone: BadgeTone;
}

export const ISSUE_STATUS_TABS: ReadonlyArray<{
	value: IssueStatusFilter;
	label: string;
	countKey: keyof Pick<
		ReportedIssueCountsDto,
		'openCount' | 'resolvedCount' | 'dismissedCount' | 'totalCount'
	>;
}> = [
	{ value: 'open', label: 'Open', countKey: 'openCount' },
	{ value: 'resolved', label: 'Resolved', countKey: 'resolvedCount' },
	{ value: 'dismissed', label: 'Dismissed', countKey: 'dismissedCount' },
	{ value: 'all', label: 'All', countKey: 'totalCount' }
];

export const ISSUE_CATEGORY_OPTIONS: ReadonlyArray<{
	value: IssueCategoryFilter;
	label: string;
}> = [
	{ value: 'all', label: 'All categories' },
	{ value: 'video', label: 'Video' },
	{ value: 'audio', label: 'Audio' },
	{ value: 'subtitles', label: 'Subtitles' },
	{ value: 'metadata', label: 'Metadata' },
	{ value: 'version', label: 'Version' },
	{ value: 'other', label: 'Other' }
];

export const ISSUE_SORT_OPTIONS: ReadonlyArray<{
	value: IssueSort;
	label: string;
}> = [
	{ value: 'reported_desc', label: 'Newest reported' },
	{ value: 'updated_desc', label: 'Recently updated' }
];

export function isIssueStatusFilter(value: string | null | undefined): value is IssueStatusFilter {
	switch (value) {
		case 'open':
		case 'resolved':
		case 'dismissed':
		case 'all':
			return true;
		default:
			return false;
	}
}

export function isIssueCategoryFilter(value: string | null | undefined): value is IssueCategoryFilter {
	switch (value) {
		case 'all':
		case 'video':
		case 'audio':
		case 'subtitles':
		case 'metadata':
		case 'version':
		case 'other':
			return true;
		default:
			return false;
	}
}

export function isIssueSort(value: string | null | undefined): value is IssueSort {
	switch (value) {
		case 'reported_desc':
		case 'updated_desc':
			return true;
		default:
			return false;
	}
}

export function formatIssueStatus(status: string): IssueStatusDisplay {
	switch (status.trim().toLowerCase()) {
		case 'open':
			return { label: 'Open', tone: 'warning' };
		case 'resolved':
			return { label: 'Resolved', tone: 'success' };
		case 'dismissed':
			return { label: 'Dismissed', tone: 'neutral' };
		default:
			return { label: status.trim() || 'Unknown', tone: 'neutral' };
	}
}

export function formatIssueCategoryLabel(category: string): string {
	switch (category.trim().toLowerCase()) {
		case 'video':
			return 'Video';
		case 'audio':
			return 'Audio';
		case 'subtitles':
			return 'Subtitles';
		case 'metadata':
			return 'Metadata';
		case 'version':
			return 'Version';
		case 'other':
			return 'Other';
		default: {
			const clean = category.trim().replace(/_/g, ' ');
			return clean ? clean.charAt(0).toUpperCase() + clean.slice(1) : 'Other';
		}
	}
}

export function formatIssueMediaTypeLabel(mediaType: string): string {
	switch (mediaType.trim().toLowerCase()) {
		case 'movie':
			return 'Movie';
		case 'show':
		case 'tv':
			return 'TV Show';
		case 'season':
			return 'Season';
		case 'episode':
			return 'Episode';
		default: {
			const clean = mediaType.trim().replace(/_/g, ' ');
			return clean ? clean.charAt(0).toUpperCase() + clean.slice(1) : 'Media';
		}
	}
}

export function formatIssueEpisodeLabel(
	item: Pick<ReportedIssueItemDto, 'seasonNumber' | 'episodeNumber' | 'episodeTitle'>
): string | null {
	const s = item.seasonNumber != null && item.seasonNumber >= 0
		? `S${String(item.seasonNumber).padStart(2, '0')}`
		: null;
	const e = item.episodeNumber != null && item.episodeNumber > 0
		? `E${String(item.episodeNumber).padStart(2, '0')}`
		: null;
	const code = s && e ? `${s}${e}` : s ? `Season ${item.seasonNumber}` : e ? `Episode ${item.episodeNumber}` : null;
	const epTitle = item.episodeTitle?.trim() || null;
	if (code && epTitle) return `${code} · ${epTitle}`;
	return code ?? epTitle;
}

export function formatIssueSourceTypeLabel(sourceType: string): string {
	switch (sourceType.trim().toLowerCase()) {
		case 'silo':
			return 'Silo';
		case 'seerr':
			return 'Seerr';
		default:
			return sourceType.trim() || 'Source';
	}
}

export function formatIssueSourceActionLabel(sourceType: string, displayName?: string | null): string {
	const base = formatIssueSourceTypeLabel(sourceType);
	const trimmed = displayName?.trim();
	if (trimmed && trimmed.toLowerCase() !== base.toLowerCase()) {
		return `Open in ${trimmed}`;
	}
	return `Open in ${base}`;
}

export function formatIssueActivityKind(kind: string): string {
	const normalized = kind.trim().toLowerCase().replace(/[\s-]+/g, '_');
	switch (normalized) {
		case 'comment':
		case 'reply':
			return 'Comment';
		case 'report':
		case 'reported':
		case 'report_added':
		case 'created':
			return 'Reported';
		case 'status':
		case 'status_changed':
		case 'status_change':
			return 'Status changed';
		case 'resolved':
			return 'Resolved';
		case 'dismissed':
			return 'Dismissed';
		case 'reopened':
			return 'Reopened';
		case 'note':
		case 'internal_note':
			return 'Note';
		default: {
			const clean = normalized.replace(/_/g, ' ').trim();
			return clean ? clean.charAt(0).toUpperCase() + clean.slice(1) : 'Update';
		}
	}
}

export function formatIssueAuthorRole(role: string | null | undefined): string | null {
	const normalized = role?.trim().toLowerCase();
	if (!normalized) return null;
	switch (normalized) {
		case 'admin':
		case 'administrator':
			return 'Admin';
		case 'user':
		case 'viewer':
		case 'member':
			return 'Viewer';
		case 'system':
			return 'System';
		default:
			return normalized.charAt(0).toUpperCase() + normalized.slice(1);
	}
}

export function formatIssuePlayMethod(raw: string | null | undefined): string | null {
	const normalized = raw?.trim().toLowerCase();
	if (!normalized) return null;
	if (normalized === 'direct_play' || normalized === 'directplay') return 'Direct Play';
	if (normalized === 'direct_stream' || normalized === 'directstream' || normalized === 'copy') {
		return 'Direct Stream';
	}
	if (normalized === 'transcode') return 'Transcode';
	if (normalized === 'remux') return 'Remux';
	return normalized
		.split(/[\s_-]+/)
		.filter(Boolean)
		.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
		.join(' ');
}

export function formatAdaptationReason(reason: string): string {
	const clean = reason.trim().replace(/[_-]+/g, ' ');
	if (!clean) return reason;
	return clean.charAt(0).toUpperCase() + clean.slice(1);
}

export function formatIssueVersionSummary(
	version: ReportedIssueVersionDto | null | undefined
): string | null {
	if (!version) return null;
	const parts = [
		version.label?.trim(),
		version.edition?.trim(),
		version.resolution?.trim()?.toUpperCase(),
		version.videoCodec?.trim()?.toUpperCase(),
		version.hdr ? 'HDR' : null
	].filter(Boolean);
	return parts.length > 0 ? parts.join(' · ') : null;
}

export function formatIssueSubtitleSummary(
	subtitle: ReportedIssueSubtitleDto | null | undefined
): string | null {
	if (!subtitle) return null;
	const parts = [
		subtitle.language?.trim(),
		subtitle.codec?.trim()?.toUpperCase() || subtitle.format?.trim()?.toUpperCase(),
		subtitle.source?.trim(),
		subtitle.delivery?.trim(),
		subtitle.forced ? 'Forced' : null,
		subtitle.hearingImpaired ? 'SDH' : null
	].filter(Boolean);
	return parts.length > 0 ? parts.join(' · ') : null;
}

export function issueReporterHref(
	item: Pick<ReportedIssueItemDto, 'miruAccountId' | 'miruUserId' | 'reporterMatched'>
): string | null {
	if (!item.reporterMatched) return null;
	const target = item.miruAccountId ?? item.miruUserId;
	return target ? `/users/${encodeURIComponent(target)}` : null;
}

export function safeIssueExternalUrl(url: string | null | undefined): string | null {
	return safeHttpUrl(url);
}

export function latestIssueSyncTimestampMs(
	sources: ReadonlyArray<Pick<ReportedIssueSourceInfoDto, 'lastSyncedAtMs'>>
): number | null {
	let latest: number | null = null;
	for (const src of sources) {
		const ts = src.lastSyncedAtMs;
		if (typeof ts === 'number' && Number.isFinite(ts) && (latest === null || ts > latest)) {
			latest = ts;
		}
	}
	return latest;
}

export function sourceSettingsHref(
	source: Pick<ReportedIssueSourceInfoDto, 'sourceType'>
): string {
	return source.sourceType.trim().toLowerCase() === 'seerr'
		? '/admin?section=integrations'
		: '/admin#servers';
}

export function buildIssueSourceFilterKey(
	sourceType: string,
	serverId?: string | null
): string {
	const normType = sourceType.trim().toLowerCase();
	const normServerId = serverId?.trim();
	return normServerId ? `${normType}:${normServerId}` : normType;
}

export function parseIssueSourceFilterKey(filterKey: string): {
	source: string | null;
	serverId: string | null;
} {
	if (!filterKey || filterKey === 'all') {
		return { source: null, serverId: null };
	}
	const sep = filterKey.indexOf(':');
	if (sep <= 0) {
		return { source: filterKey.trim().toLowerCase() || null, serverId: null };
	}
	return {
		source: filterKey.slice(0, sep).trim().toLowerCase() || null,
		serverId: filterKey.slice(sep + 1).trim() || null
	};
}

export function isTvIssueMediaType(mediaType: string): boolean {
	const norm = mediaType.trim().toLowerCase();
	return norm === 'tv' || norm === 'show' || norm === 'season' || norm === 'episode';
}

export function hasIssueDecision(
	item: Pick<ReportedIssueItemDto, 'allowedDecisions'> | null | undefined,
	kind: IssueDecisionKind
): boolean {
	return Boolean(item?.allowedDecisions?.includes(kind));
}

export interface IssueListMutationFilters {
	status: IssueStatusFilter;
	source: string;
	serverId: string;
	category: IssueCategoryFilter;
	q: string;
	sort: IssueSort;
	page: number;
	pageSize: number;
}

type CanonicalIssueStatusBucket = 'open' | 'resolved' | 'dismissed';

function normalizeIssueStatusBucket(
	status: string | null | undefined
): CanonicalIssueStatusBucket | null {
	switch (status?.trim().toLowerCase()) {
		case 'open':
			return 'open';
		case 'resolved':
			return 'resolved';
		case 'dismissed':
			return 'dismissed';
		default:
			return null;
	}
}

function compareReportedIssuesForSort(
	a: ReportedIssueItemDto,
	b: ReportedIssueItemDto,
	sort: IssueSort
): number {
	const primary =
		sort === 'updated_desc' ? b.updatedAtMs - a.updatedAtMs : b.reportedAtMs - a.reportedAtMs;
	if (primary !== 0) return primary;
	if (b.id > a.id) return 1;
	if (b.id < a.id) return -1;
	return 0;
}

function itemMatchesNonStatusFilters(
	item: ReportedIssueItemDto,
	filters: IssueListMutationFilters
): boolean {
	if (filters.q.trim().length > 0) return false;
	const normSource = filters.source.trim().toLowerCase();
	if (normSource) {
		const matchesPrimary = item.sourceType.trim().toLowerCase() === normSource;
		const matchesMirror = item.mirroredSources.some(
			(mirror) => mirror.sourceType.trim().toLowerCase() === normSource
		);
		if (!matchesPrimary && !matchesMirror) return false;
	}
	const normServerId = filters.serverId.trim();
	if (normServerId && item.serverId !== normServerId) return false;
	if (
		filters.category !== 'all' &&
		item.category.trim().toLowerCase() !== filters.category
	) {
		return false;
	}
	return true;
}

function adjustIssueCounts(
	counts: ReportedIssueCountsDto,
	fromStatus: CanonicalIssueStatusBucket,
	toStatus: CanonicalIssueStatusBucket
): ReportedIssueCountsDto {
	let openCount = counts.openCount;
	let resolvedCount = counts.resolvedCount;
	let dismissedCount = counts.dismissedCount;
	if (fromStatus === 'open') openCount = Math.max(0, openCount - 1);
	else if (fromStatus === 'resolved') resolvedCount = Math.max(0, resolvedCount - 1);
	else dismissedCount = Math.max(0, dismissedCount - 1);

	if (toStatus === 'open') openCount += 1;
	else if (toStatus === 'resolved') resolvedCount += 1;
	else dismissedCount += 1;

	return {
		openCount,
		resolvedCount,
		dismissedCount,
		totalCount: openCount + resolvedCount + dismissedCount
	};
}

/**
 * Applies a server-confirmed issue mutation (`resolve`, `dismiss`, `reopen`, or `reply`) directly
 * to the currently rendered queue payload so the list and tab counts reflect the update on the
 * same frame while a background query invalidation reconciles authoritative server pagination.
 */
export function applyReportedIssueMutationToList(
	current: ReportedIssueListResponse,
	updatedItem: ReportedIssueItemDto,
	previousStatus: string | null | undefined,
	filters: IssueListMutationFilters
): ReportedIssueListResponse {
	const nextStatus = normalizeIssueStatusBucket(updatedItem.status);
	const belongsInStatusTab =
		filters.status === 'all' || (nextStatus !== null && filters.status === nextStatus);
	const existingIdx = current.items.findIndex((candidate) => candidate.id === updatedItem.id);
	const existingItem = existingIdx >= 0 ? current.items[existingIdx] : null;
	const matchesFilters = itemMatchesNonStatusFilters(updatedItem, filters);

	let nextItems = current.items;
	let nextTotalCount = current.totalCount;

	if (existingIdx >= 0) {
		if (belongsInStatusTab) {
			nextItems = current.items.map((candidate, idx) =>
				idx === existingIdx ? updatedItem : candidate
			);
			if (filters.sort === 'updated_desc') {
				nextItems = [...nextItems].sort((a, b) =>
					compareReportedIssuesForSort(a, b, filters.sort)
				);
			}
		} else {
			nextItems = current.items.filter((_, idx) => idx !== existingIdx);
			nextTotalCount = Math.max(0, current.totalCount - 1);
		}
	} else if (belongsInStatusTab && filters.page === 1 && matchesFilters) {
		nextItems = [...current.items, updatedItem]
			.sort((a, b) => compareReportedIssuesForSort(a, b, filters.sort))
			.slice(0, filters.pageSize);
		nextTotalCount = current.totalCount + 1;
	}

	const effectivePrevStatus = normalizeIssueStatusBucket(existingItem?.status ?? previousStatus);
	const shouldAdjustCounts =
		effectivePrevStatus !== null &&
		nextStatus !== null &&
		effectivePrevStatus !== nextStatus &&
		(existingItem !== null || (belongsInStatusTab && matchesFilters));

	const nextCounts = shouldAdjustCounts
		? adjustIssueCounts(current.counts, effectivePrevStatus, nextStatus)
		: current.counts;

	if (
		nextItems === current.items &&
		nextTotalCount === current.totalCount &&
		nextCounts === current.counts
	) {
		return current;
	}

	return {
		...current,
		items: nextItems,
		totalCount: nextTotalCount,
		counts: nextCounts
	};
}
