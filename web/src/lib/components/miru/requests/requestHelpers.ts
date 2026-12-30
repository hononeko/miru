import type {
	MediaRequestQueueCountsDto,
	MediaRequestDownloadDto,
	MediaRequestItemDto,
	MediaRequestQueueSort,
	MediaRequestQueueViewFilter,
	MediaRequestSourceInfoDto
} from '$api/types';
import type { BadgeTone } from '$components/ui/badgeTones';
import { formatBytes } from '$lib/format/numbers';
import { safeHttpUrl } from '$lib/utils';

export type RequestDecisionKind = 'approve' | 'decline' | 'retry' | 'cancel';

export type RequestDecisionResult =
	| { ok: true; item?: MediaRequestItemDto }
	| { ok: false; error: string };

/** Undo delay in milliseconds before dispatching an inline or drawer Approve decision upstream. */
export const APPROVE_UNDO_DELAY_MS = 3_000;

export interface RequestStatusDisplay {
	label: string;
	tone: BadgeTone;
	pulse: boolean;
}

export const REQUEST_VIEW_TABS: ReadonlyArray<{
	value: MediaRequestQueueViewFilter;
	label: string;
	countKey: 'needsApproval' | 'inProgress' | 'failed' | 'done' | 'total';
}> = [
	{ value: 'needs_approval', label: 'Pending', countKey: 'needsApproval' },
	{ value: 'in_progress', label: 'In Progress', countKey: 'inProgress' },
	{ value: 'failed', label: 'Failed', countKey: 'failed' },
	{ value: 'done', label: 'Done', countKey: 'done' },
	{ value: 'all', label: 'All', countKey: 'total' }
];

export const REQUEST_SORT_OPTIONS: ReadonlyArray<{
	value: MediaRequestQueueSort;
	label: string;
}> = [
	{ value: 'requested_desc', label: 'Newest requested' },
	{ value: 'updated_desc', label: 'Recently updated' }
];

export function isRequestViewFilter(value: string | null | undefined): value is MediaRequestQueueViewFilter {
	switch (value) {
		case 'needs_approval':
		case 'in_progress':
		case 'failed':
		case 'done':
		case 'all':
			return true;
		default:
			return false;
	}
}

export function isRequestSort(value: string | null | undefined): value is MediaRequestQueueSort {
	switch (value) {
		case 'requested_desc':
		case 'updated_desc':
			return true;
		default:
			return false;
	}
}

export function formatRequestStatus(
	requestStatus: string,
	mediaStatus: string
): RequestStatusDisplay {
	const req = requestStatus.trim().toLowerCase();
	const media = mediaStatus.trim().toLowerCase();

	if (req === 'pending') {
		return { label: 'Pending Approval', tone: 'warning', pulse: false };
	}
	if (req === 'failed') {
		return { label: 'Failed', tone: 'danger', pulse: false };
	}
	if (req === 'declined') {
		return { label: 'Declined', tone: 'neutral', pulse: false };
	}
	if (req === 'cancelled') {
		return { label: 'Cancelled', tone: 'neutral', pulse: false };
	}
	if (media === 'partially_available') {
		return { label: 'Partially Available', tone: 'accent', pulse: false };
	}
	if (req === 'completed' || media === 'available') {
		return { label: 'Available', tone: 'success', pulse: false };
	}
	if (req === 'downloading' || media === 'downloading') {
		return { label: 'Downloading', tone: 'accent', pulse: false };
	}
	if (req === 'queued') {
		return { label: 'Queued', tone: 'accent', pulse: false };
	}
	if (media === 'processing') {
		return { label: 'Processing', tone: 'accent', pulse: false };
	}
	if (req === 'approved') {
		return { label: 'Approved', tone: 'primary', pulse: false };
	}
	return { label: 'Requested', tone: 'neutral', pulse: false };
}

export function formatSourceTypeLabel(sourceType: string): string {
	switch (sourceType.trim().toLowerCase()) {
		case 'silo':
			return 'Silo';
		case 'seerr':
			return 'Seerr';
		default:
			return sourceType.trim() || 'Request source';
	}
}

export function formatSourceActionLabel(sourceType: string, displayName?: string | null): string {
	const base = formatSourceTypeLabel(sourceType);
	const trimmed = displayName?.trim();
	if (trimmed && trimmed.toLowerCase() !== base.toLowerCase()) {
		return `Open in ${trimmed}`;
	}
	return `Open in ${base}`;
}

export function formatSeasonSummary(seasons: ReadonlyArray<number>): string | null {
	if (!seasons || seasons.length === 0) return null;
	const unique = [...new Set(seasons.filter((s) => Number.isFinite(s) && s >= 0))].sort((a, b) => a - b);
	if (unique.length === 0) return null;
	if (unique.length === 1) return `Season ${unique[0]}`;
	const ranges: string[] = [];
	let start = unique[0];
	let prev = unique[0];
	for (let i = 1; i < unique.length; i++) {
		const cur = unique[i];
		if (cur === prev + 1) {
			prev = cur;
		} else {
			ranges.push(start === prev ? `${start}` : `${start}–${prev}`);
			start = cur;
			prev = cur;
		}
	}
	ranges.push(start === prev ? `${start}` : `${start}–${prev}`);
	return `Seasons ${ranges.join(', ')}`;
}

export function formatDownloadPhaseLabel(phase: string): string {
	switch (phase.trim().toLowerCase()) {
		case 'downloading':
			return 'Downloading';
		case 'importing':
			return 'Importing';
		case 'queued':
			return 'Queued';
		case 'paused':
			return 'Paused';
		case 'warning':
			return 'Download warning';
		case 'failed':
			return 'Download failed';
		default:
			return phase.trim() || 'In progress';
	}
}

export function formatDownloadMetrics(download: MediaRequestDownloadDto | null | undefined): string | null {
	if (!download) return null;
	const parts: string[] = [];
	if (typeof download.percent === 'number' && Number.isFinite(download.percent)) {
		parts.push(`${Math.max(0, Math.min(100, Math.round(download.percent)))}%`);
	}
	if (
		typeof download.bytesLeft === 'number' &&
		Number.isFinite(download.bytesLeft) &&
		download.bytesLeft > 0
	) {
		parts.push(`${formatBytes(download.bytesLeft)} left`);
	} else if (
		typeof download.bytesTotal === 'number' &&
		Number.isFinite(download.bytesTotal) &&
		download.bytesTotal > 0
	) {
		parts.push(formatBytes(download.bytesTotal));
	}
	return parts.length > 0 ? parts.join(' · ') : null;
}

export function formatDownloadSummary(download: MediaRequestDownloadDto | null | undefined): string | null {
	if (!download) return null;
	const phase = formatDownloadPhaseLabel(download.phase);
	const metrics = formatDownloadMetrics(download);
	return metrics ? `${phase} · ${metrics}` : phase;
}

export function selectSmartLandingView(
	counts: Pick<MediaRequestQueueCountsDto, 'needsApproval' | 'inProgress' | 'failed' | 'total'>
): MediaRequestQueueViewFilter {
	if (counts.needsApproval > 0) return 'needs_approval';
	if (counts.failed > 0) return 'failed';
	if (counts.inProgress > 0) return 'in_progress';
	if (counts.total > 0) return 'all';
	return 'needs_approval';
}

export function latestSyncTimestampMs(
	sources: ReadonlyArray<Pick<MediaRequestSourceInfoDto, 'lastSyncedAtMs'>>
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

export function formatTargetStatus(status: string): { label: string; tone: BadgeTone } {
	const normalized = status.trim().toLowerCase().replace(/[\s-]+/g, '_');
	switch (normalized) {
		case 'available':
			return { label: 'Available', tone: 'success' };
		case 'completed':
			return { label: 'Completed', tone: 'success' };
		case 'downloading':
			return { label: 'Downloading', tone: 'accent' };
		case 'queued':
			return { label: 'Queued', tone: 'accent' };
		case 'processing':
			return { label: 'Processing', tone: 'accent' };
		case 'partially_available':
			return { label: 'Partially Available', tone: 'accent' };
		case 'pending':
		case 'requested':
			return { label: 'Pending', tone: 'warning' };
		case 'failed':
		case 'error':
			return { label: 'Failed', tone: 'danger' };
		case 'declined':
			return { label: 'Declined', tone: 'neutral' };
		case 'cancelled':
		case 'canceled':
			return { label: 'Cancelled', tone: 'neutral' };
		default: {
			const clean = normalized.replace(/_/g, ' ').trim();
			if (!clean) return { label: 'Unknown', tone: 'neutral' };
			return { label: clean.charAt(0).toUpperCase() + clean.slice(1), tone: 'neutral' };
		}
	}
}

export function formatEventTypeLabel(type: string): string {
	const normalized = type.trim().toLowerCase().replace(/[\s-]+/g, '_');
	switch (normalized) {
		case 'created':
		case 'requested':
			return 'Requested';
		case 'approved':
		case 'status_approved':
			return 'Approved';
		case 'declined':
		case 'status_declined':
			return 'Declined';
		case 'cancelled':
		case 'canceled':
		case 'status_cancelled':
		case 'status_canceled':
			return 'Cancelled';
		case 'retried':
		case 'status_retried':
			return 'Retried';
		case 'queued':
		case 'status_queued':
			return 'Queued for download';
		case 'downloading':
		case 'status_downloading':
			return 'Download started';
		case 'processing':
		case 'status_processing':
			return 'Processing';
		case 'partially_available':
		case 'status_partially_available':
			return 'Partially available';
		case 'available':
		case 'completed':
		case 'status_available':
		case 'status_completed':
			return 'Available in library';
		case 'failed':
		case 'status_failed':
			return 'Request failed';
		case 'status_changed':
			return 'Status changed';
		default: {
			const stripped = normalized.replace(/^status_/, '').replace(/_/g, ' ').trim();
			if (!stripped) return 'Event';
			return stripped.charAt(0).toUpperCase() + stripped.slice(1);
		}
	}
}

export function formatTimelineActor(
	actorUsername: string | null | undefined,
	eventType: string,
	requesterDisplayName: string
): string | null {
	const actor = actorUsername?.trim();
	if (!actor) return null;
	const normType = eventType.trim().toLowerCase();
	const requester = requesterDisplayName.trim();
	if (
		(normType === 'created' || normType === 'requested') &&
		requester.length > 0 &&
		requester.toLowerCase() !== actor.toLowerCase()
	) {
		return `${requester} (${actor})`;
	}
	return actor;
}

export function requesterProfileHref(
	item: Pick<MediaRequestItemDto, 'miruAccountId' | 'miruUserId' | 'requesterMatched'>
): string | null {
	if (!item.requesterMatched) return null;
	const target = item.miruAccountId ?? item.miruUserId;
	return target ? `/users/${encodeURIComponent(target)}` : null;
}

export function safeRequestExternalUrl(url: string | null | undefined): string | null {
	return safeHttpUrl(url);
}

export function hasDecision(
	item: Pick<MediaRequestItemDto, 'availableDecisions'>,
	kind: RequestDecisionKind
): boolean {
	return item.availableDecisions.includes(kind);
}

export function readOnlyReasonForSource(
	sourceType: string,
	supportsDecisions = true,
	triageDisabledByAdmin = false
): string {
	if (triageDisabledByAdmin) {
		return 'Inline triage actions are disabled by server configuration (MEDIA_REQUESTS_ALLOW_TRIAGE=false). Requests stay visible in view-only mode.';
	}
	const normalized = sourceType.trim().toLowerCase();
	if (!supportsDecisions) {
		if (normalized === 'silo') {
			return 'Silo requests are view-only in Miru. Manage approvals and changes directly in Silo.';
		}
		return 'This request source is view-only in Miru. Manage requests directly in the upstream app.';
	}
	if (normalized === 'silo') {
		return 'Your Silo API key is read-only. Switch to an unscoped admin API key in Admin → Servers to manage requests from Miru.';
	}
	return 'This request source is connected in read-only mode. Update its credentials in Admin to manage requests from Miru.';
}

export function sourceSettingsHref(source: Pick<MediaRequestSourceInfoDto, 'sourceType'>): string {
	return source.sourceType.trim().toLowerCase() === 'seerr'
		? '/admin#integrations'
		: '/admin#servers';
}

export function unconfiguredSourceHref(providerType: string): string {
	return providerType.trim().toLowerCase() === 'seerr'
		? '/admin#integrations'
		: '/admin#servers';
}

export function buildSourceFilterKey(sourceType: string, sourceInstanceId: string): string {
	return `${sourceType}:${sourceInstanceId}`;
}
