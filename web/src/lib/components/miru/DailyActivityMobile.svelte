<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import type {
		AnalyticsMetricPreference,
		DailyMediaPlayDto,
		DailyPlayStatDto,
		StatsGranularity,
		StatsRange
	} from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		formatActivityBucketHeading,
		formatActivityBucketShort,
		formatDurationSec,
		zonedDateRangeBoundsMs
	} from '$lib/format/datetime';
	import { formatCount } from '$lib/format/numbers';
	import { mediaUserLabel } from '$lib/format/streams';
	import { cn } from '$lib/utils';

	export interface ViewerLegendEntry {
		id: string;
		label: string;
		colorClass: string;
	}

	export type DailyMediaState =
		| { status: 'idle' }
		| { status: 'loading' }
		| { status: 'loaded'; items: DailyMediaPlayDto[] }
		| { status: 'error'; message: string };

	type Props = {
		dailyDays: DailyPlayStatDto[];
		peakDay: DailyPlayStatDto | null;
		range: StatsRange;
		metric: AnalyticsMetricPreference;
		granularity?: StatsGranularity;
		legend: ViewerLegendEntry[];
		colorMap: Map<string, string>;
		otherColorClass: string;
		byViewer: boolean;
		highlightedViewer: string | null;
		selectedServerId?: string | null;
		userId?: string | null;
		timeZone?: string | null;
		loading?: boolean;
		dailyMediaState?: DailyMediaState;
		onRetryDailyMedia?: () => void;
		onSelectedDateChange?: (date: string | null) => void;
		formatTick: (value: number) => string;
		onToggleByViewer: () => void;
		onToggleHighlightViewer: (label: string) => void;
		onInspectDay?: (window: { from: string; to: string }) => void;
		headingLevel?: 'h2' | 'h3';
	};

	let {
		dailyDays,
		peakDay,
		range,
		metric,
		granularity = 'day',
		legend,
		colorMap,
		otherColorClass,
		byViewer,
		highlightedViewer,
		selectedServerId = null,
		userId = null,
		timeZone = null,
		loading = false,
		dailyMediaState = { status: 'idle' },
		onRetryDailyMedia,
		onSelectedDateChange,
		formatTick,
		onToggleByViewer,
		onToggleHighlightViewer,
		onInspectDay,
		headingLevel = 'h3'
	}: Props = $props();

	const WINDOW_SIZE = 7;
	const WEEKDAY_SHORT = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];
	const MONTH_SHORT = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];

	let windowEnd = $state(0);
	let selectedDate = $state<string | null>(null);
	let pageDirection = $state<'left' | 'right' | null>(null);
	let playedMediaScrollEl: HTMLDivElement | undefined = $state();

	$effect(() => {
		void selectedDate;
		if (playedMediaScrollEl) playedMediaScrollEl.scrollTop = 0;
	});

	function dayValue(day: DailyPlayStatDto): number {
		return metric === 'duration' ? day.watchDurationSec : day.playCount;
	}

	function bucketWindow(bucket: Pick<DailyPlayStatDto, 'date' | 'endDate'>): { from: string; to: string } {
		const bounds = zonedDateRangeBoundsMs(
			bucket.date,
			bucket.endDate,
			timeZone ?? preferencesStore.prefs.timeZone ?? 'UTC'
		);
		if (bounds) {
			return {
				from: new Date(bounds.fromMs).toISOString(),
				to: new Date(bounds.toMs).toISOString()
			};
		}
		return {
			from: `${bucket.date}T00:00:00.000Z`,
			to: `${bucket.endDate ?? bucket.date}T23:59:59.999Z`
		};
	}

	function bucketHistoryHref(bucket: Pick<DailyPlayStatDto, 'date' | 'endDate'>): string {
		const params = new URLSearchParams(bucketWindow(bucket));
		if (selectedServerId) params.set('serverId', selectedServerId);
		if (userId) params.set('userId', userId);
		return `/history?${params.toString()}`;
	}

	function userDisplayLabel(user: {
		displayName?: string | null;
		username: string;
		deactivated?: boolean;
	}): string {
		return mediaUserLabel(user.displayName?.trim() || user.username, user.deactivated);
	}

	function dailyMediaKindLabel(mediaType: string): string {
		const normalized = mediaType.toLowerCase();
		if (normalized === 'show' || normalized === 'episode') return 'TV Show';
		if (normalized === 'movie') return 'Movie';
		if (normalized === 'track') return 'Music';
		if (normalized === 'live_tv') return 'Live TV';
		return normalized ? normalized.charAt(0).toUpperCase() + normalized.slice(1) : 'Media';
	}

	function bucketTickLabels(isoDate: string): { primary: string; secondary: string } {
		const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(isoDate);
		if (!m) return { primary: isoDate, secondary: '' };
		const year = Number(m[1]);
		const month = Number(m[2]);
		const day = Number(m[3]);
		if (granularity === 'month') {
			return { primary: MONTH_SHORT[month - 1] ?? m[2], secondary: `'${m[1].slice(2)}` };
		}
		if (granularity === 'week') {
			return { primary: m[3], secondary: MONTH_SHORT[month - 1] ?? m[2] };
		}
		const dow = new Date(Date.UTC(year, month - 1, day)).getUTCDay();
		return { primary: m[3], secondary: WEEKDAY_SHORT[dow] ?? '' };
	}

	const chartTitle = $derived.by(() => {
		const unit = granularity === 'month' ? 'Month' : granularity === 'week' ? 'Week' : 'Day';
		return `${metric === 'duration' ? 'Watch Time' : 'Plays'} Per ${unit}`;
	});
	const chartAriaLabel = $derived.by(() => {
		const unit = granularity === 'month' ? 'month' : granularity === 'week' ? 'week' : 'day';
		return `${metric === 'duration' ? 'Watch time' : 'Plays'} per ${unit}`;
	});
	const windowUnitPlural = $derived(
		granularity === 'month' ? 'months' : granularity === 'week' ? 'weeks' : 'days'
	);

	function defaultSelectedInSlice(slice: DailyPlayStatDto[]): string | null {
		for (let i = slice.length - 1; i >= 0; i--) {
			if (dayValue(slice[i]) > 0) return slice[i].date;
		}
		return slice.at(-1)?.date ?? null;
	}

	// Reset to the latest 7-day window whenever the series changes
	$effect(() => {
		const len = dailyDays.length;
		pageDirection = null;
		windowEnd = len;
		const start = Math.max(0, len - WINDOW_SIZE);
		selectedDate = defaultSelectedInSlice(dailyDays.slice(start, len));
	});

	const effectiveEnd = $derived(
		dailyDays.length === 0 ? 0 : Math.min(Math.max(Math.min(WINDOW_SIZE, dailyDays.length), windowEnd), dailyDays.length)
	);
	const effectiveStart = $derived(Math.max(0, effectiveEnd - WINDOW_SIZE));
	const visibleDays = $derived(dailyDays.slice(effectiveStart, effectiveEnd));
	const canPrev = $derived(effectiveStart > 0);
	const canNext = $derived(effectiveEnd < dailyDays.length);
	const hasMultipleWindows = $derived(dailyDays.length > WINDOW_SIZE);

	const maxValue = $derived(Math.max(...dailyDays.map(dayValue), 0));
	const midTickValue = $derived.by(() => {
		if (maxValue < 2) return null;
		const half = Math.round(maxValue / 2);
		return half > 0 && half < maxValue ? half : null;
	});
	const maxTickLabel = $derived(maxValue > 0 ? formatTick(maxValue) : '');
	const midTickLabel = $derived(midTickValue !== null ? formatTick(midTickValue) : null);
	const zeroTickLabel = $derived(formatTick(0));
	const showMidTick = $derived(
		midTickLabel !== null && midTickLabel !== maxTickLabel && midTickLabel !== zeroTickLabel
	);

	const selectedDay = $derived(
		visibleDays.find((d) => d.date === selectedDate) ?? visibleDays.at(-1) ?? null
	);

	$effect(() => {
		onSelectedDateChange?.(selectedDay?.date ?? null);
	});

	const resolvedMediaState = $derived.by<DailyMediaState>(() => {
		if (!selectedDay || selectedDay.playCount === 0) return { status: 'idle' };
		if (selectedDay.media.length > 0) return { status: 'loaded', items: selectedDay.media };
		return dailyMediaState;
	});
	const peakInCurrentWindow = $derived(
		peakDay !== null && visibleDays.some((d) => d.date === peakDay.date)
	);

	const dateFormat = $derived(preferencesStore.prefs.dateFormat);
	const windowLabel = $derived.by(() => {
		const first = visibleDays[0];
		const last = visibleDays.at(-1);
		if (!first || !last) return '';
		const firstLabel = formatActivityBucketShort(first, granularity, dateFormat);
		if (first.date === last.date) return firstLabel;
		const lastLabel = formatActivityBucketShort(last, granularity, dateFormat);
		return `${firstLabel} – ${lastLabel}`;
	});

	function stepWindow(delta: number) {
		const len = dailyDays.length;
		if (len <= WINDOW_SIZE) return;
		const nextEnd = Math.min(len, Math.max(WINDOW_SIZE, effectiveEnd + delta));
		pageDirection = delta < 0 ? 'left' : 'right';
		windowEnd = nextEnd;
		const nextStart = Math.max(0, nextEnd - WINDOW_SIZE);
		selectedDate = defaultSelectedInSlice(dailyDays.slice(nextStart, nextEnd));
	}

	function jumpToPeak() {
		if (!peakDay) return;
		const idx = dailyDays.findIndex((d) => d.date === peakDay.date);
		if (idx < 0) return;
		const len = dailyDays.length;
		const nextEnd = Math.min(len, Math.max(WINDOW_SIZE, idx + Math.ceil(WINDOW_SIZE / 2)));
		pageDirection = nextEnd < effectiveEnd ? 'left' : nextEnd > effectiveEnd ? 'right' : null;
		windowEnd = nextEnd;
		selectedDate = peakDay.date;
	}

	function barHeightPct(value: number): number {
		if (maxValue <= 0 || value <= 0) return 2;
		return Math.max(8, Math.round((value / maxValue) * 100));
	}

	function buildSegments(day: DailyPlayStatDto): Array<{ id: string; label: string; value: number; colorClass: string }> {
		if (!byViewer || legend.length <= 1 || !day.users?.length) return [];
		const colorOrder = new Map(legend.map((item, i) => [item.id, i]));
		const bucketTotals = new Map<string, { id: string; label: string; value: number; colorClass: string; order: number }>();
		for (const u of day.users) {
			const uVal = metric === 'duration' ? u.watchDurationSec : u.playCount;
			if (uVal <= 0) continue;
			const mappedColor = colorMap.get(u.userId);
			const key = mappedColor ? u.userId : '__other__';
			const label = mappedColor ? userDisplayLabel(u) : 'Other';
			const colorClass = mappedColor ?? otherColorClass;
			const order = colorOrder.get(key) ?? 99;
			const prev = bucketTotals.get(key);
			if (prev) prev.value += uVal;
			else bucketTotals.set(key, { id: key, label, value: uVal, colorClass, order });
		}
		return Array.from(bucketTotals.values())
			.sort((a, b) => a.order - b.order)
			.map(({ id, label, value, colorClass }) => ({ id, label, value, colorClass }));
	}
</script>

<div class="flex flex-col gap-3" data-testid="daily-activity-mobile">
	<!-- Header: title on row 1, Peak + By viewer combined on one compact metadata row -->
	<div class="flex flex-col gap-2">
		{#if headingLevel === 'h2'}
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				{chartTitle} ({range})
			</h2>
		{:else}
			<h3 class="font-heading text-sm font-semibold text-fg-primary">
				{chartTitle} ({range})
			</h3>
		{/if}

		{#if (peakDay && dayValue(peakDay) > 0) || legend.length > 1}
			<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
				{#if peakDay && dayValue(peakDay) > 0}
					{@const peakText =
						metric === 'duration'
							? formatDurationSec(peakDay.watchDurationSec)
							: formatCount(peakDay.playCount, 'play', 'plays')}
					{@const peakDateShort = formatActivityBucketShort(peakDay, granularity, dateFormat)}
					{#if !peakInCurrentWindow || selectedDay?.date !== peakDay.date}
						<button
							type="button"
							onclick={jumpToPeak}
							class="inline-flex min-h-7 cursor-pointer items-center gap-1 rounded-full border border-accent/35 bg-accent-soft/70 px-2.5 py-0.5 text-xs text-accent-hi transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-accent/65 hover:bg-accent-soft focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100"
						>
							<span class="font-medium">Peak</span>
							<span aria-hidden="true" class="text-accent-hi/60">·</span>
							<span class="font-mono font-semibold tabular-nums">{peakText} ({peakDateShort})</span>
						</button>
					{:else}
						<span class="inline-flex min-h-7 items-center gap-1 rounded-full border border-border bg-elevated/70 px-2.5 py-0.5 text-xs text-fg-secondary">
							<span class="font-medium">Peak</span>
							<span aria-hidden="true" class="text-fg-muted">·</span>
							<span class="font-mono tabular-nums">{peakText} ({peakDateShort})</span>
						</span>
					{/if}
				{/if}

				{#if legend.length > 1}
					<button
						type="button"
						aria-pressed={byViewer}
						onclick={onToggleByViewer}
						class={cn(
							'ml-auto inline-flex min-h-7 shrink-0 cursor-pointer items-center rounded-lg border px-2.5 py-1 font-heading text-xs font-semibold transition-[background-color,border-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100',
							byViewer
								? 'border-accent/60 bg-accent-soft text-accent-hi'
								: 'border-input-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
						)}
					>
						By viewer
					</button>
				{/if}
			</div>
		{/if}
	</div>

	{#if byViewer && legend.length > 1}
		<div
			class="animate-panel-in flex flex-wrap items-center gap-1.5"
			role="group"
			aria-label="Highlight viewer"
		>
			{#each legend as entry (entry.id)}
				{@const active = highlightedViewer === entry.label}
				<button
					type="button"
					aria-pressed={active}
					onclick={() => onToggleHighlightViewer(entry.label)}
					class={cn(
						'inline-flex min-h-7 cursor-pointer items-center gap-1.5 rounded-md border px-2 py-0.5 text-xs transition-[background-color,border-color,color,opacity,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100',
						active
							? 'border-accent/60 bg-accent-soft font-semibold text-accent-hi'
							: highlightedViewer !== null
								? 'border-input-border bg-surface text-fg-muted opacity-65'
								: 'border-input-border bg-surface text-fg-primary'
					)}
				>
					<span class={cn('h-2 w-2 rounded-full', entry.colorClass)}></span>
					<span>{entry.label}</span>
				</button>
			{/each}
		</div>
	{/if}

	{#if loading && (dailyDays.length === 0 || maxValue === 0)}
		<div
			role="status"
			aria-busy="true"
			class="flex h-36 flex-col justify-end gap-2 rounded-lg bg-elevated/40 px-3 pt-4 pb-2.5"
		>
			<span class="sr-only">Loading stats…</span>
			<div class="flex flex-1 items-end gap-2">
				{#each [42, 70, 52, 88, 60, 76, 48] as pct, idx (idx)}
					<div class="flex h-full flex-1 flex-col items-center justify-end gap-1.5">
						<Skeleton rounded="sm" class="w-full" style={`height: ${pct}%`} />
						<Skeleton tone="muted" class="h-2.5 w-5" />
					</div>
				{/each}
			</div>
		</div>
	{:else if dailyDays.length === 0 || maxValue === 0}
		<div class="flex h-36 items-center justify-center rounded-lg bg-elevated/50 text-xs text-fg-muted">
			No plays in this range
		</div>
	{:else}
		{#if hasMultipleWindows}
			<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-1 py-0.5 sm:px-1.5 sm:py-1">
				<button
					type="button"
					disabled={!canPrev}
					onclick={() => stepWindow(-WINDOW_SIZE)}
					aria-label={`Previous ${WINDOW_SIZE} ${windowUnitPlural}`}
					class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-colors hover:bg-surface hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-35 sm:h-8 sm:w-8"
				>
					<ChevronLeft class="h-4 w-4" />
				</button>
				<span class="font-mono text-xs font-medium text-fg-primary tabular-nums" data-testid="daily-window-label">
					{windowLabel}
				</span>
				<button
					type="button"
					disabled={!canNext}
					onclick={() => stepWindow(WINDOW_SIZE)}
					aria-label={`Next ${WINDOW_SIZE} ${windowUnitPlural}`}
					class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-colors hover:bg-surface hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:pointer-events-none disabled:opacity-35 sm:h-8 sm:w-8"
				>
					<ChevronRight class="h-4 w-4" />
				</button>
			</div>
		{/if}

		<!-- 7-day bar plot (zero horizontal scroll, full-width tappable bars) -->
		<div class="flex w-full items-stretch gap-2">
			<div
				aria-hidden="true"
				data-testid="daily-mobile-y-axis"
				class="flex shrink-0 flex-col justify-between pt-1 pb-9 text-right font-mono text-[length:var(--text-chart-tick)] leading-none text-fg-muted tabular-nums select-none"
			>
				<span>{maxTickLabel}</span>
				{#if showMidTick}
					<span>{midTickLabel}</span>
				{/if}
				<span>{zeroTickLabel}</span>
			</div>

			<div class="relative min-w-0 flex-1">
				<div aria-hidden="true" class="pointer-events-none absolute inset-x-0.5 top-1 bottom-9">
					<div class="absolute inset-x-0 top-0 border-t border-dashed border-border-strong/45"></div>
					{#if showMidTick}
						<div class="absolute inset-x-0 top-1/2 border-t border-dashed border-border-strong/35"></div>
					{/if}
					<div class="absolute inset-x-0 bottom-0 border-t border-border-strong/80"></div>
				</div>

				{#key `${effectiveStart}-${effectiveEnd}`}
					<div
						role="group"
						aria-label={chartAriaLabel}
						class={cn(
							'relative z-[1] grid h-36 grid-cols-7 gap-1.5 py-1',
							pageDirection === 'left'
								? 'animate-step-from-left'
								: pageDirection === 'right'
									? 'animate-step-from-right'
									: ''
						)}
					>
						{#each visibleDays as day (day.date)}
							{@const val = dayValue(day)}
							{@const isSelected = selectedDay?.date === day.date}
							{@const isPeak = !byViewer && peakDay?.date === day.date && val > 0}
							{@const segments = buildSegments(day)}
							{@const formattedDate = formatActivityBucketHeading(day, granularity, dateFormat)}
							{@const ticks = bucketTickLabels(day.date)}
							{@const playsText = formatCount(day.playCount, 'play', 'plays')}
							<button
								type="button"
								aria-pressed={isSelected}
								aria-label={`${ticks.primary} ${ticks.secondary}, ${formattedDate}: ${playsText}, ${formatDurationSec(day.watchDurationSec)}`}
								onclick={() => (selectedDate = day.date)}
								class={cn(
									'group flex h-full min-w-0 cursor-pointer flex-col items-center justify-end gap-1 rounded-md px-0.5 transition-colors focus-visible:outline-none',
									isSelected ? 'bg-elevated/80' : 'hover:bg-elevated/45'
								)}
							>
								<div class="relative w-full flex-1">
									<div
										class={cn(
											'absolute inset-x-0.5 bottom-0 flex flex-col-reverse overflow-hidden rounded-t-sm transition-[height,background-color,opacity] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
											segments.length > 0
												? ''
												: val <= 0
													? 'bg-border-strong/55'
													: isPeak
														? 'bg-chart-1'
														: 'bg-accent'
										)}
										style:height={`${barHeightPct(val)}%`}
									>
										{#each segments as seg, segIdx (seg.id || `${seg.label}:${segIdx}`)}
											{@const segPct = val > 0 ? (seg.value / val) * 100 : 0}
											{@const isDimmed =
												highlightedViewer !== null && seg.id !== highlightedViewer && seg.label !== highlightedViewer}
											<div
												class={cn(
													'min-h-[2px] w-full transition-[height,opacity] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
													seg.colorClass,
													isDimmed && 'opacity-20'
												)}
												style:height={`${segPct}%`}
											></div>
										{/each}
									</div>

									<div
										class={cn(
											'pointer-events-none absolute inset-x-0.5 bottom-0 rounded-t-sm transition-shadow duration-150',
											'group-focus-visible:ring-2 group-focus-visible:ring-focus-ring group-focus-visible:ring-offset-1 group-focus-visible:ring-offset-surface',
											isSelected && 'ring-2 ring-focus-ring ring-offset-1 ring-offset-surface'
										)}
										style:height={`${barHeightPct(val)}%`}
									></div>
								</div>

								<div class="flex flex-col items-center gap-0.5 leading-none">
									<span
										class={cn(
											'font-mono text-[length:var(--text-chart-tick)] tabular-nums',
											isSelected || isPeak ? 'font-semibold text-fg-primary' : 'text-fg-muted'
										)}
									>
										{ticks.primary}
									</span>
									<span class="font-mono text-[length:var(--text-chart-tick)] text-fg-muted">
										{ticks.secondary}
									</span>
								</div>
							</button>
						{/each}
					</div>
				{/key}
			</div>
		</div>

		<!-- Inline selected-day breakdown (replaces cramped floating popover on touch) -->
		{#if selectedDay}
			<div
				class="animate-panel-in flex flex-col gap-2.5 rounded-lg bg-elevated p-3 text-xs"
				data-testid="daily-mobile-detail"
			>
				<div class="flex items-center justify-between gap-2">
					<div class="flex items-center gap-1.5">
						<span class="font-mono text-xs font-semibold text-fg-primary tabular-nums">
							{formatActivityBucketHeading(selectedDay, granularity, dateFormat)}
						</span>
						{#if peakDay?.date === selectedDay.date && dayValue(selectedDay) > 0}
							<Tag tone="neutral">Peak</Tag>
						{/if}
					</div>
					<span class="font-mono text-xs font-medium text-accent-hi tabular-nums">
						{formatCount(selectedDay.playCount, 'play', 'plays')} · {formatDurationSec(selectedDay.watchDurationSec)}
					</span>
				</div>

				{#if selectedDay.playCount === 0}
					<p class="text-xs text-fg-muted">No plays recorded</p>
				{:else}
					{#if authStore.isAdmin && selectedDay.users.length > 0}
						<div class="flex flex-wrap gap-1.5">
							{#each selectedDay.users as viewer (viewer.userId)}
								{@const viewerColor = byViewer && legend.length > 1 ? (colorMap.get(viewer.userId) ?? otherColorClass) : null}
								{@const canLinkViewer = !viewer.deactivated && (!selectedServerId || serversStore.supportsUserIdentity(selectedServerId))}
								{#if canLinkViewer}
									<a
										href={`/users/${encodeURIComponent(viewer.userId)}`}
										class="inline-flex min-h-7 items-center gap-1.5 rounded-md border border-input-border bg-surface px-2 py-1 text-xs text-fg-primary transition-colors hover:border-accent/60 hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
									>
										{#if viewerColor}
											<span class={cn('h-1.5 w-1.5 rounded-full', viewerColor)}></span>
										{/if}
										<span class="font-medium">{userDisplayLabel(viewer)}</span>
										<span class="font-mono text-xs text-fg-muted tabular-nums">
											{metric === 'duration' ? formatDurationSec(viewer.watchDurationSec) : viewer.playCount}
										</span>
									</a>
								{:else}
									<span
										class={cn(
											'inline-flex min-h-7 items-center gap-1.5 rounded-md border border-border bg-surface px-2 py-1 text-xs',
											viewer.deactivated ? 'text-fg-secondary' : 'text-fg-primary'
										)}
									>
										{#if viewerColor}
											<span class={cn('h-1.5 w-1.5 rounded-full', viewerColor)}></span>
										{/if}
										<span class="font-medium">{userDisplayLabel(viewer)}</span>
										<span class="font-mono text-xs text-fg-muted tabular-nums">
											{metric === 'duration' ? formatDurationSec(viewer.watchDurationSec) : viewer.playCount}
										</span>
									</span>
								{/if}
							{/each}
						</div>
					{/if}

					{#if resolvedMediaState.status === 'loading'}
						<div
							role="status"
							aria-busy="true"
							data-testid="daily-mobile-media-loading"
							class="flex flex-col gap-1.5 border-t border-border/70 pt-2"
						>
							<span class="sr-only">Loading played media…</span>
							{#each [0, 1] as idx (idx)}
								<div class="flex items-center justify-between gap-2 py-1">
									<div class="flex min-w-0 flex-1 flex-col gap-1">
										<Skeleton class="h-3.5 w-36 max-w-full" />
										<Skeleton tone="muted" class="h-3 w-20" />
									</div>
									<Skeleton tone="muted" class="h-3 w-16 shrink-0" />
								</div>
							{/each}
						</div>
					{:else if resolvedMediaState.status === 'error'}
						<div
							role="alert"
							data-testid="daily-mobile-media-error"
							class="flex items-center justify-between gap-2 border-t border-border/70 pt-2 text-xs text-danger"
						>
							<span class="min-w-0 text-pretty">{resolvedMediaState.message}</span>
							{#if onRetryDailyMedia}
								<Button variant="outline" size="sm" onclick={onRetryDailyMedia} class="min-h-8 shrink-0">
									Retry
								</Button>
							{/if}
						</div>
					{:else if resolvedMediaState.status === 'loaded' && resolvedMediaState.items.length > 0}
						<div class="border-t border-border/70">
							<div class="relative">
								<div
									bind:this={playedMediaScrollEl}
									data-testid="daily-mobile-played-media-list"
									class="miru-overlay-scroll flex max-h-48 flex-col divide-y divide-border/70 overflow-y-auto overscroll-contain pt-1 pr-2"
								>
									{#each resolvedMediaState.items as item, itemIdx (`${item.serverId ?? ''}:${item.mediaType}:${item.ratingKey}:${item.grandparentTitle ?? ''}:${item.title}:${itemIdx}`)}
										{@const normalizedType = item.mediaType.toLowerCase()}
										{@const displayTitle = normalizedType === 'track' && item.grandparentTitle
											? `${item.grandparentTitle} · ${item.title}`
											: normalizedType === 'live_tv'
												? item.grandparentTitle?.trim() || item.title
												: item.title}
										{@const sid = item.serverId?.trim() || selectedServerId || null}
										{@const canOpenDetails = serversStore.supportsMediaDetails(sid)}
										{#if canOpenDetails}
											<button
												type="button"
												onclick={(e) => {
													void mediaDetailsModal.open(item.ratingKey, {
														preferSeries: item.mediaType === 'show',
														...(sid ? { serverId: sid } : {}),
														mediaAvailable: item.mediaAvailable,
														title: displayTitle,
														...(normalizedType === 'track' ? { historyQuery: item.title } : {}),
														serverName: sid ? serversStore.byId(sid)?.name : null,
														anchorEl: e.currentTarget
													});
												}}
												class="group flex min-h-9 w-full cursor-pointer items-center justify-between gap-2 rounded-md py-1.5 text-left transition-colors hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
											>
												<div class="min-w-0">
													<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-accent-hi">
														{displayTitle}
													</p>
													<p class="truncate text-xs text-fg-muted">
														{dailyMediaKindLabel(item.mediaType)}{authStore.isAdmin && item.users.length > 0 ? ` · ${item.users.join(', ')}` : ''}
													</p>
												</div>
												<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
													{formatCount(item.playCount, 'play', 'plays')} · {formatDurationSec(item.watchDurationSec)}
												</span>
											</button>
										{:else}
											<div class="flex min-h-9 w-full items-center justify-between gap-2 rounded-md py-1.5 text-left">
												<div class="min-w-0">
													<p class="truncate font-heading text-xs font-semibold text-fg-primary">
														{displayTitle}
													</p>
													<p class="truncate text-xs text-fg-muted">
														{dailyMediaKindLabel(item.mediaType)}{authStore.isAdmin && item.users.length > 0 ? ` · ${item.users.join(', ')}` : ''}
													</p>
												</div>
												<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
													{formatCount(item.playCount, 'play', 'plays')} · {formatDurationSec(item.watchDurationSec)}
												</span>
											</div>
										{/if}
									{/each}
								</div>
								<OverlayScrollbar target={playedMediaScrollEl} />
							</div>
						</div>
					{:else if resolvedMediaState.status === 'loaded'}
						<p data-testid="daily-mobile-media-empty" class="border-t border-border/70 pt-2 text-xs text-fg-muted">
							No played media details recorded
						</p>
					{/if}

					<div class="border-t border-border/70 pt-2">
						<a
							href={bucketHistoryHref(selectedDay)}
							data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
							onclick={(e) => {
								if (onInspectDay && e.button === 0 && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey) {
									e.preventDefault();
									onInspectDay(bucketWindow(selectedDay));
								}
							}}
							class="inline-flex min-h-9 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<span>{onInspectDay ? 'Filter in Playback Log' : 'View plays in log'}</span>
							<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
						</a>
					</div>
				{/if}
			</div>
		{/if}
	{/if}
</div>
