<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import { api, unwrap } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		HeatmapCellDto,
		HeatmapRange,
		HeatmapStatsResponse,
		HistoryItemDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import {
		HEATMAP_CELL_PLAYS_LIMIT,
		HEATMAP_FOUR_HOUR_BLOCKS,
		HEATMAP_RANGE_OPTIONS,
		formatCompactDayTotal,
		formatFourHourBlockRange,
		formatHeatmapHourTick,
		formatHeatmapZoneLabel,
		formatHourSlot,
		groupHeatmapDays,
		heatmapBlockIntensityClass,
		heatmapCellIntensityClass,
		heatmapHistoryHref,
		heatmapHourWindow,
		heatmapLegendScale,
		type HeatmapDayRow,
		type HeatmapHourBlock
	} from '$lib/heatmap';
	import {
		formatCalendarDate,
		formatCalendarMonthDay,
		formatDurationSec,
		formatHourOfDay
	} from '$lib/format/datetime';
	import { formatCount } from '$lib/format/numbers';
	import { formatMediaTitle } from '$lib/format/streams';
	import { cn } from '$lib/utils';

	type Props = {
		heatmap: HeatmapStatsResponse | null;
		range: HeatmapRange;
		metric?: AnalyticsMetricPreference;
		loading?: boolean;
		refreshing?: boolean;
		error?: string | null;
		onRetry?: () => void;
		serverId?: string | null;
		showUser?: boolean;
		rangeNote?: string | null;
		onchangeRange: (range: HeatmapRange) => void;
		onInspectHour?: (window: { from: string; to: string }) => void;
	};

	let {
		heatmap,
		range,
		metric = 'plays',
		loading = false,
		refreshing = false,
		error = null,
		onRetry,
		serverId = null,
		showUser = true,
		rangeNote = null,
		onchangeRange,
		onInspectHour
	}: Props = $props();

	type CellPlays =
		| { status: 'loading' }
		| { status: 'loaded'; items: HistoryItemDto[]; totalCount: number }
		| { status: 'error' };

	type OpenBlockState = {
		day: HeatmapDayRow;
		block: HeatmapHourBlock;
		cells: HeatmapCellDto[];
	};

	const PAGE_DAYS = 7;

	const dateFormat = $derived(preferencesStore.prefs.dateFormat);
	const timeFormat = $derived(preferencesStore.prefs.timeFormat);
	const heatmapTimeZone = $derived(heatmap?.timeZone ?? 'UTC');
	const tzAnchorMs = $derived.by(() => {
		const cells = heatmap?.cells;
		if (cells) {
			for (let i = cells.length - 1; i >= 0; i--) {
				const ms = cells[i].toMs ?? cells[i].fromMs;
				if (typeof ms === 'number') return ms;
			}
		}
		return heatmap?.fromMs ?? Date.now();
	});
	const tzLabel = $derived(formatHeatmapZoneLabel(heatmapTimeZone, tzAnchorMs));
	const days = $derived(groupHeatmapDays(heatmap?.cells ?? []));
	const legendScale = $derived(heatmapLegendScale(heatmap, metric));

	function cellZoneLabel(
		cell: Pick<HeatmapCellDto, 'fromMs' | 'toMs'> | null | undefined,
		fallbackCells?: ReadonlyArray<Pick<HeatmapCellDto, 'fromMs' | 'toMs'>>
	): string {
		const fallbackCell = fallbackCells?.find((c) => typeof c.fromMs === 'number' || typeof c.toMs === 'number');
		const atMs =
			cell?.fromMs ?? cell?.toMs ?? fallbackCell?.fromMs ?? fallbackCell?.toMs ?? tzAnchorMs;
		return formatHeatmapZoneLabel(heatmapTimeZone, atMs);
	}

	// 0 = newest 7 days; increases when paging back into older weeks in 30d mode
	let pageOffset = $state(0);
	let pageDirection = $state<'left' | 'right' | null>(null);
	let sheetOpen = $state(false);
	let openBlock = $state<OpenBlockState | null>(null);
	let selectedHourCell = $state<HeatmapCellDto | null>(null);

	const activeCellForQuery = $derived(
		sheetOpen && openBlock && selectedHourCell && selectedHourCell.playCount > 0 ? selectedHourCell : null
	);

	const cellPlaysQuery = createMiruQuery<{ items: HistoryItemDto[]; totalCount: number }>(() => {
		const cell = activeCellForQuery;
		const sid = serverId;
		return {
			key: cell ? queryKeys.heatmapCellPlays(cell.date, cell.hour, sid) : null,
			enabled: cell !== null,
			cache: false,
			keepPreviousData: false,
			fetcher: (signal) =>
				api
					.GET('/api/v1/history', {
						params: {
							query: {
								...heatmapHourWindow(cell!),
								serverId: sid || undefined,
								page: 1,
								pageSize: HEATMAP_CELL_PLAYS_LIMIT
							}
						},
						signal
					})
					.then(unwrap)
					.then((res) => ({ items: res.items, totalCount: res.totalCount ?? res.items.length }))
		};
	});

	const cellPlays = $derived.by<CellPlays | null>(() => {
		if (!openBlock || !selectedHourCell) return null;
		if (selectedHourCell.playCount === 0) return { status: 'loaded', items: [], totalCount: 0 };
		if (cellPlaysQuery.error) return { status: 'error' };
		if (cellPlaysQuery.data) {
			return {
				status: 'loaded',
				items: cellPlaysQuery.data.items,
				totalCount: cellPlaysQuery.data.totalCount
			};
		}
		return { status: 'loading' };
	});

	$effect(() => {
		void heatmap;
		pageOffset = 0;
		closeSheet();
	});

	const totalPages = $derived(Math.max(1, Math.ceil(days.length / PAGE_DAYS)));
	const clampedPage = $derived(Math.min(pageOffset, totalPages - 1));
	const visibleDays = $derived(days.slice(clampedPage * PAGE_DAYS, (clampedPage + 1) * PAGE_DAYS));
	const canOlder = $derived(clampedPage < totalPages - 1);
	const canNewer = $derived(clampedPage > 0);
	const peakInVisibleDays = $derived(
		Boolean(heatmap?.peakDate && visibleDays.some((d) => d.date === heatmap.peakDate))
	);

	const pageRangeLabel = $derived.by(() => {
		const newest = visibleDays[0];
		const oldest = visibleDays.at(-1);
		if (!newest || !oldest) return '';
		if (newest.date === oldest.date) return formatCalendarMonthDay(newest.date, dateFormat);
		return `${formatCalendarMonthDay(oldest.date, dateFormat)} – ${formatCalendarMonthDay(newest.date, dateFormat)}`;
	});

	function cellsForBlock(day: HeatmapDayRow, block: HeatmapHourBlock): HeatmapCellDto[] {
		return day.cells.filter((c) => c.hour >= block.startHour && c.hour <= block.endHour);
	}

	function blockTotals(blockCells: HeatmapCellDto[]): { plays: number; durationSec: number } {
		let plays = 0;
		let durationSec = 0;
		for (const c of blockCells) {
			plays += c.playCount;
			durationSec += c.watchDurationSec;
		}
		return { plays, durationSec };
	}

	function blockDescription(day: HeatmapDayRow, block: HeatmapHourBlock, blockCells: HeatmapCellDto[]): string {
		const { plays, durationSec } = blockTotals(blockCells);
		const validBlockCell = blockCells.find((c) => typeof c.fromMs === 'number' || typeof c.toMs === 'number');
		const blockTz = cellZoneLabel(validBlockCell, day.cells);
		const rangeText = formatFourHourBlockRange(block, timeFormat, blockTz);
		return `${day.dayName} ${formatCalendarDate(day.date, dateFormat)} ${rangeText}: ${formatCount(plays, 'play', 'plays')}, ${formatDurationSec(durationSec)}`;
	}

	function selectHourInSheet(cell: HeatmapCellDto) {
		selectedHourCell = cell;
	}

	function openBlockSheet(day: HeatmapDayRow, block: HeatmapHourBlock, preferredHour?: number) {
		const cells = cellsForBlock(day, block);
		openBlock = { day, block, cells };
		// Default to the requested peak hour or the busiest hour in the 4-hour block
		let initial =
			preferredHour !== undefined ? (cells.find((c) => c.hour === preferredHour) ?? null) : null;
		if (!initial) {
			initial = cells[0] ?? null;
			for (const c of cells) {
				const val = metric === 'duration' ? c.watchDurationSec : c.playCount;
				const cur = initial ? (metric === 'duration' ? initial.watchDurationSec : initial.playCount) : -1;
				if (val > cur) initial = c;
			}
		}
		selectedHourCell = initial;
		sheetOpen = true;
	}

	function closeSheet() {
		sheetOpen = false;
	}

	function handleSheetOpenChangeComplete(open: boolean) {
		if (!open && !sheetOpen) {
			openBlock = null;
			selectedHourCell = null;
		}
	}

	function stepWeek(delta: number) {
		const nextPage = Math.min(totalPages - 1, Math.max(0, clampedPage + delta));
		if (nextPage === clampedPage) return;
		pageDirection = delta > 0 ? 'left' : 'right';
		pageOffset = nextPage;
	}

	function openPeakBlock() {
		if (!heatmap?.peakDate || heatmap.peakHour == null) return;
		const idx = days.findIndex((d) => d.date === heatmap.peakDate);
		if (idx < 0) return;
		const targetPage = Math.floor(idx / PAGE_DAYS);
		if (targetPage !== clampedPage) {
			pageDirection = targetPage > clampedPage ? 'left' : 'right';
			pageOffset = targetPage;
		}
		const day = days[idx];
		const block = HEATMAP_FOUR_HOUR_BLOCKS[Math.floor(heatmap.peakHour / 4)];
		if (!block) return;
		openBlockSheet(day, block, heatmap.peakHour);
	}

	const sheetTitle = $derived.by(() => {
		if (!openBlock) return '';
		const validBlockCell = openBlock.cells.find(
			(c) => typeof c.fromMs === 'number' || typeof c.toMs === 'number'
		);
		const blockTz = cellZoneLabel(validBlockCell, openBlock.day.cells);
		return `${openBlock.day.dayName} ${formatCalendarDate(openBlock.day.date, dateFormat)} · ${formatFourHourBlockRange(openBlock.block, timeFormat, blockTz)}`;
	});
	const sheetDescription = $derived.by(() => {
		if (!openBlock) return undefined;
		const { plays, durationSec } = blockTotals(openBlock.cells);
		return `${formatCount(plays, 'play', 'plays')} · ${formatDurationSec(durationSec)}`;
	});
</script>

<div
	use:smoothResize={{ duration: 220, collapseDuration: 165 }}
	class={cn(
		'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs transition-opacity duration-150 dark:shadow-none',
		refreshing && days.length > 0 && 'opacity-65'
	)}
	data-testid="viewing-heatmap-mobile"
>
	<!-- Compact mobile header: title + range on one line -->
	<div class="flex flex-col gap-1.5">
		<div class="flex items-center justify-between gap-2">
			<h3 class="font-heading text-sm font-semibold text-fg-primary">
				Viewing Heatmap ({range})
			</h3>
			<SegmentedControl
				options={HEATMAP_RANGE_OPTIONS}
				value={range}
				onchange={onchangeRange}
				label="Heatmap time range"
				mono
			/>
		</div>

		<div class="flex flex-wrap items-center justify-between gap-x-3 gap-y-1.5 text-xs">
			<span class="text-fg-muted">
				{tzLabel} · 4h blocks · shaded by peak hour ({metric === 'duration' ? 'watch time' : 'play count'}){#if rangeNote}{' · '}{rangeNote}{/if}
			</span>
			{#if heatmap?.peakDate && heatmap.peakHour != null}
				<button
					type="button"
					onclick={openPeakBlock}
					class="inline-flex min-h-7 cursor-pointer items-center gap-1 rounded-full border border-accent/35 bg-accent-soft/70 px-2.5 py-0.5 text-xs text-accent-hi transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-accent/65 hover:bg-accent-soft focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100"
				>
					<span class="font-medium">Peak</span>
					<span aria-hidden="true" class="text-accent-hi/60">·</span>
					<span class="font-mono font-semibold tabular-nums">
						{heatmap.peakDayName} {formatCalendarMonthDay(heatmap.peakDate, dateFormat)} {formatHourOfDay(heatmap.peakHour, timeFormat)}
					</span>
				</button>
			{/if}
		</div>
	</div>

	{#if error && days.length === 0}
		<div
			role="alert"
			data-testid="heatmap-error"
			class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft px-3 py-2.5 text-xs text-danger"
		>
			<span>{error}</span>
			{#if onRetry}
				<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
			{/if}
		</div>
	{:else if loading && days.length === 0}
		<div role="status" aria-busy="true" class="flex flex-col gap-1.5 py-1">
			<span class="sr-only">Loading heatmap…</span>
			{#each [0, 1, 2, 3, 4, 5, 6] as rowIdx (rowIdx)}
				<div class="flex items-center gap-2">
					<Skeleton class="h-5 w-14 shrink-0" />
					<div class="grid flex-1 grid-cols-6 gap-1">
						{#each [0, 1, 2, 3, 4, 5] as blockIdx (blockIdx)}
							<Skeleton
								tone={(rowIdx + blockIdx) % 3 === 0 ? 'default' : 'muted'}
								rounded="sm"
								class="h-6 w-full"
							/>
						{/each}
					</div>
				</div>
			{/each}
		</div>
	{:else if days.length === 0}
		<div class="flex h-36 items-center justify-center rounded-lg bg-elevated/50 text-xs text-fg-muted">
			No plays in this range
		</div>
	{:else}
		{#if error}
			<div
				role="alert"
				data-testid="heatmap-error"
				class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft px-3 py-2.5 text-xs text-danger"
			>
				<span>{error}</span>
				{#if onRetry}
					<Button variant="outline" size="sm" onclick={onRetry}>Retry</Button>
				{/if}
			</div>
		{/if}
		{#if totalPages > 1}
			<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-1 py-0.5 sm:px-1.5 sm:py-1">
				<button
					type="button"
					disabled={!canOlder}
					onclick={() => stepWeek(1)}
					aria-label="Previous 7 days"
					class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-colors hover:bg-surface hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-35 sm:h-8 sm:w-8"
				>
					<ChevronLeft class="h-4 w-4" />
				</button>
				<span class="font-mono text-xs font-medium text-fg-primary tabular-nums" data-testid="heatmap-mobile-window">
					{pageRangeLabel}
				</span>
				<button
					type="button"
					disabled={!canNewer}
					onclick={() => stepWeek(-1)}
					aria-label="Next 7 days"
					class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-colors hover:bg-surface hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-35 sm:h-8 sm:w-8"
				>
					<ChevronRight class="h-4 w-4" />
				</button>
			</div>
		{/if}

		<!-- 6 four-hour blocks: full 24h day fits without horizontal scroll -->
		{#key clampedPage}
			<div
				role="group"
				aria-label="Plays by day and 4-hour block"
				class={cn(
					'flex flex-col gap-1.5',
					pageDirection === 'left'
						? 'animate-slide-from-left'
						: pageDirection === 'right'
							? 'animate-slide-from-right'
							: ''
				)}
			>
			<div class="flex items-center gap-2">
				<span class="w-16 shrink-0 truncate font-mono text-[length:var(--text-chart-tick)] text-fg-muted">{tzLabel}</span>
				<div class="grid flex-1 grid-cols-6 gap-1.5">
					{#each HEATMAP_FOUR_HOUR_BLOCKS as block (block.index)}
						<span class="text-center font-mono text-[length:var(--text-chart-tick)] text-fg-secondary tabular-nums">
							{formatHeatmapHourTick(block.startHour, timeFormat)}
						</span>
					{/each}
				</div>
				<span class="w-9 shrink-0 text-right font-mono text-[length:var(--text-chart-tick)] text-fg-muted">
					{metric === 'duration' ? 'Time' : 'Plays'}
				</span>
			</div>

			{#each visibleDays as day (day.date)}
				<div class="flex items-center gap-2" data-testid="heatmap-day">
					<span class="w-16 shrink-0 whitespace-nowrap font-mono text-[length:var(--text-chart-tick)] text-fg-muted tabular-nums">
						<span class="font-medium text-fg-secondary">{day.dayName}</span>
						{formatCalendarMonthDay(day.date, dateFormat)}
					</span>
					<div class="grid flex-1 grid-cols-6 gap-1.5">
						{#each HEATMAP_FOUR_HOUR_BLOCKS as block (block.index)}
							{@const blockCells = cellsForBlock(day, block)}
							{@const isActive = openBlock?.day.date === day.date && openBlock?.block.index === block.index}
							{@const isPeakBlock = Boolean(
								heatmap?.peakDate === day.date &&
									heatmap?.peakHour != null &&
									heatmap.peakHour >= block.startHour &&
									heatmap.peakHour <= block.endHour &&
									(metric === 'duration'
										? (heatmap.maxCellWatchDurationSec ?? 0)
										: (heatmap.maxCellPlays ?? 0)) > 0
							)}
							<button
								type="button"
								data-date={day.date}
								data-block={block.index}
								data-peak={isPeakBlock ? 'true' : undefined}
								aria-label={blockDescription(day, block, blockCells)}
								aria-haspopup="dialog"
								aria-expanded={isActive}
								onclick={() => openBlockSheet(day, block)}
								class={cn(
									'inline-flex h-9 w-full cursor-pointer items-center justify-center rounded-md border transition-[border-color,box-shadow,transform,translate,scale] duration-150 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring active:scale-[0.96] motion-reduce:active:scale-100',
									heatmapBlockIntensityClass(blockCells, heatmap, metric),
									isActive && 'ring-2 ring-focus-ring ring-offset-1 ring-offset-surface'
								)}
							>
								{#if isPeakBlock}
									<span
										aria-hidden="true"
										data-testid="heatmap-peak-marker"
										class="h-1.5 w-1.5 rounded-full bg-surface shadow-xs"
									></span>
								{/if}
							</button>
						{/each}
					</div>
					<span
						class={cn(
							'w-9 shrink-0 text-right font-mono text-xs tabular-nums',
							day.totalPlays > 0 ? 'font-medium text-fg-secondary' : 'text-fg-muted'
						)}
					>
						{formatCompactDayTotal(day, metric)}
					</span>
				</div>
			{/each}
			</div>
		{/key}
	{/if}

	<!-- Clean hairline footer -->
	<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3 text-xs">
		<div class="font-mono text-xs text-fg-secondary tabular-nums" data-testid="heatmap-cell-readout">
			{#if heatmap && heatmap.totalPlays > 0}
				{heatmap.totalPlays.toLocaleString()} {heatmap.totalPlays === 1 ? 'play' : 'plays'} · {formatDurationSec(heatmap.totalWatchDurationSec)}
			{:else if heatmap}
				<span class="text-fg-muted">No plays in this range</span>
			{/if}
		</div>

		<div
			data-testid="heatmap-legend"
			class="flex items-center gap-1.5 text-xs text-fg-muted"
		>
			<span class="font-mono tabular-nums">{legendScale.zeroLabel}</span>
			{#each legendScale.steps as step (step.colorClass)}
				<span title={step.title} class={cn('h-2.5 w-2.5 rounded-[2px]', step.colorClass)}></span>
			{/each}
			<span>
				{#if legendScale.compactPeakLabel}
					Peak (<span class="font-mono tabular-nums">{legendScale.compactPeakLabel}</span>)
				{:else}
					Peak
				{/if}
			</span>
		</div>
	</div>
</div>

<!-- Native bottom sheet inspecting the 4 exact hours inside the tapped block -->
<Sheet
	open={sheetOpen}
	onOpenChange={(open) => {
		if (!open) closeSheet();
	}}
	onOpenChangeComplete={handleSheetOpenChangeComplete}
	title={sheetTitle}
	description={sheetDescription}
>
	{#if openBlock}
		<div class="flex flex-col gap-4" data-testid="heatmap-mobile-sheet">
			<div class="grid grid-cols-4 gap-2" role="radiogroup" aria-label="Select hour">
				{#each openBlock.cells as cell (cell.hour)}
					{@const isSelected = selectedHourCell?.hour === cell.hour}
					<button
						type="button"
						role="radio"
						aria-checked={isSelected}
						onclick={() => selectHourInSheet(cell)}
						class={cn(
							'flex min-h-14 cursor-pointer flex-col items-center justify-center gap-1 rounded-lg border px-2 py-2 transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							isSelected
								? 'border-accent/70 bg-accent-soft text-accent-hi'
								: 'border-border bg-elevated text-fg-primary hover:border-border-strong'
						)}
					>
						<div class="flex items-center gap-1.5">
							<span
								aria-hidden="true"
								class={cn('h-2.5 w-2.5 rounded-[3px] border', heatmapCellIntensityClass(cell, heatmap, metric))}
							></span>
							<span class="font-mono text-xs font-semibold tabular-nums">
								{formatHourOfDay(cell.hour, timeFormat)}
							</span>
						</div>
						<span class="font-mono text-xs text-fg-secondary tabular-nums">
							{metric === 'duration'
								? cell.watchDurationSec > 0
									? formatDurationSec(cell.watchDurationSec)
									: '0m'
								: `${cell.playCount}`}
						</span>
					</button>
				{/each}
			</div>

			{#if selectedHourCell}
				{@const cell = selectedHourCell}
				<div class="flex flex-col gap-2.5">
					<div class="flex items-center justify-between gap-2">
						<span class="font-mono text-xs font-semibold text-fg-primary tabular-nums">
							{formatHourSlot(cell.hour, timeFormat, cellZoneLabel(cell, openBlock.cells))}
						</span>
						<span class="font-mono text-xs text-fg-secondary tabular-nums">
							{formatCount(cell.playCount, 'play', 'plays')} · {formatDurationSec(cell.watchDurationSec)}
						</span>
					</div>

					{#if cell.playCount === 0}
						<p class="rounded-lg bg-elevated px-3 py-4 text-center text-xs text-fg-muted">
							No plays recorded in this hour.
						</p>
					{:else if cellPlays?.status === 'error'}
						<div
							role="alert"
							class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-danger/50 bg-danger-soft px-3 py-2.5 text-xs text-danger"
						>
							<span>Couldn’t load plays for this hour.</span>
							<button
								type="button"
								onclick={() => void cellPlaysQuery.refetch()}
								class="shrink-0 cursor-pointer rounded-sm font-heading font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							>
								Retry
							</button>
						</div>
					{:else if cellPlays?.status === 'loaded'}
						<ul class="flex flex-col divide-y divide-border rounded-lg bg-elevated px-3">
							{#each cellPlays.items as item (item.id)}
								{@const titles = formatMediaTitle(item)}
								<li class="flex items-baseline gap-2 py-2.5 text-xs">
									<div class="min-w-0 flex-1">
										<p class="truncate font-medium text-fg-primary">{titles.primary}</p>
										<p class="truncate text-xs text-fg-muted">{titles.secondary}</p>
									</div>
									{#if showUser}
										<span class="max-w-24 shrink-0 truncate text-fg-secondary">
											{item.displayName || item.username || item.userId}
										</span>
									{/if}
									<span class="shrink-0 font-mono text-xs text-fg-muted tabular-nums">
										{formatDurationSec(item.watchedDurationSec)}
									</span>
								</li>
							{/each}
						</ul>
						{#if cellPlays.totalCount > cellPlays.items.length}
							<p class="text-xs text-fg-muted">
								+{cellPlays.totalCount - cellPlays.items.length} more
							</p>
						{/if}
					{:else}
						<div role="status" aria-busy="true" class="flex flex-col gap-2 py-2">
							<span class="sr-only">Loading plays…</span>
							{#each [0, 1, 2] as idx (idx)}
								<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2.5">
									<Skeleton class="h-3.5 w-40" />
									<Skeleton class="h-3.5 w-12" />
								</div>
							{/each}
						</div>
					{/if}

					{#if cell.playCount > 0}
						<a
							href={heatmapHistoryHref(cell, serverId)}
							onclick={(e) => {
								if (!onInspectHour) return;
								if (e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
								e.preventDefault();
								const window = heatmapHourWindow(cell);
								closeSheet();
								onInspectHour(window);
							}}
							class="inline-flex min-h-10 items-center justify-center gap-1.5 rounded-lg border border-border-strong bg-surface px-3 py-2 font-heading text-xs font-semibold text-accent-hi transition-colors hover:bg-elevated focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<span>{onInspectHour ? 'Filter in Playback Log' : 'View all in History'}</span>
							<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
						</a>
					{/if}
				</div>
			{/if}
		</div>
	{/if}
</Sheet>
