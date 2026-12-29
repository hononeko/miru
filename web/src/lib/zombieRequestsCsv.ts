import type { ZombieRequestItemResponse, ZombieRequestScope } from '$api/types';
import { escapeCsvCell } from '$lib/staleMediaCsv';
import { formatBytes, formatCount } from '$lib/format/numbers';

const CSV_HEADERS = [
	'Title',
	'Year',
	'Type',
	'4K',
	'Resolution',
	'Episodes',
	'Server',
	'Server Type',
	'Size Bytes',
	'Size',
	'Requester',
	'Requester Linked',
	'Requested At',
	'Available At',
	'Days Unwatched',
	'Watch Status',
	'Total Plays',
	'Requester Plays',
	'Source',
	'Request ID',
	'Rating Key'
] as const;

/** Formats a clear human-readable watch status label for a zombie request row. */
export function formatZombieWatchStatus(
	item: Pick<ZombieRequestItemResponse, 'totalPlayCount' | 'requesterPlayCount'>
): string {
	if (item.totalPlayCount === 0) {
		return 'Never watched';
	}
	return `Unwatched by requester (${formatCount(item.totalPlayCount, 'play', 'plays')} by others)`;
}

/** Formats how long a request has been sitting available on disk. */
export function formatZombieAge(daysSinceAvailable: number): string {
	const safeDays = Math.max(0, Math.floor(daysSinceAvailable));
	return formatCount(safeDays, 'day', 'days');
}

/** Serializes zombie request items into an RFC 4180 CSV document with formula-injection neutralization. */
export function buildZombieRequestsCsv(items: ReadonlyArray<ZombieRequestItemResponse>): string {
	const rows: string[] = [CSV_HEADERS.join(',')];
	for (const item of items) {
		const cells = [
			item.title,
			item.year ?? '',
			item.mediaType === 'tv' ? 'TV Show' : 'Movie',
			item.is4k ? 'Yes' : 'No',
			item.videoResolution ?? '',
			item.episodeCount ?? '',
			item.serverName?.trim() || item.serverId,
			item.serverType ?? '',
			item.fileSizeBytes ?? '',
			item.fileSizeBytes != null ? formatBytes(item.fileSizeBytes) : '',
			item.requesterDisplayName,
			item.requesterMatched ? 'Yes' : 'No',
			item.requestedAtMs ? new Date(item.requestedAtMs).toISOString() : '',
			item.availableAtMs ? new Date(item.availableAtMs).toISOString() : '',
			item.daysSinceAvailable,
			formatZombieWatchStatus(item),
			item.totalPlayCount,
			item.requesterPlayCount,
			item.sourceName?.trim() || item.sourceType?.trim() || '',
			item.externalRequestId?.trim() || String(item.requestId),
			item.ratingKey
		];
		rows.push(cells.map((cell) => escapeCsvCell(cell)).join(','));
	}
	return `${rows.join('\r\n')}\r\n`;
}

/** Generates a deterministic filename for a zombie requests CSV export. */
export function zombieRequestsCsvFilename(
	unwatchedDays: number,
	scope: ZombieRequestScope,
	requesterLabel?: string | null
): string {
	const parts = ['miru-zombie-requests', scope, `${unwatchedDays}d`];
	const slug = requesterLabel
		?.trim()
		.toLowerCase()
		.replace(/[^a-z0-9]+/g, '-')
		.replace(/^-+|-+$/g, '');
	if (slug) parts.push(slug);
	return `${parts.join('-')}.csv`;
}
