import type {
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
	{ value: 'needs_approval', label: 'Needs Approval', countKey: 'needsApproval' },
	{ value: 'in_progress', label: 'In Progress', countKey: 'inProgress' },
	{ value: 'failed', label: 'Failed', countKey: 'failed' },
	{ value: 'done', label: 'Completed & Closed', countKey: 'done' },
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
	if (req === 'completed' || media === 'available') {
		return { label: 'Available', tone: 'success', pulse: false };
	}
	if (media === 'partially_available') {
		return { label: 'Partially Available', tone: 'accent', pulse: false };
	}
	if (media === 'downloading') {
		return { label: 'Downloading', tone: 'accent', pulse: true };
	}
	if (media === 'processing') {
		return { label: 'Processing', tone: 'accent', pulse: true };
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

export function formatDownloadSummary(download: MediaRequestDownloadDto | null | undefined): string | null {
	if (!download) return null;
	const parts: string[] = [formatDownloadPhaseLabel(download.phase)];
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
	return parts.join(' · ');
}

export function formatEventTypeLabel(type: string): string {
	const normalized = type.trim().replace(/[_-]+/g, ' ');
	if (!normalized) return 'Event';
	return normalized.charAt(0).toUpperCase() + normalized.slice(1);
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

export function readOnlyReasonForSource(sourceType: string): string {
	if (sourceType.trim().toLowerCase() === 'silo') {
		return 'Your Silo API key is read-only. Update it in Admin → Servers to an unscoped admin API key to approve, decline, retry, or cancel requests.';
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
