import type {
	RequestFunnelRange,
	RequestFunnelStagesDto,
	TimeToFirstPlayBucketDto
} from '$api/types';

export type FunnelAudienceScope = 'anyone' | 'requester';

export interface FunnelStepItem {
	key: 'requested' | 'available' | 'started' | 'completed';
	label: string;
	count: number;
	barPercent: number;
	rateText: string | null;
	colorClass: string;
}

const SECONDS_PER_MINUTE = 60;
const SECONDS_PER_HOUR = 3_600;
const SECONDS_PER_DAY = 86_400;

/** Formats a time-to-first-play duration in seconds into a concise technical readout (or `—` when null). */
export function formatFunnelDuration(seconds: number | null | undefined): string {
	if (seconds == null || !Number.isFinite(seconds) || seconds < 0) return '—';
	const totalSec = Math.floor(seconds);
	if (totalSec < SECONDS_PER_MINUTE) return '< 1m';
	if (totalSec < SECONDS_PER_HOUR) {
		return `${Math.floor(totalSec / SECONDS_PER_MINUTE)}m`;
	}
	if (totalSec < SECONDS_PER_DAY) {
		const hours = Math.floor(totalSec / SECONDS_PER_HOUR);
		const minutes = Math.floor((totalSec % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE);
		return minutes > 0 ? `${hours}h ${minutes}m` : `${hours}h`;
	}
	const days = Math.floor(totalSec / SECONDS_PER_DAY);
	const hours = Math.floor((totalSec % SECONDS_PER_DAY) / SECONDS_PER_HOUR);
	if (days < 7 && hours > 0) {
		return `${days}d ${hours}h`;
	}
	return `${days.toLocaleString('en-US')}d`;
}

/** Formats a funnel percentage cleanly (`—` for null, whole numbers without `.0`, `<1%` for sub-1% positive shares). */
export function formatFunnelPercent(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value)) return '—';
	if (value <= 0) return '0%';
	if (value < 1) return '<1%';
	const rounded = Math.round(value * 10) / 10;
	return Number.isInteger(rounded) ? `${rounded.toFixed(0)}%` : `${rounded.toFixed(1)}%`;
}

/** Human-readable description of a Request-to-Play funnel window. */
export function formatFunnelRangeLabel(range: RequestFunnelRange): string {
	switch (range) {
		case '30d':
			return 'Last 30 days';
		case '90d':
			return 'Last 90 days';
		case '365d':
			return 'Last 365 days';
		case 'all':
			return 'All time';
	}
}

/** Maps a Time-to-First-Play bucket key to Miru's non-status chart palette (never stream-decision colors). */
export function bucketBarColorClass(key: TimeToFirstPlayBucketDto['key']): string {
	switch (key) {
		case 'under_24h':
			return 'bg-chart-2';
		case '1_to_7d':
			return 'bg-chart-1';
		case '8_to_30d':
			return 'bg-chart-3';
		case 'over_30d':
			return 'bg-chart-4';
		case 'never_watched':
			return 'bg-fg-muted/45';
	}
}

/** Builds the 4 monotonic conversion steps (`Requested → Available → Started → Completed`) for the chosen audience scope. */
export function buildFunnelSteps(
	stages: RequestFunnelStagesDto,
	scope: FunnelAudienceScope
): FunnelStepItem[] {
	const total = stages.requestedCount;
	const barPct = (count: number): number => {
		if (total <= 0 || count <= 0) return 0;
		return Math.min(100, (count / total) * 100);
	};

	const startedCount = scope === 'anyone' ? stages.startedByAnyoneCount : stages.startedByRequesterCount;
	const completedCount =
		scope === 'anyone' ? stages.completedByAnyoneCount : stages.completedByRequesterCount;
	const startedRate =
		scope === 'anyone' ? stages.watchedByAnyoneRatePercent : stages.watchedByRequesterRatePercent;
	const completedRate =
		scope === 'anyone' ? stages.completedByAnyoneRatePercent : stages.completedByRequesterRatePercent;

	return [
		{
			key: 'requested',
			label: 'Requested',
			count: stages.requestedCount,
			barPercent: total > 0 ? 100 : 0,
			rateText: null,
			colorClass: 'bg-chart-4'
		},
		{
			key: 'available',
			label: 'Available',
			count: stages.availableCount,
			barPercent: barPct(stages.availableCount),
			rateText:
				stages.availableRatePercent != null
					? `${formatFunnelPercent(stages.availableRatePercent)} of requested`
					: null,
			colorClass: 'bg-chart-3'
		},
		{
			key: 'started',
			label: 'Started',
			count: startedCount,
			barPercent: barPct(startedCount),
			rateText: startedRate != null ? `${formatFunnelPercent(startedRate)} of available` : null,
			colorClass: 'bg-chart-1'
		},
		{
			key: 'completed',
			label: 'Completed',
			count: completedCount,
			barPercent: barPct(completedCount),
			rateText: completedRate != null ? `${formatFunnelPercent(completedRate)} of available` : null,
			colorClass: 'bg-chart-2'
		}
	];
}

/** Splits a space-delimited formatted numeric string (e.g. `"1.2 TB"`) into value + unit parts. */
export function splitFormattedUnit(formatted: string): { value: string; unit: string } {
	const idx = formatted.indexOf(' ');
	if (idx === -1) return { value: formatted, unit: '' };
	return { value: formatted.slice(0, idx), unit: formatted.slice(idx + 1) };
}

/** Resolves a linked Seerr requester's Miru profile route, or `null` when unmatched. */
export function requesterProfileHref(item: {
	miruAccountId?: string | null;
	miruUserId?: string | null;
	requesterMatched: boolean;
}): string | null {
	if (!item.requesterMatched) return null;
	const target = item.miruAccountId ?? item.miruUserId;
	return target ? `/users/${encodeURIComponent(target)}` : null;
}

const REQUESTER_KEY_PREFIXES = ['account:', 'user:', 'seerr:', 'silo:'] as const;

/** Builds an admin `/requests` drill-down link for a requester row, or `null` when no usable ID exists. */
export function requesterRequestsHref(item: {
	requesterKey: string;
	displayName: string;
	miruAccountId?: string | null;
	miruUserId?: string | null;
}): string | null {
	let rawId = item.miruAccountId?.trim() || item.miruUserId?.trim() || '';
	if (!rawId) {
		const key = item.requesterKey.trim();
		if (!key || key.toLowerCase() === 'unknown') return null;
		const lowerKey = key.toLowerCase();
		const matchedPrefix = REQUESTER_KEY_PREFIXES.find((prefix) => lowerKey.startsWith(prefix));
		rawId = matchedPrefix ? key.slice(matchedPrefix.length).trim() : '';
	}
	if (!rawId) return null;
	const displayName = item.displayName.trim();
	const nameParam = displayName ? `&requesterName=${encodeURIComponent(displayName)}` : '';
	return `/requests?view=all&requesterId=${encodeURIComponent(rawId)}${nameParam}`;
}
