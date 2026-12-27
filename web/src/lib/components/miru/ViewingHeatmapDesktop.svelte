<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Popover from '$components/ui/Popover.svelte';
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
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { easeInQuad, modalBanner, prefersReducedMotion } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { createPointerAxisAnchor, type PopoverAnchorTarget } from '$lib/popoverAnchor';
	import { preferencesStore } from '$stores/preferences.svelte';
	import {
		HEATMAP_CELL_PLAYS_LIMIT,
		HEATMAP_RANGE_OPTIONS,
		formatCompactDayTotal,
		formatHeatmapHourTick,
		formatHeatmapZoneLabel,
		formatHourSlot,
		groupHeatmapDays,
		heatmapCellDescription,
		heatmapCellIntensityClass,
		heatmapHistoryHref,
		heatmapHourWindow,
		heatmapLegendScale
	} from '$lib/heatmap';
	import {
		formatCalendarDate,
		formatCalendarMonthDay,
		formatDurationSec,
		formatHourOfDay
	} from '$lib/format/datetime';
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

	/** Four 6-hour quadrants (Night, Morning, Afternoon, Evening) give instant visual cadence across 24 hours. */
	const QUADRANTS: ReadonlyArray<ReadonlyArray<number>> = [
		[0, 1, 2, 3, 4, 5],
		[6, 7, 8, 9, 10, 11],
		[12, 13, 14, 15, 16, 17],
		[18, 19, 20, 21, 22, 23]
	];
	const MAJOR_TICKS = new Set([0, 6, 12, 18]);
	const MINOR_TICKS = new Set([3, 9, 15, 21]);

	// Focused/clicked cell keeps selection & roving tab stop; hovering previews another cell cleanly.
	let activeCell = $state<HeatmapCellDto | null>(null);
	let hoveredCell = $state<HeatmapCellDto | null>(null);
	let gridEl: HTMLDivElement | undefined = $state();

	const shownCell = $derived(hoveredCell ?? activeCell);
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

	let popoverCell = $state<HeatmapCellDto | null>(null);
	let popoverAnchor = $state<PopoverAnchorTarget | null>(null);
	let popoverTriggerEl: HTMLElement | null = null;
	let refocusAnchor: HTMLElement | null = null;

	const activeCellForQuery = $derived(popoverCell && popoverCell.playCount > 0 ? popoverCell : null);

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
		if (!popoverCell) return null;
		if (popoverCell.playCount === 0) return { status: 'loaded', items: [], totalCount: 0 };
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

	const days = $derived(groupHeatmapDays(heatmap?.cells ?? []));
	const primaryDays = $derived(days.slice(0, 7));
	const extraDays = $derived(days.slice(7));

	// Fast path: when oldest and newest timestamps share the same short TZ label (no DST change in window),
	// reuse a single string across all 720 cells instead of running Intl.DateTimeFormat.formatToParts 720 times.
	const uniformZoneLabel = $derived.by(() => {
		const cells = heatmap?.cells;
		if (!cells || cells.length === 0) return tzLabel;
		let firstMs: number | null = null;
		for (let i = 0; i < cells.length; i++) {
			const ms = cells[i].fromMs ?? cells[i].toMs;
			if (typeof ms === 'number') {
				firstMs = ms;
				break;
			}
		}
		if (firstMs === null) return tzLabel;
		const firstLabel = formatHeatmapZoneLabel(heatmapTimeZone, firstMs);
		return firstLabel === tzLabel ? tzLabel : null;
	});

	function cellZoneLabel(
		cell: Pick<HeatmapCellDto, 'date' | 'fromMs' | 'toMs'> | null | undefined,
		fallbackCells?: ReadonlyArray<Pick<HeatmapCellDto, 'fromMs' | 'toMs'>>
	): string {
		if (uniformZoneLabel !== null) return uniformZoneLabel;
		const directMs = cell?.fromMs ?? cell?.toMs;
		if (typeof directMs === 'number') {
			return formatHeatmapZoneLabel(heatmapTimeZone, directMs);
		}
		const dayCells = fallbackCells ?? (cell ? days.find((d) => d.date === cell.date)?.cells : undefined);
		const fallbackCell = dayCells?.find((c) => typeof c.fromMs === 'number' || typeof c.toMs === 'number');
		const atMs = fallbackCell?.fromMs ?? fallbackCell?.toMs ?? tzAnchorMs;
		return formatHeatmapZoneLabel(heatmapTimeZone, atMs);
	}

	const dayIndexByDate = $derived.by(() => {
		const map = new Map<string, number>();
		for (let i = 0; i < days.length; i++) {
			map.set(days[i].date, i);
		}
		return map;
	});

	const CELL_BASE_CLASS =
		'inline-flex h-6 w-full cursor-pointer items-center justify-center rounded-[4px] border transition-[border-color,box-shadow] duration-150 focus-visible:outline-2 focus-visible:outline-offset-0 focus-visible:outline-focus-ring';
	const POPOVER_RING_CLASS = 'ring-2 ring-focus-ring ring-offset-1 ring-offset-surface';
	const legendScale = $derived(heatmapLegendScale(heatmap, metric));

	let highlightedCellEl: HTMLElement | null = null;

	// Update hover/selection ring in O(1) on at most 2 DOM nodes instead of re-evaluating all 720 cells on mouseenter.
	$effect(() => {
		const target = shownCell;
		const open = popoverCell;
		const root = gridEl;
		const prev = highlightedCellEl;
		let next: HTMLElement | null = null;
		if (root && target && (!open || !isSameCell(open, target))) {
			const rowIdx = dayIndexByDate.get(target.date);
			if (rowIdx !== undefined) {
				next = root.querySelector<HTMLElement>(`[data-row="${rowIdx}"][data-hour="${target.hour}"]`);
			}
		}
		if (prev && prev !== next) {
			prev.classList.remove('ring-1', 'ring-fg-primary');
		}
		if (next) {
			next.classList.add('ring-1', 'ring-fg-primary');
		}
		highlightedCellEl = next;
	});

	const peakTzLabel = $derived.by(() => {
		if (!heatmap?.peakDate || heatmap.peakHour == null) return tzLabel;
		const peakDay = days.find((d) => d.date === heatmap.peakDate);
		const peakCell = peakDay?.cells.find((c) => c.hour === heatmap.peakHour);
		return cellZoneLabel(peakCell, peakDay?.cells);
	});

	$effect(() => {
		void heatmap;
		activeCell = null;
		hoveredCell = null;
		closeCellPopover();
	});

	function isSameCell(a: HeatmapCellDto | null, b: HeatmapCellDto): boolean {
		return a?.date === b.date && a.hour === b.hour;
	}

	function selectCell(cell: HeatmapCellDto) {
		activeCell = cell;
		hoveredCell = null;
	}

	function toggleCellPopover(cell: HeatmapCellDto, anchor: HTMLElement, event: MouseEvent | null = null) {
		selectCell(cell);
		if (popoverCell && isSameCell(popoverCell, cell)) {
			closeCellPopover();
			return;
		}
		popoverCell = cell;
		popoverTriggerEl = anchor;
		popoverAnchor = createPointerAxisAnchor(anchor, event);
	}

	function closeCellPopover() {
		popoverCell = null;
		popoverAnchor = null;
		popoverTriggerEl = null;
	}

	const ARROW_STEPS: Record<string, { row: number; hour: number }> = {
		ArrowUp: { row: -1, hour: 0 },
		ArrowDown: { row: 1, hour: 0 },
		ArrowLeft: { row: 0, hour: -1 },
		ArrowRight: { row: 0, hour: 1 }
	};

	function moveFocus(e: KeyboardEvent, row: number, hour: number) {
		const step = ARROW_STEPS[e.key];
		if (!step) return;
		e.preventDefault();
		gridEl
			?.querySelector<HTMLElement>(`[data-row="${row + step.row}"][data-hour="${hour + step.hour}"]`)
			?.focus();
	}

	function openPeakCell() {
		if (!heatmap?.peakDate || heatmap.peakHour == null) return;
		const row = days.findIndex((d) => d.date === heatmap.peakDate);
		if (row < 0) return;
		const cell = days[row].cells[heatmap.peakHour];
		if (!cell) return;
		const anchor = gridEl?.querySelector<HTMLElement>(`[data-row="${row}"][data-hour="${heatmap.peakHour}"]`);
		if (!anchor) return;
		anchor.focus();
		toggleCellPopover(cell, anchor, null);
	}
</script>

<div
	class={cn(
		'flex flex-col gap-3.5 rounded-xl border border-border bg-surface p-4 shadow-xs transition-opacity duration-150 dark:shadow-none',
		refreshing && days.length > 0 && 'opacity-65'
	)}
>
	<div class="flex flex-wrap items-center justify-between gap-2">
		<div>
			<div class="flex flex-wrap items-center gap-2">
				<h3 class="font-heading text-sm font-semibold text-fg-primary">
					Viewing Heatmap ({range})
				</h3>
				{#if heatmap?.peakDate && heatmap.peakHour != null}
					<button
						type="button"
						onclick={openPeakCell}
						class="inline-flex min-h-7 cursor-pointer items-center gap-1 rounded-full border border-accent/35 bg-accent-soft/70 px-2.5 py-0.5 text-xs text-accent-hi transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-accent/65 hover:bg-accent-soft focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100"
					>
						<span class="font-medium">Peak</span>
						<span aria-hidden="true" class="text-accent-hi/60">·</span>
						<span class="font-mono font-semibold tabular-nums">
							{heatmap.peakDayName} {formatCalendarMonthDay(heatmap.peakDate, dateFormat)} {formatHourOfDay(heatmap.peakHour, timeFormat)} {peakTzLabel}
						</span>
					</button>
				{/if}
			</div>
			<p class="mt-0.5 text-xs text-fg-muted">
				{tzLabel} · Shaded by {metric === 'duration' ? 'watch time' : 'play count'}{#if rangeNote}{' · '}{rangeNote}{/if}
			</p>
		</div>

		<SegmentedControl
			options={HEATMAP_RANGE_OPTIONS}
			value={range}
			onchange={onchangeRange}
			label="Heatmap time range"
			mono
		/>
	</div>

	<div class="[overflow-anchor:none]">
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
			<div class="flex items-center gap-2">
				<Skeleton tone="muted" class="h-3 w-18 shrink-0" />
				<div class="grid flex-1 grid-cols-4 gap-2">
					{#each [0, 1, 2, 3] as q (q)}
						<Skeleton tone="muted" class="h-3 w-10" />
					{/each}
				</div>
				<Skeleton tone="muted" class="h-3 w-10 shrink-0" />
			</div>
			{#each [0, 1, 2, 3, 4, 5, 6] as rowIdx (rowIdx)}
				<div class="flex items-center gap-2">
					<Skeleton class="h-4 w-18 shrink-0" />
					<div class="grid flex-1 grid-cols-4 gap-2">
						{#each [0, 1, 2, 3] as q (q)}
							<div class="grid grid-cols-6 gap-[3px]">
								{#each [0, 1, 2, 3, 4, 5] as cellIdx (cellIdx)}
									<Skeleton
										tone={(rowIdx + q + cellIdx) % 3 === 0 ? 'default' : 'muted'}
										rounded="sm"
										class="h-4 w-full"
									/>
								{/each}
							</div>
						{/each}
					</div>
					<Skeleton tone="muted" class="h-3.5 w-10 shrink-0" />
				</div>
			{/each}
		</div>
	{:else if days.length === 0}
		<div class="flex h-40 items-center justify-center rounded-lg bg-elevated/50 text-xs text-fg-muted">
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
		<div
			bind:this={gridEl}
			onmouseleave={() => (hoveredCell = null)}
			role="group"
			aria-label="Plays by day and hour"
			class="flex flex-col gap-1"
		>
			<!-- Hour axis labels aligned with the 4 six-hour quadrants -->
			<div class="flex items-center gap-2">
				<span class="w-18 shrink-0 truncate font-mono text-[length:var(--text-chart-tick)] text-fg-muted">{tzLabel}</span>
				<div class="grid flex-1 grid-cols-4 gap-2">
					{#each QUADRANTS as quadrant (quadrant[0])}
						<div class="grid grid-cols-6 gap-[3px]">
							{#each quadrant as hour (hour)}
								<span
									class={cn(
										'text-center font-mono text-[length:var(--text-chart-tick)] tabular-nums',
										MAJOR_TICKS.has(hour) ? 'font-medium text-fg-secondary' : 'text-fg-muted'
									)}
								>
									{MAJOR_TICKS.has(hour) || MINOR_TICKS.has(hour) ? formatHeatmapHourTick(hour, timeFormat) : ''}
								</span>
							{/each}
						</div>
					{/each}
				</div>
				<span class="w-11 shrink-0 text-right font-mono text-[length:var(--text-chart-tick)] text-fg-muted">
					{metric === 'duration' ? 'Time' : 'Total'}
				</span>
			</div>

			<!-- First 7 calendar days stay anchored; days 8..30 unfold/collapse synchronously with zero hollow void -->
			{#each primaryDays as day, row (day.date)}
				<div
					class="flex items-center gap-2"
					data-testid="heatmap-day"
				>
					<span class="w-18 shrink-0 whitespace-nowrap font-mono text-[length:var(--text-chart-tick)] text-fg-muted tabular-nums">
						<span class="font-medium text-fg-secondary">{day.dayName}</span>
						{formatCalendarMonthDay(day.date, dateFormat)}
					</span>
					<div class="grid flex-1 grid-cols-4 gap-2">
						{#each QUADRANTS as quadrant (quadrant[0])}
							<div class="grid grid-cols-6 gap-[3px]">
								{#each quadrant as hour (hour)}
									{@const cell = day.cells[hour]}
									{#if cell}
										{@const isTabStop = activeCell
											? isSameCell(activeCell, cell)
											: row === 0 && cell.hour === 0}
										{@const isPopoverCell = isSameCell(popoverCell, cell)}
										{@const isPeakCell = Boolean(
											heatmap?.peakDate === cell.date &&
												heatmap?.peakHour === cell.hour &&
												cell.playCount > 0
										)}
										{@const desc = heatmapCellDescription(cell, dateFormat, timeFormat, cellZoneLabel(cell, day.cells))}
										<button
											type="button"
											data-row={row}
											data-hour={cell.hour}
											data-peak={isPeakCell ? 'true' : undefined}
											tabindex={isTabStop ? 0 : -1}
											aria-label={desc}
											aria-haspopup="dialog"
											aria-expanded={isPopoverCell}
											title={desc}
											onmouseenter={() => (hoveredCell = cell)}
											onfocus={() => selectCell(cell)}
											onclick={(e) => toggleCellPopover(cell, e.currentTarget, e)}
											onkeydown={(e) => moveFocus(e, row, cell.hour)}
											class={`${CELL_BASE_CLASS} ${heatmapCellIntensityClass(cell, heatmap, metric)}${isPopoverCell ? ` ${POPOVER_RING_CLASS}` : ''}`}
										>
											{#if isPeakCell}
												<span
													aria-hidden="true"
													data-testid="heatmap-peak-marker"
													class="h-1.5 w-1.5 rounded-full bg-surface shadow-xs"
												></span>
											{/if}
										</button>
									{/if}
								{/each}
							</div>
						{/each}
					</div>
					<span
						class={cn(
							'w-11 shrink-0 text-right font-mono text-xs tabular-nums',
							day.totalPlays > 0 ? 'font-medium text-fg-secondary' : 'text-fg-muted'
						)}
					>
						{formatCompactDayTotal(day, metric)}
					</span>
				</div>
			{/each}

			{#if extraDays.length > 0}
				<div
					in:modalBanner={{ duration: prefersReducedMotion() ? 0 : 210, slideY: 0 }}
					out:modalBanner={{ duration: prefersReducedMotion() ? 0 : 165, slideY: 0, easing: easeInQuad }}
					class="flex flex-col gap-1 [overflow-anchor:none]"
				>
					{#each extraDays as day, extraIdx (day.date)}
						{@const row = extraIdx + 7}
						{@const startsNewWeek = days[row - 1]?.dayOfWeek === 0}
						<div
							class={cn('flex items-center gap-2', startsNewWeek && 'mt-1.5 border-t border-border/60 pt-1.5')}
							data-testid="heatmap-day"
						>
							<span class="w-18 shrink-0 whitespace-nowrap font-mono text-[length:var(--text-chart-tick)] text-fg-muted tabular-nums">
								<span class="font-medium text-fg-secondary">{day.dayName}</span>
								{formatCalendarMonthDay(day.date, dateFormat)}
							</span>
							<div class="grid flex-1 grid-cols-4 gap-2">
								{#each QUADRANTS as quadrant (quadrant[0])}
									<div class="grid grid-cols-6 gap-[3px]">
										{#each quadrant as hour (hour)}
											{@const cell = day.cells[hour]}
											{#if cell}
												{@const isTabStop = activeCell ? isSameCell(activeCell, cell) : false}
												{@const isPopoverCell = isSameCell(popoverCell, cell)}
												{@const isPeakCell = Boolean(
													heatmap?.peakDate === cell.date &&
														heatmap?.peakHour === cell.hour &&
														cell.playCount > 0
												)}
												{@const desc = heatmapCellDescription(cell, dateFormat, timeFormat, cellZoneLabel(cell, day.cells))}
												<button
													type="button"
													data-row={row}
													data-hour={cell.hour}
													data-peak={isPeakCell ? 'true' : undefined}
													tabindex={isTabStop ? 0 : -1}
													aria-label={desc}
													aria-haspopup="dialog"
													aria-expanded={isPopoverCell}
													title={desc}
													onmouseenter={() => (hoveredCell = cell)}
													onfocus={() => selectCell(cell)}
													onclick={(e) => toggleCellPopover(cell, e.currentTarget, e)}
													onkeydown={(e) => moveFocus(e, row, cell.hour)}
													class={`${CELL_BASE_CLASS} ${heatmapCellIntensityClass(cell, heatmap, metric)}${isPopoverCell ? ` ${POPOVER_RING_CLASS}` : ''}`}
												>
													{#if isPeakCell}
														<span
															aria-hidden="true"
															data-testid="heatmap-peak-marker"
															class="h-1.5 w-1.5 rounded-full bg-surface shadow-xs"
														></span>
													{/if}
												</button>
											{/if}
										{/each}
									</div>
								{/each}
							</div>
							<span
								class={cn(
									'w-11 shrink-0 text-right font-mono text-xs tabular-nums',
									day.totalPlays > 0 ? 'font-medium text-fg-secondary' : 'text-fg-muted'
								)}
							>
								{formatCompactDayTotal(day, metric)}
							</span>
						</div>
					{/each}
				</div>
			{/if}
		</div>
	{/if}
	</div>

	<Popover
		open={popoverCell !== null}
		onOpenChange={(open) => {
			if (!open) closeCellPopover();
		}}
		customAnchor={popoverAnchor}
		side="top"
		testId="heatmap-cell-popover"
		ariaLabel={popoverCell ? `Plays ${heatmapCellDescription(popoverCell, dateFormat, timeFormat, cellZoneLabel(popoverCell))}` : undefined}
		onInteractOutside={(e) => {
			if (popoverTriggerEl && e.target instanceof Node && popoverTriggerEl.contains(e.target)) e.preventDefault();
		}}
		onEscapeKeydown={() => (refocusAnchor = popoverTriggerEl)}
		onCloseAutoFocus={(e) => {
			e.preventDefault();
			refocusAnchor?.focus();
			refocusAnchor = null;
		}}
		class="w-80"
	>
		{#if popoverCell}
					{@const cell = popoverCell}
					<div class="flex flex-col gap-2">
						<div>
							<p class="font-mono text-xs font-semibold text-accent-hi">
								{cell.dayName} {formatCalendarDate(cell.date, dateFormat)} · {formatHourSlot(cell.hour, timeFormat, cellZoneLabel(cell))}
							</p>
							<p class="text-xs text-fg-secondary">
								{cell.playCount} {cell.playCount === 1 ? 'play' : 'plays'} · {formatDurationSec(cell.watchDurationSec)}
							</p>
						</div>

						{#if cell.playCount === 0}
							<p class="text-xs text-fg-muted">No plays recorded in this hour.</p>
						{:else if cellPlays?.status === 'error'}
							<div role="alert" class="flex items-center justify-between gap-2 text-xs text-danger">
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
							<ul class="flex flex-col divide-y divide-border border-y border-border">
								{#each cellPlays.items as item (item.id)}
									{@const titles = formatMediaTitle(item)}
									<li class="flex items-baseline gap-2 py-1.5 text-xs">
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
							<div role="status" aria-busy="true" class="flex flex-col gap-2 py-1">
								<span class="sr-only">Loading plays…</span>
								{#each [0, 1, 2] as idx (idx)}
									<div class="flex items-center justify-between gap-2">
										<Skeleton class="h-3.5 w-36" />
										<Skeleton tone="muted" class="h-3.5 w-12" />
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
									closeCellPopover();
									onInspectHour(window);
								}}
								class="inline-flex min-h-6 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<span>{onInspectHour ? 'Filter in Playback Log' : 'View all in History'}</span>
								<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
							</a>
						{/if}
					</div>
				{/if}
	</Popover>

	<!-- Clean hairline footer: active cell readout + intensity scale -->
	<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3 text-xs">
		<div class="text-xs text-fg-primary" data-testid="heatmap-cell-readout">
			{#if shownCell}
				<span class="font-mono font-semibold text-accent-hi tabular-nums">
					{shownCell.dayName} {formatCalendarDate(shownCell.date, dateFormat)} · {formatHourSlot(shownCell.hour, timeFormat, cellZoneLabel(shownCell))}
				</span>
				<span class="font-mono text-fg-secondary tabular-nums">
					— {shownCell.playCount} {shownCell.playCount === 1 ? 'play' : 'plays'} · {formatDurationSec(shownCell.watchDurationSec)}
				</span>
			{:else if heatmap && heatmap.totalPlays > 0}
				<span class="text-fg-secondary">
					<span class="font-mono tabular-nums">{heatmap.totalPlays.toLocaleString()}</span>
					{heatmap.totalPlays === 1 ? 'play' : 'plays'} ·
					<span class="font-mono tabular-nums">{formatDurationSec(heatmap.totalWatchDurationSec)}</span>
					total watch time
				</span>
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
				<span title={step.title} class={cn('h-2.5 w-2.5 -translate-y-[0.5px] rounded-[2px]', step.colorClass)}></span>
			{/each}
			<span>
				{#if legendScale.peakLabel}
					Peak (<span class="font-mono tabular-nums">{legendScale.peakLabel}</span>)
				{:else}
					Peak
				{/if}
			</span>
		</div>
	</div>
</div>
