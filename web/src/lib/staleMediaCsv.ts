import type { StaleMediaItemResponse } from '$api/types';
import { formatBytes } from '$lib/format/numbers';

export type StaleTableSortField = 'title' | 'server' | 'size' | 'added' | 'last_played';
export type StaleSortDirection = 'asc' | 'desc';

export interface StaleServerFallback {
	serverId?: string | null;
	serverName?: string | null;
	serverType?: string | null;
}

export interface ResolvedStaleServerInfo {
	id: string | null;
	name: string;
	type: string | null;
}

const FORMULA_PREFIX_RE = /^[\t\r\n]|^\s*[=+\-@]/;
const CSV_QUOTE_NEEDED_RE = /[",\r\n]/;

/** Resolves a displayable server name, type, and id for a stale media item using section/store fallbacks. */
export function resolveStaleServerInfo(
	item: Pick<StaleMediaItemResponse, 'serverId' | 'serverName' | 'serverType'>,
	fallback?: StaleServerFallback
): ResolvedStaleServerInfo {
	const id = item.serverId?.trim() || fallback?.serverId?.trim() || null;
	const type = item.serverType?.trim() || fallback?.serverType?.trim() || null;
	const name = item.serverName?.trim() || fallback?.serverName?.trim() || id || 'Unknown';
	return { id, name, type };
}

/** Formats the display title shown in the stale media table and cards. */
export function formatStaleDisplayTitle(
	item: Pick<StaleMediaItemResponse, 'title' | 'grandparentTitle'>
): string {
	return item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title;
}

/** Returns a new array of stale items sorted by the chosen table column and direction. */
export function sortStaleMediaItems(
	items: ReadonlyArray<StaleMediaItemResponse>,
	field: StaleTableSortField,
	dir: StaleSortDirection,
	fallback?: StaleServerFallback
): StaleMediaItemResponse[] {
	const factor = dir === 'asc' ? 1 : -1;
	return [...items].sort((a, b) => {
		let cmp = 0;
		switch (field) {
			case 'title':
				cmp = formatStaleDisplayTitle(a).localeCompare(formatStaleDisplayTitle(b), undefined, {
					sensitivity: 'base',
					numeric: true
				});
				break;
			case 'server':
				cmp = resolveStaleServerInfo(a, fallback).name.localeCompare(
					resolveStaleServerInfo(b, fallback).name,
					undefined,
					{ sensitivity: 'base' }
				);
				if (cmp === 0) {
					cmp = formatStaleDisplayTitle(a).localeCompare(formatStaleDisplayTitle(b), undefined, {
						sensitivity: 'base',
						numeric: true
					});
				}
				break;
			case 'size':
				cmp = (a.fileSizeBytes ?? 0) - (b.fileSizeBytes ?? 0);
				if (cmp === 0) cmp = (a.addedAtMs ?? 0) - (b.addedAtMs ?? 0);
				break;
			case 'added':
				cmp = (a.addedAtMs ?? 0) - (b.addedAtMs ?? 0);
				break;
			case 'last_played': {
				const aVal = a.lastPlayedAtMs ?? Number.NEGATIVE_INFINITY;
				const bVal = b.lastPlayedAtMs ?? Number.NEGATIVE_INFINITY;
				cmp = aVal === bVal ? 0 : aVal < bVal ? -1 : 1;
				if (cmp === 0) cmp = (a.addedAtMs ?? 0) - (b.addedAtMs ?? 0);
				break;
			}
		}
		if (cmp !== 0) return cmp * factor;
		return a.ratingKey.localeCompare(b.ratingKey);
	});
}

/** Escapes a single CSV cell per RFC 4180 while neutralizing spreadsheet formula prefixes on strings. */
export function escapeCsvCell(value: string | number | null | undefined): string {
	if (value === null || value === undefined) return '';
	let str = typeof value === 'string' ? value : String(value);
	if (typeof value === 'string' && FORMULA_PREFIX_RE.test(str)) {
		str = `'${str}`;
	}
	if (CSV_QUOTE_NEEDED_RE.test(str)) {
		return `"${str.replaceAll('"', '""')}"`;
	}
	return str;
}

const CSV_HEADERS = [
	'Title',
	'Series / Artist',
	'Album',
	'Year',
	'Type',
	'Server',
	'Server Type',
	'Size Bytes',
	'Size',
	'Resolution',
	'Video Codec',
	'Audio Codec',
	'Added',
	'Last Played',
	'Play Count',
	'Rating Key'
] as const;

/** Serializes stale media items into an RFC 4180 CSV document naming the server on every row. */
export function buildStaleMediaCsv(
	items: ReadonlyArray<StaleMediaItemResponse>,
	fallback?: StaleServerFallback
): string {
	const rows: string[] = [CSV_HEADERS.join(',')];
	for (const item of items) {
		const server = resolveStaleServerInfo(item, fallback);
		const cells = [
			item.title,
			item.grandparentTitle ?? '',
			item.parentTitle ?? '',
			item.year ?? '',
			item.mediaType,
			server.name,
			server.type ?? '',
			item.fileSizeBytes ?? '',
			item.fileSizeBytes != null ? formatBytes(item.fileSizeBytes) : '',
			item.videoResolution ?? '',
			item.videoCodec ?? '',
			item.audioCodec ?? '',
			item.addedAtMs ? new Date(item.addedAtMs).toISOString() : '',
			item.lastPlayedAtMs ? new Date(item.lastPlayedAtMs).toISOString() : 'Never',
			item.playCount,
			item.ratingKey
		];
		rows.push(cells.map((cell) => escapeCsvCell(cell)).join(','));
	}
	return `${rows.join('\r\n')}\r\n`;
}

/** Generates a deterministic filename for a stale media CSV export. */
export function staleMediaCsvFilename(sectionTitle: string, unwatchedDays: number): string {
	const slug =
		sectionTitle
			.trim()
			.toLowerCase()
			.replace(/[^a-z0-9]+/g, '-')
			.replace(/^-+|-+$/g, '') || 'library';
	const suffix = unwatchedDays === 0 ? 'never-played' : `${unwatchedDays}d`;
	return `miru-stale-${slug}-${suffix}.csv`;
}
