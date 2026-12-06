<script lang="ts">
	import ChevronLeft from '@lucide/svelte/icons/chevron-left';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import type { AnalyticsMetricPreference, DailyPlayStatDto, StatsRange } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatCalendarDate,
		formatCalendarMonthDay,
		formatCount,
		formatDurationSec,
		mediaUserLabel,
		zonedDateBoundsMs
	} from '$lib/utils';

	export interface ViewerLegendEntry {
		id: string;
		label: string;
		colorClass: string;
	}

	type Props = {
		dailyDays: DailyPlayStatDto[];
		peakDay: DailyPlayStatDto | null;
		range: StatsRange;
		metric: AnalyticsMetricPreference;
		legend: ViewerLegendEntry[];
		colorMap: Map<string, string>;
		otherColorClass: string;
		byViewer: boolean;
		highlightedViewer: string | null;
		selectedServerId?: string | null;
		userId?: string | null;
		timeZone?: string | null;
		loading?: boolean;
		formatTick: (value: number) => string;
		onToggleByViewer: () => void;
		onToggleHighlightViewer: (label: string) => void;
	};

	let {
		dailyDays,
		peakDay,
		range,
		metric,
		legend,
		colorMap,
		otherColorClass,
		byViewer,
		highlightedViewer,
		selectedServerId = null,
		userId = null,
		timeZone = null,
		loading = false,
		formatTick,
		onToggleByViewer,
		onToggleHighlightViewer
	}: Props = $props();

	const WINDOW_SIZE = 7;
	const WEEKDAY_SHORT = ['Sun', 'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat'];

	let windowEnd = $state(0);
	let selectedDate = $state<string | null>(null);
	let pageDirection = $state<'left' | 'right' | null>(null);

	function dayValue(day: DailyPlayStatDto): number {
		return metric === 'duration' ? day.watchDurationSec : day.playCount;
	}

	function dayHistoryHref(isoDate: string): string {
		const params = new URLSearchParams();
		const bounds = zonedDateBoundsMs(isoDate, timeZone ?? preferencesStore.prefs.timeZone ?? 'UTC');
		if (bounds) {
			params.set('from', new Date(bounds.startOfDayMs).toISOString());
			params.set('to', new Date(bounds.endOfDayMs).toISOString());
		} else {
			params.set('from', `${isoDate}T00:00:00.000Z`);
			params.set('to', `${isoDate}T23:59:59.999Z`);
		}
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

	function shortWeekday(isoDate: string): string {
		const m = /^(\d{4})-(\d{2})-(\d{2})$/.exec(isoDate);
		if (!m) return '';
		const dow = new Date(Date.UTC(Number(m[1]), Number(m[2]) - 1, Number(m[3]))).getUTCDay();
		return WEEKDAY_SHORT[dow] ?? '';
	}

	function shortDayNumber(isoDate: string): string {
		return isoDate.slice(8, 10) || isoDate;
	}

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
	const peakInCurrentWindow = $derived(
		peakDay !== null && visibleDays.some((d) => d.date === peakDay.date)
	);

	const dateFormat = $derived(preferencesStore.prefs.dateFormat);
	const windowLabel = $derived.by(() => {
		const first = visibleDays[0];
		const last = visibleDays.at(-1);
		if (!first || !last) return '';
		if (first.date === last.date) return formatCalendarMonthDay(first.date, dateFormat);
		return `${formatCalendarMonthDay(first.date, dateFormat)} – ${formatCalendarMonthDay(last.date, dateFormat)}`;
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
	<!-- Header -->
	<div class="flex flex-col gap-1.5">
		<div class="flex items-center justify-between gap-2">
			<h3 class="font-heading text-sm font-semibold text-fg-primary">
				{metric === 'duration' ? 'Watch Time Per Day' : 'Plays Per Day'} ({range})
			</h3>
			{#if legend.length > 1}
				<button
					type="button"
					aria-pressed={byViewer}
					onclick={onToggleByViewer}
					class={cn(
						'inline-flex min-h-7 shrink-0 cursor-pointer items-center rounded-lg border px-2.5 py-1 font-heading text-xs font-semibold transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.97] motion-reduce:active:scale-100',
						byViewer
							? 'border-cyan/60 bg-cyan-soft text-cyan-hi'
							: 'border-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
					)}
				>
					By viewer
				</button>
			{/if}
		</div>

		{#if peakDay && dayValue(peakDay) > 0}
			{@const peakText =
				metric === 'duration'
					? formatDurationSec(peakDay.watchDurationSec)
					: formatCount(peakDay.playCount, 'play', 'plays')}
			{@const peakDateShort = formatCalendarMonthDay(peakDay.date, dateFormat)}
			<div class="flex items-center justify-between gap-2 text-xs">
				{#if !peakInCurrentWindow}
					<button
						type="button"
						onclick={jumpToPeak}
						class="inline-flex min-h-6 cursor-pointer items-center gap-1 font-mono text-xs font-medium text-cyan-hi tabular-nums hover:underline"
					>
						Peak: {peakText} ({peakDateShort})
					</button>
				{:else}
					<span class="font-mono text-xs text-fg-secondary tabular-nums">
						Peak: {peakText} ({peakDateShort})
					</span>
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
						'inline-flex min-h-7 cursor-pointer items-center gap-1.5 rounded-md border px-2 py-0.5 text-xs transition-[background-color,border-color,color,opacity,transform] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.97] motion-reduce:active:scale-100',
						active
							? 'border-cyan/60 bg-cyan-soft font-semibold text-cyan-hi'
							: highlightedViewer !== null
								? 'border-border bg-surface text-fg-muted opacity-65'
								: 'border-border bg-surface text-fg-primary'
					)}
				>
					<span class={cn('h-2 w-2 rounded-full', entry.colorClass)}></span>
					<span>{entry.label}</span>
				</button>
			{/each}
		</div>
	{/if}

	{#if dailyDays.length === 0 || maxValue === 0}
		<div class="flex h-36 items-center justify-center rounded-lg bg-elevated/50 text-xs text-fg-muted">
			{loading ? 'Loading stats…' : 'No plays in this range'}
		</div>
	{:else}
		{#if hasMultipleWindows}
			<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-1.5 py-1">
				<button
					type="button"
					disabled={!canPrev}
					onclick={() => stepWindow(-WINDOW_SIZE)}
					aria-label="Previous 7 days"
					class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-colors hover:bg-surface hover:text-fg-primary disabled:pointer-events-none disabled:opacity-35"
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
					aria-label="Next 7 days"
					class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-colors hover:bg-surface hover:text-fg-primary disabled:pointer-events-none disabled:opacity-35"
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
						aria-label={metric === 'duration' ? 'Watch time per day' : 'Plays per day'}
						class={cn(
							'relative z-[1] grid h-36 grid-cols-7 gap-1.5 py-1',
							pageDirection === 'left'
								? 'animate-slide-from-left'
								: pageDirection === 'right'
									? 'animate-slide-from-right'
									: ''
						)}
					>
						{#each visibleDays as day, dayIdx (day.date)}
							{@const val = dayValue(day)}
							{@const isSelected = selectedDay?.date === day.date}
							{@const isPeak = !byViewer && peakDay?.date === day.date && val > 0}
							{@const segments = buildSegments(day)}
							{@const formattedDate = formatCalendarDate(day.date, dateFormat)}
							{@const dayNum = shortDayNumber(day.date)}
							{@const weekday = shortWeekday(day.date)}
							{@const playsText = formatCount(day.playCount, 'play', 'plays')}
							<button
								type="button"
								aria-pressed={isSelected}
								aria-label={`${dayNum} ${weekday}, ${formattedDate}: ${playsText}, ${formatDurationSec(day.watchDurationSec)}`}
								onclick={() => (selectedDate = day.date)}
								class={cn(
									'group flex h-full min-w-0 cursor-pointer flex-col items-center justify-end gap-1 rounded-md px-0.5 transition-colors focus-visible:outline-none',
									isSelected ? 'bg-elevated/80' : 'hover:bg-elevated/45'
								)}
							>
								<div class="relative w-full flex-1">
									{#if segments.length > 0}
										<div
											class="animate-segments-reveal absolute inset-x-0.5 bottom-0 flex flex-col-reverse overflow-hidden rounded-t-sm transition-[height,opacity] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
											style:animation-delay={`${dayIdx * 16}ms`}
											style:height={`${barHeightPct(val)}%`}
										>
											{#each segments as seg, segIdx (seg.id || `${seg.label}:${segIdx}`)}
												{@const segPct = val > 0 ? (seg.value / val) * 100 : 0}
												{@const isDimmed =
													highlightedViewer !== null && seg.id !== highlightedViewer && seg.label !== highlightedViewer}
												<div
													class={cn(
														'min-h-[2px] w-full transition-opacity duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
														seg.colorClass,
														isDimmed && 'opacity-20'
													)}
													style:height={`${segPct}%`}
												></div>
											{/each}
										</div>
									{:else}
										<div
											class={cn(
												'absolute inset-x-0.5 bottom-0 rounded-t-sm transition-[height,background-color] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
												val <= 0
													? 'bg-border-strong/55'
													: isPeak
														? 'bg-chart-1'
														: 'bg-chart-2/85'
											)}
											style:height={`${barHeightPct(val)}%`}
										></div>
									{/if}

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
										{dayNum}
									</span>
									<span class="font-mono text-[length:var(--text-chart-tick)] text-fg-muted">
										{weekday}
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
							{formatCalendarDate(selectedDay.date, dateFormat)}
						</span>
						{#if peakDay?.date === selectedDay.date && dayValue(selectedDay) > 0}
							<Tag tone="neutral">Peak</Tag>
						{/if}
					</div>
					<span class="font-mono text-xs font-medium text-cyan-hi tabular-nums">
						{formatCount(selectedDay.playCount, 'play', 'plays')} · {formatDurationSec(selectedDay.watchDurationSec)}
					</span>
				</div>

				{#if selectedDay.playCount === 0}
					<p class="text-xs text-fg-muted">No plays recorded</p>
				{:else}
					{#if selectedDay.users.length > 0}
						<div class="flex flex-wrap gap-1.5">
							{#each selectedDay.users as viewer (viewer.userId)}
								{@const viewerColor = byViewer && legend.length > 1 ? (colorMap.get(viewer.userId) ?? otherColorClass) : null}
								{#if authStore.isAdmin}
									<a
										href={`/users/${encodeURIComponent(viewer.userId)}`}
										class="inline-flex items-center gap-1.5 rounded-md border border-border bg-surface px-2 py-0.5 text-xs text-fg-primary transition-colors hover:border-cyan/60 hover:text-cyan-hi"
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
									<span class="inline-flex items-center gap-1.5 text-xs text-fg-primary">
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

					{#if selectedDay.media.length > 0}
						<div class="flex max-h-44 flex-col divide-y divide-border/70 overflow-y-auto border-t border-border/70 pt-1">
							{#each selectedDay.media as item, itemIdx (`${item.serverId ?? ''}:${item.mediaType}:${item.ratingKey}:${item.grandparentTitle ?? ''}:${item.title}:${itemIdx}`)}
								{@const displayTitle = item.mediaType.toLowerCase() === 'track' && item.grandparentTitle
									? `${item.grandparentTitle} · ${item.title}`
									: item.title}
								<button
									type="button"
									onclick={(e) => {
										const sid = item.serverId?.trim() || selectedServerId || null;
										void mediaDetailsModal.open(item.ratingKey, {
											preferSeries: item.mediaType === 'show',
											...(sid ? { serverId: sid } : {}),
											mediaAvailable: item.mediaAvailable,
											title: displayTitle,
											...(item.mediaType.toLowerCase() === 'track' ? { historyQuery: item.title } : {}),
											serverName: sid ? serversStore.byId(sid)?.name : null,
											anchorEl: e.currentTarget
										});
									}}
									class="group flex min-h-9 w-full cursor-pointer items-center justify-between gap-2 py-1.5 text-left transition-colors hover:text-cyan-hi"
								>
									<div class="min-w-0">
										<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
											{displayTitle}
										</p>
										<p class="truncate text-xs text-fg-muted">
											{dailyMediaKindLabel(item.mediaType)}{item.users.length > 0 ? ` · ${item.users.join(', ')}` : ''}
										</p>
									</div>
									<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
										{formatCount(item.playCount, 'play', 'plays')} · {formatDurationSec(item.watchDurationSec)}
									</span>
								</button>
							{/each}
						</div>
					{:else}
						<div class="border-t border-border/70 pt-1.5">
							<a
								href={dayHistoryHref(selectedDay.date)}
								class="inline-flex min-h-6 items-center font-heading text-xs font-semibold text-cyan-hi hover:underline"
							>
								View plays in log →
							</a>
						</div>
					{/if}
				{/if}
			</div>
		{/if}
	{/if}
</div>
