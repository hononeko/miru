import type {
	AnalyticsMetricPreference,
	DateFormatPreference,
	HeatmapCellDto,
	HeatmapRange,
	HeatmapStatsResponse,
	TimeFormatPreference
} from '$api/types';
import {
	formatCalendarDate,
	formatDurationSec,
	formatHourRange,
	formatTimeZoneShortLabel
} from '$lib/format/datetime';
import { formatCount } from '$lib/format/numbers';

export const HEATMAP_CELL_PLAYS_LIMIT = 5;
export const HEATMAP_MIN_PEAK_PLAYS = 4;
export const HEATMAP_MIN_PEAK_DURATION_SEC = 7_200;

export const HEATMAP_RANGE_OPTIONS: ReadonlyArray<{ value: HeatmapRange; label: string }> = [
	{ value: '7d', label: '7d' },
	{ value: '30d', label: '30d' }
];

export interface HeatmapHourBlock {
	readonly index: number;
	readonly startHour: number;
	readonly endHour: number;
	readonly tick: string;
	readonly rangeLabel: string;
}

/** Six 4-hour blocks covering 00:00–23:59 cleanly without horizontal scroll on phones & tablets. */
export const HEATMAP_FOUR_HOUR_BLOCKS: ReadonlyArray<HeatmapHourBlock> = [
	{ index: 0, startHour: 0, endHour: 3, tick: '00', rangeLabel: '00:00–03:59 UTC' },
	{ index: 1, startHour: 4, endHour: 7, tick: '04', rangeLabel: '04:00–07:59 UTC' },
	{ index: 2, startHour: 8, endHour: 11, tick: '08', rangeLabel: '08:00–11:59 UTC' },
	{ index: 3, startHour: 12, endHour: 15, tick: '12', rangeLabel: '12:00–15:59 UTC' },
	{ index: 4, startHour: 16, endHour: 19, tick: '16', rangeLabel: '16:00–19:59 UTC' },
	{ index: 5, startHour: 20, endHour: 23, tick: '20', rangeLabel: '20:00–23:59 UTC' }
];

export function formatHeatmapHourTick(hour: number, timeFormat: TimeFormatPreference = '24h'): string {
	const safe = ((Math.floor(hour) % 24) + 24) % 24;
	if (timeFormat === '12h') {
		const h12 = safe % 12 === 0 ? 12 : safe % 12;
		return `${h12}${safe >= 12 ? 'p' : 'a'}`;
	}
	return String(safe).padStart(2, '0');
}

export function formatHeatmapZoneLabel(
	timeZone?: string | null,
	atMs = Date.now()
): string {
	const tz = typeof timeZone === 'string' && timeZone.trim().length > 0 ? timeZone.trim() : 'UTC';
	return formatTimeZoneShortLabel(tz, atMs);
}

export function formatFourHourBlockRange(
	block: Pick<HeatmapHourBlock, 'startHour' | 'endHour'>,
	timeFormat: TimeFormatPreference = '24h',
	tzLabel = 'UTC'
): string {
	return `${formatHourRange(block.startHour, block.endHour, timeFormat)} ${tzLabel}`;
}

export interface HeatmapDayRow {
	date: string;
	dayName: string;
	dayOfWeek: number;
	cells: HeatmapCellDto[];
	totalPlays: number;
	totalWatchDurationSec: number;
}

/** Groups flat heatmap cells into newest-first calendar day rows with precomputed daily totals. */
export function groupHeatmapDays(cells: HeatmapCellDto[]): HeatmapDayRow[] {
	const byDate = new Map<string, HeatmapCellDto[]>();
	for (const cell of cells) {
		const row = byDate.get(cell.date);
		if (row) row.push(cell);
		else byDate.set(cell.date, [cell]);
	}
	return Array.from(byDate, ([date, dayCells]) => {
		let totalPlays = 0;
		let totalWatchDurationSec = 0;
		for (const c of dayCells) {
			totalPlays += c.playCount;
			totalWatchDurationSec += c.watchDurationSec;
		}
		return {
			date,
			dayName: dayCells[0].dayName,
			dayOfWeek: dayCells[0].dayOfWeek,
			cells: dayCells,
			totalPlays,
			totalWatchDurationSec
		};
	}).reverse();
}

export function formatHourSlot(
	hour: number,
	timeFormat: TimeFormatPreference = '24h',
	tzLabel = 'UTC'
): string {
	return `${formatHourRange(hour, hour, timeFormat)} ${tzLabel}`;
}

/** Inclusive UTC hour bounds matching how `/api/v1/history` filters plays by stop time. */
export function heatmapHourWindow(
	cell: Pick<HeatmapCellDto, 'date' | 'hour' | 'fromMs' | 'toMs'>
): { from: string; to: string } {
	if (typeof cell.fromMs === 'number' && typeof cell.toMs === 'number') {
		return {
			from: new Date(cell.fromMs).toISOString(),
			to: new Date(cell.toMs).toISOString()
		};
	}
	const h = String(cell.hour).padStart(2, '0');
	return { from: `${cell.date}T${h}:00:00.000Z`, to: `${cell.date}T${h}:59:59.999Z` };
}

export function heatmapHistoryHref(
	cell: Pick<HeatmapCellDto, 'date' | 'hour' | 'fromMs' | 'toMs'>,
	serverId: string | null
): string {
	const params = new URLSearchParams(heatmapHourWindow(cell));
	if (serverId) params.set('serverId', serverId);
	return `/history?${params}`;
}

export function heatmapCellDescription(
	cell: HeatmapCellDto,
	dateFormat: DateFormatPreference,
	timeFormat: TimeFormatPreference = '24h',
	tzLabel = 'UTC'
): string {
	return `${cell.dayName} ${formatCalendarDate(cell.date, dateFormat)} ${formatHourSlot(cell.hour, timeFormat, tzLabel)}: ${cell.playCount} ${cell.playCount === 1 ? 'play' : 'plays'}, ${formatDurationSec(cell.watchDurationSec)}`;
}

export function heatmapCellIntensityClass(
	cell: Pick<HeatmapCellDto, 'playCount' | 'watchDurationSec'>,
	heatmap: HeatmapStatsResponse | null,
	metric: AnalyticsMetricPreference
): string {
	const val = metric === 'duration' ? cell.watchDurationSec : cell.playCount;
	const maxVal =
		metric === 'duration'
			? (heatmap?.maxCellWatchDurationSec ?? 0)
			: (heatmap?.maxCellPlays ?? 0);
	if (val <= 0 || maxVal <= 0) {
		return 'bg-subtle/60 border-transparent hover:border-border-strong';
	}
	const scaleMax =
		metric === 'duration'
			? Math.max(maxVal, HEATMAP_MIN_PEAK_DURATION_SEC)
			: Math.max(maxVal, HEATMAP_MIN_PEAK_PLAYS);
	const ratio = val / scaleMax;
	if (ratio > 0.75) return 'bg-heat-4 border-transparent';
	if (ratio > 0.5) return 'bg-heat-3 border-transparent';
	if (ratio > 0.25) return 'bg-heat-2 border-transparent';
	return 'bg-heat-1 border-transparent';
}

/** Shades a 4-hour block by its busiest single hour so Peak hours always read consistently with desktop. */
export function heatmapBlockIntensityClass(
	blockCells: HeatmapCellDto[],
	heatmap: HeatmapStatsResponse | null,
	metric: AnalyticsMetricPreference
): string {
	let busiest: HeatmapCellDto | null = null;
	let bestVal = -1;
	for (const cell of blockCells) {
		const val = metric === 'duration' ? cell.watchDurationSec : cell.playCount;
		if (val > bestVal) {
			bestVal = val;
			busiest = cell;
		}
	}
	if (!busiest) return 'bg-subtle/60 border-transparent hover:border-border-strong';
	return heatmapCellIntensityClass(busiest, heatmap, metric);
}

export function formatCompactDayTotal(
	day: Pick<HeatmapDayRow, 'totalPlays' | 'totalWatchDurationSec'>,
	metric: AnalyticsMetricPreference
): string {
	if (metric === 'duration') {
		if (day.totalWatchDurationSec <= 0) return '—';
		const hours = day.totalWatchDurationSec / 3600;
		if (hours >= 10) return `${Math.round(hours)}h`;
		if (hours >= 1) return `${hours.toFixed(1).replace(/\.0$/, '')}h`;
		return `${Math.max(1, Math.round(day.totalWatchDurationSec / 60))}m`;
	}
	return day.totalPlays > 0 ? String(day.totalPlays) : '—';
}

export interface HeatmapLegendStep {
	readonly colorClass: string;
	readonly title: string;
}

export interface HeatmapLegendScale {
	readonly zeroLabel: string;
	readonly peakLabel: string | null;
	readonly compactPeakLabel: string | null;
	readonly steps: ReadonlyArray<HeatmapLegendStep>;
}

/** Numeric thresholds matching `heatmapCellIntensityClass` quartiles so the legend reads without guesswork. */
export function heatmapLegendScale(
	heatmap: HeatmapStatsResponse | null,
	metric: AnalyticsMetricPreference
): HeatmapLegendScale {
	const maxVal =
		metric === 'duration'
			? (heatmap?.maxCellWatchDurationSec ?? 0)
			: (heatmap?.maxCellPlays ?? 0);
	const scaleMax =
		metric === 'duration'
			? Math.max(maxVal, HEATMAP_MIN_PEAK_DURATION_SEC)
			: Math.max(maxVal, HEATMAP_MIN_PEAK_PLAYS);

	if (metric === 'duration') {
		const q1 = Math.round(scaleMax * 0.25);
		const q2 = Math.round(scaleMax * 0.5);
		const q3 = Math.round(scaleMax * 0.75);
		return {
			zeroLabel: '0m',
			peakLabel: maxVal > 0 ? formatDurationSec(maxVal) : null,
			compactPeakLabel: maxVal > 0 ? formatDurationSec(maxVal) : null,
			steps: [
				{ colorClass: 'bg-subtle/60', title: '0m (no plays)' },
				{ colorClass: 'bg-heat-1', title: `Up to ${formatDurationSec(q1)}` },
				{ colorClass: 'bg-heat-2', title: `${formatDurationSec(q1)} – ${formatDurationSec(q2)}` },
				{ colorClass: 'bg-heat-3', title: `${formatDurationSec(q2)} – ${formatDurationSec(q3)}` },
				{ colorClass: 'bg-heat-4', title: `Over ${formatDurationSec(q3)}` }
			]
		};
	}

	const q1 = Math.max(1, Math.floor(scaleMax * 0.25));
	const q2 = Math.max(q1 + 1, Math.floor(scaleMax * 0.5));
	const q3 = Math.max(q2 + 1, Math.floor(scaleMax * 0.75));
	return {
		zeroLabel: '0',
		peakLabel: maxVal > 0 ? formatCount(maxVal, 'play', 'plays') : null,
		compactPeakLabel: maxVal > 0 ? String(maxVal) : null,
		steps: [
			{ colorClass: 'bg-subtle/60', title: '0 plays' },
			{ colorClass: 'bg-heat-1', title: q1 === 1 ? '1 play' : `1–${q1} plays` },
			{ colorClass: 'bg-heat-2', title: q1 + 1 === q2 ? `${q2} plays` : `${q1 + 1}–${q2} plays` },
			{ colorClass: 'bg-heat-3', title: q2 + 1 === q3 ? `${q3} plays` : `${q2 + 1}–${q3} plays` },
			{ colorClass: 'bg-heat-4', title: `${q3 + 1}+ plays` }
		]
	};
}
