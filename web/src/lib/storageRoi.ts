import type {
	BundleMemberRefResponse,
	BundleStorageRoiSummaryResponse,
	LibraryStorageRoiResponse,
	SectionStorageRoiSummaryResponse,
	StorageRoiRange
} from '$api/types';
import type { SegmentOption } from '$components/ui/SegmentedControl.svelte';
import { formatDurationSec } from '$lib/format/datetime';
import { formatBytes, formatStatPercent } from '$lib/format/numbers';

export type StorageRoiSortField = 'title' | 'size' | 'watch' | 'roi' | 'active' | 'neverPlayed';
export type StorageRoiSortDirection = 'asc' | 'desc';

export const STORAGE_ROI_RANGE_OPTIONS: ReadonlyArray<SegmentOption<StorageRoiRange>> = [
	{ value: '30d', label: '30d' },
	{ value: '90d', label: '90d' },
	{ value: '365d', label: '365d' },
	{ value: 'all', label: 'All' }
];

export const INITIAL_STORAGE_ROI_SORT_DIR: Record<StorageRoiSortField, StorageRoiSortDirection> = {
	title: 'asc',
	size: 'desc',
	watch: 'desc',
	roi: 'desc',
	active: 'desc',
	neverPlayed: 'desc'
};

export interface StorageActivitySlice {
	key: 'active' | 'archive' | 'neverPlayed';
	label: string;
	percent: number;
	bytes: number;
	colorClass: string;
}

export function buildStorageActivitySlices(roi: {
	totalSizeBytes: number;
	activeSizeBytes: number;
	archiveSizeBytes: number;
	neverPlayedSizeBytes: number;
}): StorageActivitySlice[] {
	if (roi.totalSizeBytes <= 0) return [];
	const total = roi.totalSizeBytes;
	const slices: StorageActivitySlice[] = [];
	if (roi.activeSizeBytes > 0) {
		slices.push({
			key: 'active',
			label: 'Active',
			percent: (roi.activeSizeBytes / total) * 100,
			bytes: roi.activeSizeBytes,
			colorClass: 'bg-chart-1'
		});
	}
	if (roi.archiveSizeBytes > 0) {
		slices.push({
			key: 'archive',
			label: 'Watched before',
			percent: (roi.archiveSizeBytes / total) * 100,
			bytes: roi.archiveSizeBytes,
			colorClass: 'bg-chart-3'
		});
	}
	if (roi.neverPlayedSizeBytes > 0) {
		slices.push({
			key: 'neverPlayed',
			label: 'Never played',
			percent: (roi.neverPlayedSizeBytes / total) * 100,
			bytes: roi.neverPlayedSizeBytes,
			colorClass: 'bg-fg-muted/45'
		});
	}
	return slices;
}

export function formatStorageActivitySubtitle(roi: {
	totalSizeBytes: number;
	activeSizeBytes: number;
	archiveSizeBytes: number;
	neverPlayedSizeBytes: number;
}): string {
	if (roi.totalSizeBytes <= 0) return 'No media footprint yet';
	if (roi.archiveSizeBytes > 0) {
		return `${formatBytes(roi.activeSizeBytes)} active · ${formatBytes(roi.archiveSizeBytes)} archive · ${formatBytes(roi.neverPlayedSizeBytes)} never played`;
	}
	return `${formatBytes(roi.activeSizeBytes)} watched · ${formatBytes(roi.neverPlayedSizeBytes)} never played`;
}

export function formatStorageRoiWindowLabel(range: StorageRoiRange): string {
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

export function formatWatchHoursPerTiB(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value) || value < 0) return '—';
	if (value === 0) return '0 hrs/TB';
	if (value < 0.1) return '<0.1 hrs/TB';
	if (value < 100) return `${value.toFixed(1)} hrs/TB`;
	return `${Math.round(value).toLocaleString('en-US')} hrs/TB`;
}

export const formatWatchHoursPerTB = formatWatchHoursPerTiB;

export function formatRoiActivePercent(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value) || value < 0) return '—';
	return formatStatPercent(value, 0);
}

export function formatRoiWatchTime(seconds: number | null | undefined): string {
	if (seconds == null || !Number.isFinite(seconds) || seconds <= 0) return '—';
	return formatDurationSec(seconds);
}

function compareNullableNumbers(
	a: number | null | undefined,
	b: number | null | undefined,
	direction: StorageRoiSortDirection
): number {
	const aValid = a != null && Number.isFinite(a);
	const bValid = b != null && Number.isFinite(b);
	if (!aValid && !bValid) return 0;
	if (!aValid) return 1;
	if (!bValid) return -1;
	const diff = a - b;
	return direction === 'asc' ? diff : -diff;
}

export function sortStorageRoiSections(
	sections: ReadonlyArray<SectionStorageRoiSummaryResponse>,
	field: StorageRoiSortField,
	direction: StorageRoiSortDirection
): SectionStorageRoiSummaryResponse[] {
	const factor = direction === 'asc' ? 1 : -1;
	return [...sections].sort((a, b) => {
		let primary = 0;
		switch (field) {
			case 'title':
				primary = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' }) * factor;
				break;
			case 'size':
				primary = (a.totalSizeBytes - b.totalSizeBytes) * factor;
				break;
			case 'watch':
				primary = (a.watchDurationSec - b.watchDurationSec) * factor;
				break;
			case 'roi':
				primary = compareNullableNumbers(a.watchHoursPerTiB, b.watchHoursPerTiB, direction);
				break;
			case 'active':
				primary = compareNullableNumbers(a.activePercent, b.activePercent, direction);
				break;
			case 'neverPlayed':
				primary = compareNullableNumbers(a.neverPlayedPercent, b.neverPlayedPercent, direction);
				break;
		}
		if (primary !== 0) return primary;
		if (b.totalSizeBytes !== a.totalSizeBytes) return b.totalSizeBytes - a.totalSizeBytes;
		const titleCmp = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' });
		if (titleCmp !== 0) return titleCmp;
		return a.sectionKey.localeCompare(b.sectionKey);
	});
}

const SECONDS_PER_HOUR = 3_600;
const BYTES_PER_TIB = 1_099_511_627_776;

function computeWatchHoursPerTiB(watchDurationSec: number, sizeBytes: number): number | null {
	if (sizeBytes <= 0) return null;
	const watchHours = watchDurationSec / SECONDS_PER_HOUR;
	const tib = sizeBytes / BYTES_PER_TIB;
	return Math.round((watchHours / tib) * 100) / 100;
}

function computeNullablePercent(part: number, total: number): number | null {
	if (total <= 0) return null;
	const clamped = Math.min(100, Math.max(0, (part / total) * 100));
	return Math.round(clamped * 10) / 10;
}

export type StorageRoiRowItem =
	| {
			kind: 'section';
			key: string;
			title: string;
			sectionType: string;
			serverId: string;
			serverName: string | null;
			serverType: string | null;
			sectionKey: string;
			itemCount: number;
			totalSizeBytes: number;
			watchDurationSec: number;
			playCount: number;
			watchHoursPerTiB: number | null;
			activePercent: number | null;
			neverPlayedPercent: number | null;
	  }
	| {
			kind: 'bundle';
			key: string;
			bundleId: string;
			title: string;
			sectionType: string;
			members: BundleMemberRefResponse[];
			itemCount: number;
			totalSizeBytes: number;
			watchDurationSec: number;
			playCount: number;
			watchHoursPerTiB: number | null;
			activePercent: number | null;
			neverPlayedPercent: number | null;
	  };

export function sortStorageRoiRows(
	sections: ReadonlyArray<SectionStorageRoiSummaryResponse>,
	bundles: ReadonlyArray<BundleStorageRoiSummaryResponse>,
	field: StorageRoiSortField,
	direction: StorageRoiSortDirection
): StorageRoiRowItem[] {
	const items: StorageRoiRowItem[] = [
		...bundles.map(
			(b): StorageRoiRowItem => ({
				kind: 'bundle',
				key: `bundle:${b.bundleId}`,
				bundleId: b.bundleId,
				title: b.name,
				sectionType: b.sectionType,
				members: b.members,
				itemCount: b.itemCount,
				totalSizeBytes: b.totalSizeBytes,
				watchDurationSec: b.watchDurationSec,
				playCount: b.playCount,
				watchHoursPerTiB: b.watchHoursPerTiB ?? null,
				activePercent: b.activePercent ?? null,
				neverPlayedPercent: b.neverPlayedPercent ?? null
			})
		),
		...sections.map(
			(sec): StorageRoiRowItem => ({
				kind: 'section',
				key: `section:${sec.serverId}:${sec.sectionKey}`,
				title: sec.title,
				sectionType: sec.sectionType,
				serverId: sec.serverId,
				serverName: sec.serverName ?? null,
				serverType: sec.serverType ?? null,
				sectionKey: sec.sectionKey,
				itemCount: sec.itemCount,
				totalSizeBytes: sec.totalSizeBytes,
				watchDurationSec: sec.watchDurationSec,
				playCount: sec.playCount,
				watchHoursPerTiB: sec.watchHoursPerTiB ?? null,
				activePercent: sec.activePercent ?? null,
				neverPlayedPercent: sec.neverPlayedPercent ?? null
			})
		)
	];
	const factor = direction === 'asc' ? 1 : -1;
	return items.sort((a, b) => {
		let primary = 0;
		switch (field) {
			case 'title':
				primary = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' }) * factor;
				break;
			case 'size':
				primary = (a.totalSizeBytes - b.totalSizeBytes) * factor;
				break;
			case 'watch':
				primary = (a.watchDurationSec - b.watchDurationSec) * factor;
				break;
			case 'roi':
				primary = compareNullableNumbers(a.watchHoursPerTiB, b.watchHoursPerTiB, direction);
				break;
			case 'active':
				primary = compareNullableNumbers(a.activePercent, b.activePercent, direction);
				break;
			case 'neverPlayed':
				primary = compareNullableNumbers(a.neverPlayedPercent, b.neverPlayedPercent, direction);
				break;
		}
		if (primary !== 0) return primary;
		if (b.totalSizeBytes !== a.totalSizeBytes) return b.totalSizeBytes - a.totalSizeBytes;
		const titleCmp = a.title.localeCompare(b.title, undefined, { sensitivity: 'base' });
		if (titleCmp !== 0) return titleCmp;
		return a.key.localeCompare(b.key);
	});
}

export function filterLibraryStorageRoi(
	roi: LibraryStorageRoiResponse,
	excludeZeroSize: boolean,
	excludedKeys?: ReadonlySet<string>
): LibraryStorageRoiResponse {
	if (!excludeZeroSize) return roi;
	const rawBundles = roi.bundles ?? [];
	const sections = roi.sections.filter(
		(sec) => sec.totalSizeBytes > 0 && !(excludedKeys?.has(`${sec.serverId}:${sec.sectionKey}`) ?? false)
	);
	const bundles = rawBundles.filter((b) => b.totalSizeBytes > 0);
	if (sections.length === roi.sections.length && bundles.length === rawBundles.length) return roi;

	let totalSizeBytes = 0;
	let itemCount = 0;
	let watchDurationSec = 0;
	let playCount = 0;
	let activeSizeBytes = 0;
	let archiveSizeBytes = 0;
	let neverPlayedSizeBytes = 0;
	let dormantSizeBytes = 0;

	for (const sec of sections) {
		totalSizeBytes += sec.totalSizeBytes;
		itemCount += sec.itemCount;
		watchDurationSec += sec.watchDurationSec;
		playCount += sec.playCount;
		activeSizeBytes += sec.activeSizeBytes;
		archiveSizeBytes += sec.archiveSizeBytes;
		neverPlayedSizeBytes += sec.neverPlayedSizeBytes;
		dormantSizeBytes += sec.dormantSizeBytes;
	}
	for (const b of bundles) {
		totalSizeBytes += b.totalSizeBytes;
		itemCount += b.itemCount;
		watchDurationSec += b.watchDurationSec;
		playCount += b.playCount;
		activeSizeBytes += b.activeSizeBytes;
		archiveSizeBytes += b.archiveSizeBytes;
		neverPlayedSizeBytes += b.neverPlayedSizeBytes;
		dormantSizeBytes += b.dormantSizeBytes;
	}

	return {
		...roi,
		totalSizeBytes,
		itemCount,
		watchDurationSec,
		playCount,
		watchHoursPerTiB: computeWatchHoursPerTiB(watchDurationSec, totalSizeBytes),
		activeSizeBytes,
		archiveSizeBytes,
		neverPlayedSizeBytes,
		dormantSizeBytes,
		activePercent: computeNullablePercent(activeSizeBytes, totalSizeBytes),
		archivePercent: computeNullablePercent(archiveSizeBytes, totalSizeBytes),
		neverPlayedPercent: computeNullablePercent(neverPlayedSizeBytes, totalSizeBytes),
		sections,
		bundles,
		qualityTiers: sections.length + bundles.length > 0 ? roi.qualityTiers.filter((t) => t.sizeBytes > 0) : []
	};
}
