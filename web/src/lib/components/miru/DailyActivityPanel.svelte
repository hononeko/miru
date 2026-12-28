<script lang="ts">
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import { api, unwrap } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		DailyMediaResponse,
		DailyPlayStatDto,
		StatsGranularity,
		StatsRange
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import BarChart, { type BarPoint, type BarSegment } from './BarChart.svelte';
	import DailyActivityMobile, { type DailyMediaState, type ViewerLegendEntry } from './DailyActivityMobile.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { modalBanner } from '$lib/motion';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { fillDailyPlaySeries } from '$lib/analytics/series';
	import {
		formatActivityBucketHeading,
		formatActivityBucketShort,
		formatDurationSec,
		getActivityBucketAxisParts,
		zonedDateRangeBoundsMs
	} from '$lib/format/datetime';
	import { formatCount } from '$lib/format/numbers';
	import { mediaUserLabel } from '$lib/format/streams';
	import { cn } from '$lib/utils';

	type Props = {
		playsPerDay: DailyPlayStatDto[];
		range: StatsRange;
		metric: AnalyticsMetricPreference;
		granularity?: StatsGranularity;
		selectedServerId?: string | null;
		userId?: string | null;
		/** IANA time zone used to anchor "today" when padding sparse daily series. */
		timeZone?: string | null;
		loading?: boolean;
		/** Animate vertical card height changes on desktop too (safe when not stretched beside a sibling card). */
		smoothHeight?: boolean;
		/** Optional in-page drill-down callback for filtering the Playback Log to the selected bucket. */
		onInspectDay?: (window: { from: string; to: string }) => void;
		/** Heading element level for the panel title (`h3` inside sections like History, `h2` at top level like User Detail). */
		headingLevel?: 'h2' | 'h3';
		class?: string;
	};

	let {
		playsPerDay,
		range,
		metric,
		granularity = 'day',
		selectedServerId = null,
		userId = null,
		timeZone = null,
		loading = false,
		smoothHeight = false,
		onInspectDay,
		headingLevel = 'h3',
		class: className = ''
	}: Props = $props();

	const DAILY_USER_COLORS = ['bg-chart-1', 'bg-chart-2', 'bg-chart-3', 'bg-chart-4'] as const;
	const DAILY_OTHER_COLOR = 'bg-fg-muted';

	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	let byViewer = $state(false);
	let highlightedViewer = $state<string | null>(null);
	let barChart: BarChart | undefined = $state();
	let playedMediaScrollEl: HTMLDivElement | undefined = $state();
	let desktopOpenDate = $state<string | null>(null);
	let mobileSelectedDate = $state<string | null>(null);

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

	function formatAxisTick(value: number): string {
		if (metric === 'duration') {
			if (value <= 0) return '0m';
			if (value >= 3600) {
				const hours = value / 3600;
				return hours < 10 && !Number.isInteger(Math.round(hours * 2) / 2)
					? `${Math.round(hours)}h`
					: `${Number.isInteger(hours) ? hours : hours.toFixed(hours < 10 ? 1 : 0)}h`;
			}
			return `${Math.max(1, Math.round(value / 60))}m`;
		}
		return String(Math.round(value));
	}

	const effectiveTimeZone = $derived(timeZone ?? preferencesStore.prefs.timeZone ?? undefined);

	const dailyDays = $derived(
		fillDailyPlaySeries(playsPerDay, range, Date.now(), effectiveTimeZone, granularity)
	);

	const activeDayDate = $derived(isMobile.current ? mobileSelectedDate : desktopOpenDate);
	const activeDay = $derived(
		activeDayDate ? (dailyDays.find((d) => d.date === activeDayDate) ?? null) : null
	);
	const shouldFetchDailyMedia = $derived(
		granularity === 'day' &&
			activeDay !== null &&
			!activeDay.endDate &&
			activeDay.playCount > 0 &&
			activeDay.media.length === 0
	);
	const activeDailyMediaKey = $derived.by(() => {
		if (!shouldFetchDailyMedia || !activeDay) return null;
		const tz = effectiveTimeZone ?? null;
		return userId
			? queryKeys.userDailyMedia(userId, activeDay.date, metric, selectedServerId, tz)
			: queryKeys.historyDailyMedia(activeDay.date, metric, selectedServerId, tz);
	});

	const dailyMediaQuery = createMiruQuery<DailyMediaResponse>(() => {
		const day = shouldFetchDailyMedia ? activeDay : null;
		const key = activeDailyMediaKey;
		const m = metric;
		const sid = selectedServerId;
		const tz = effectiveTimeZone ?? null;
		const uid = userId;
		return {
			key,
			enabled: day !== null && key !== null,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			keepPreviousData: false,
			fallbackError: 'Couldn’t load played media for this day.',
			fetcher: (signal) =>
				uid
					? api
							.GET('/api/v1/stats/users/{userId}/daily-media', {
								params: {
									path: { userId: uid },
									query: {
										date: day!.date,
										metric: m,
										...(sid ? { serverId: sid } : {}),
										...(tz ? { tz } : {})
									}
								},
								signal
							})
							.then(unwrap)
					: api
							.GET('/api/v1/stats/overview/daily-media', {
								params: {
									query: {
										date: day!.date,
										metric: m,
										...(sid ? { serverId: sid } : {}),
										...(tz ? { tz } : {})
									}
								},
								signal
							})
							.then(unwrap)
		};
	});

	function resolveDayMediaState(day: DailyPlayStatDto): DailyMediaState {
		if (day.playCount === 0 || granularity !== 'day' || Boolean(day.endDate)) {
			return { status: 'idle' };
		}
		if (day.media.length > 0) {
			return { status: 'loaded', items: day.media };
		}
		if (day.date !== activeDayDate || activeDailyMediaKey === null) {
			return { status: 'idle' };
		}
		if (dailyMediaQuery.error) {
			return { status: 'error', message: dailyMediaQuery.error };
		}
		if (dailyMediaQuery.data && dailyMediaQuery.dataKey === activeDailyMediaKey) {
			return {
				status: 'loaded',
				items: Array.isArray(dailyMediaQuery.data.media) ? dailyMediaQuery.data.media : []
			};
		}
		return { status: 'loading' };
	}

	const activeDailyMediaState = $derived<DailyMediaState>(
		activeDay ? resolveDayMediaState(activeDay) : { status: 'idle' }
	);

	const chartTitle = $derived.by(() => {
		const unit = granularity === 'month' ? 'Month' : granularity === 'week' ? 'Week' : 'Day';
		return `${metric === 'duration' ? 'Watch Time' : 'Plays'} Per ${unit}`;
	});
	const chartAriaLabel = $derived.by(() => {
		const unit = granularity === 'month' ? 'month' : granularity === 'week' ? 'week' : 'day';
		return `${metric === 'duration' ? 'Watch time' : 'Plays'} per ${unit}`;
	});

	const dailyUserLegend = $derived.by<ViewerLegendEntry[]>(() => {
		const totals = new Map<string, { id: string; label: string; total: number }>();
		for (const day of dailyDays) {
			for (const u of day.users ?? []) {
				const val = metric === 'duration' ? u.watchDurationSec : u.playCount;
				const label = userDisplayLabel(u);
				const prev = totals.get(u.userId);
				if (prev) {
					prev.total += val;
				} else {
					totals.set(u.userId, { id: u.userId, label, total: val });
				}
			}
		}
		const sorted = Array.from(totals.values()).sort(
			(a, b) => b.total - a.total || a.label.localeCompare(b.label)
		);
		const top: ViewerLegendEntry[] = sorted.slice(0, DAILY_USER_COLORS.length).map((u, idx) => ({
			id: u.id,
			label: u.label,
			colorClass: DAILY_USER_COLORS[idx] as string
		}));
		if (sorted.length > DAILY_USER_COLORS.length) {
			top.push({ id: '__other__', label: 'Other', colorClass: DAILY_OTHER_COLOR });
		}
		return top;
	});

	const dailyUserColorMap = $derived.by(() => {
		const map = new Map<string, string>();
		for (const item of dailyUserLegend) {
			if (item.id !== '__other__') {
				map.set(item.id, item.colorClass);
			}
		}
		return map;
	});

	// Reset viewer highlight when the legend changes or stacking is turned off
	$effect(() => {
		if (!byViewer || dailyUserLegend.length <= 1) {
			highlightedViewer = null;
			return;
		}
		if (highlightedViewer && !dailyUserLegend.some((entry) => entry.label === highlightedViewer)) {
			highlightedViewer = null;
		}
	});

	const showStackedUsers = $derived(byViewer && dailyUserLegend.length > 1);

	const dailyBars = $derived.by<BarPoint[]>(() => {
		const days = dailyDays;
		const colorOrder = new Map(dailyUserLegend.map((item, i) => [item.id, i]));
		return days.map((d, idx) => {
			const axis = getActivityBucketAxisParts(d.date, idx > 0 ? days[idx - 1].date : null, granularity);
			const value = metric === 'duration' ? d.watchDurationSec : d.playCount;
			let segments: BarSegment[] | undefined;
			if (showStackedUsers && (d.users?.length ?? 0) > 0) {
				const bucketTotals = new Map<
					string,
					{ id: string; label: string; value: number; colorClass: string; order: number }
				>();
				for (const u of d.users) {
					const uVal = metric === 'duration' ? u.watchDurationSec : u.playCount;
					if (uVal <= 0) continue;
					const mappedColor = dailyUserColorMap.get(u.userId);
					const key = mappedColor ? u.userId : '__other__';
					const label = mappedColor ? userDisplayLabel(u) : 'Other';
					const colorClass = mappedColor ?? DAILY_OTHER_COLOR;
					const order = colorOrder.get(key) ?? 99;
					const prev = bucketTotals.get(key);
					if (prev) {
						prev.value += uVal;
					} else {
						bucketTotals.set(key, { id: key, label, value: uVal, colorClass, order });
					}
				}
				segments = Array.from(bucketTotals.values())
					.sort((a, b) => a.order - b.order)
					.map(({ id, label, value: segValue, colorClass }) => ({
						id,
						label,
						value: segValue,
						colorClass
					}));
			}
			const formattedDate = formatActivityBucketHeading(d, granularity, preferencesStore.prefs.dateFormat);
			const playsText = formatCount(d.playCount, 'play', 'plays');
			return {
				id: d.date,
				label: axis.dayLabel,
				subLabel: axis.monthLabel,
				value,
				tooltip: `${formattedDate}: ${playsText} (${formatDurationSec(d.watchDurationSec)})`,
				ariaLabel: `${formattedDate}: ${playsText}, ${formatDurationSec(d.watchDurationSec)}`,
				segments
			};
		});
	});

	const peakDay = $derived.by(() => {
		if (playsPerDay.length === 0) return null;
		return playsPerDay.reduce(
			(best, cur) =>
				(metric === 'duration'
					? cur.watchDurationSec > best.watchDurationSec
					: cur.playCount > best.playCount)
					? cur
					: best,
			playsPerDay[0]
		);
	});

	const dateFormat = $derived(preferencesStore.prefs.dateFormat);

	function bucketWindow(bucket: Pick<DailyPlayStatDto, 'date' | 'endDate'>): { from: string; to: string } {
		const bounds = zonedDateRangeBoundsMs(bucket.date, bucket.endDate, effectiveTimeZone ?? 'UTC');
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
		const window = bucketWindow(bucket);
		const params = new URLSearchParams(window);
		if (selectedServerId) params.set('serverId', selectedServerId);
		if (userId) params.set('userId', userId);
		return `/history?${params.toString()}`;
	}

	function toggleByViewer() {
		byViewer = !byViewer;
		if (!byViewer) highlightedViewer = null;
	}

	function toggleHighlightViewer(label: string) {
		highlightedViewer = highlightedViewer === label ? null : label;
	}
</script>

<div
	use:smoothResize={{ duration: 220, collapseDuration: 165, enabled: isMobile.current || smoothHeight }}
	class={cn(
		'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none',
		className
	)}
>
	{#if isMobile.current}
		<DailyActivityMobile
			{dailyDays}
			{peakDay}
			{range}
			{metric}
			{granularity}
			legend={dailyUserLegend}
			colorMap={dailyUserColorMap}
			otherColorClass={DAILY_OTHER_COLOR}
			{byViewer}
			{highlightedViewer}
			{selectedServerId}
			{userId}
			timeZone={effectiveTimeZone ?? null}
			{loading}
			dailyMediaState={activeDailyMediaState}
			onRetryDailyMedia={() => void dailyMediaQuery.refetch()}
			onSelectedDateChange={(date) => {
				mobileSelectedDate = date;
			}}
			formatTick={formatAxisTick}
			onToggleByViewer={toggleByViewer}
			onToggleHighlightViewer={toggleHighlightViewer}
			{onInspectDay}
			{headingLevel}
		/>
	{:else}
		<div class="flex min-h-6 flex-wrap items-center justify-between gap-2">
			{#if headingLevel === 'h2'}
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					{chartTitle} ({range})
				</h2>
			{:else}
				<h3 class="font-heading text-sm font-semibold text-fg-primary">
					{chartTitle} ({range})
				</h3>
			{/if}

			<div class="flex flex-wrap items-center gap-2.5">
				{#if peakDay && (metric === 'duration' ? peakDay.watchDurationSec > 0 : peakDay.playCount > 0)}
					<button
						type="button"
						onclick={() => barChart?.openPointById(peakDay.date)}
						class="inline-flex min-h-7 cursor-pointer items-center gap-1 rounded-full border border-accent/35 bg-accent-soft/70 px-2.5 py-0.5 text-xs text-accent-hi transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-accent/65 hover:bg-accent-soft focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100"
					>
						<span class="font-medium">Peak</span>
						<span aria-hidden="true" class="text-accent-hi/60">·</span>
						<span class="font-mono font-semibold tabular-nums">
							{metric === 'duration'
								? formatDurationSec(peakDay.watchDurationSec)
								: formatCount(peakDay.playCount, 'play', 'plays')} ({formatActivityBucketShort(peakDay, granularity, dateFormat)})
						</span>
					</button>
				{/if}
				{#if dailyUserLegend.length > 1}
					<button
						type="button"
						aria-pressed={byViewer}
						onclick={toggleByViewer}
						class={cn(
							'inline-flex min-h-7 cursor-pointer items-center rounded-lg border px-2.5 py-1 font-heading text-xs font-semibold transition-[background-color,border-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100',
							byViewer
								? 'border-accent/60 bg-accent-soft text-accent-hi'
								: 'border-input-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
						)}
					>
						By viewer
					</button>
				{/if}
			</div>
		</div>

		<div class="flex min-h-0 flex-1 flex-col">
			{#if showStackedUsers}
				<div
					transition:modalBanner={{ duration: 200, slideY: 4 }}
					class="flex flex-wrap items-center gap-1.5 pb-3"
					role="group"
					aria-label="Highlight viewer"
				>
					{#each dailyUserLegend as entry (entry.id)}
						{@const active = highlightedViewer === entry.label}
						<button
							type="button"
							aria-pressed={active}
							onclick={() => toggleHighlightViewer(entry.label)}
							class={cn(
								'inline-flex min-h-6 cursor-pointer items-center gap-1.5 rounded-md border px-2 py-0.5 text-xs transition-[background-color,border-color,color,opacity,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100',
								active
									? 'border-accent/60 bg-accent-soft font-semibold text-accent-hi'
									: highlightedViewer !== null
										? 'border-input-border bg-surface text-fg-muted opacity-65 hover:opacity-100'
										: 'border-input-border bg-surface text-fg-primary hover:border-border-strong'
							)}
						>
							<span class={cn('h-2 w-2 rounded-full', entry.colorClass)}></span>
							<span>{entry.label}</span>
						</button>
					{/each}
				</div>
			{/if}

			<BarChart
				bind:this={barChart}
				points={dailyBars}
				heightClass="h-full min-h-48"
				highlightPeak={!showStackedUsers}
				formatTick={formatAxisTick}
				highlightSegment={showStackedUsers ? highlightedViewer : null}
				{loading}
				loadingMessage="Loading stats…"
				emptyMessage="No plays in this range"
				ariaLabel={chartAriaLabel}
				onOpenChange={(point) => {
					desktopOpenDate = point?.id ?? null;
				}}
			>
			{#snippet detail(_point, idx, close)}
				{@const day = dailyDays[idx]}
				{#if day}
					{@const dayMediaState = resolveDayMediaState(day)}
					<div class="flex flex-col gap-2.5 text-xs">
						<div class="flex items-center justify-between gap-2 border-b border-border pb-2">
							<div class="flex items-center gap-1.5">
								<span class="font-mono text-xs font-semibold text-fg-primary">
									{formatActivityBucketHeading(day, granularity, dateFormat)}
								</span>
								{#if peakDay?.date === day.date}
									<Tag tone="neutral">Peak</Tag>
								{/if}
							</div>
							<span class="font-mono text-xs text-accent-hi tabular-nums">
								{formatCount(day.playCount, 'play', 'plays')} · {formatDurationSec(day.watchDurationSec)}
							</span>
						</div>

						{#if day.playCount === 0}
							<p class="text-xs text-fg-muted">No plays recorded</p>
						{/if}

						{#if authStore.isAdmin && day.users.length > 0}
							<div class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-muted">Viewers</span>
								<div class="flex flex-wrap gap-1.5">
									{#each day.users as viewer (viewer.userId)}
										{@const viewerColor = showStackedUsers ? (dailyUserColorMap.get(viewer.userId) ?? DAILY_OTHER_COLOR) : null}
										{@const canLinkViewer = !viewer.deactivated && (!selectedServerId || serversStore.supportsUserIdentity(selectedServerId))}
										{#if canLinkViewer}
											<a
												href={`/users/${encodeURIComponent(viewer.userId)}`}
												onclick={close}
												class="inline-flex items-center gap-1.5 rounded-md border border-border bg-elevated px-2 py-0.5 text-xs text-fg-primary transition-colors hover:border-accent/60 hover:text-accent-hi"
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
													'inline-flex items-center gap-1.5 rounded-md border border-border bg-elevated px-2 py-0.5 text-xs',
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
							</div>
						{/if}

						{#if dayMediaState.status === 'loading'}
							<div class="flex flex-col gap-1" role="status" aria-busy="true" data-testid="daily-media-loading">
								<span class="font-heading text-xs font-semibold text-fg-muted">Played Media</span>
								<span class="sr-only">Loading played media…</span>
								<div class="flex flex-col gap-1">
									{#each [0, 1] as skIdx (skIdx)}
										<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-2.5 py-2">
											<div class="flex min-w-0 flex-1 flex-col gap-1">
												<Skeleton class="h-3.5 w-32 max-w-full" />
												<Skeleton tone="muted" class="h-3 w-20" />
											</div>
											<Skeleton tone="muted" class="h-3 w-14 shrink-0" />
										</div>
									{/each}
								</div>
							</div>
						{:else if dayMediaState.status === 'error'}
							<div class="flex flex-col gap-1.5" role="alert" data-testid="daily-media-error">
								<span class="font-heading text-xs font-semibold text-fg-muted">Played Media</span>
								<div class="flex items-center justify-between gap-2 rounded-lg border border-danger/40 bg-danger-soft px-2.5 py-1.5 text-xs text-danger">
									<span class="min-w-0 text-pretty">{dayMediaState.message}</span>
									<Button
										variant="outline"
										size="sm"
										onclick={() => void dailyMediaQuery.refetch()}
										class="min-h-7 shrink-0"
									>
										Retry
									</Button>
								</div>
							</div>
						{:else if dayMediaState.status === 'loaded' && dayMediaState.items.length > 0}
							<div class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-muted">Played Media</span>
								<div class="relative -mr-2.5">
									<div
										bind:this={playedMediaScrollEl}
										data-testid="daily-played-media-list"
										class="miru-overlay-scroll flex max-h-52 flex-col gap-1 overflow-y-auto overscroll-contain pr-2.5"
									>
										{#each dayMediaState.items as item, itemIdx (`${item.serverId ?? ''}:${item.mediaType}:${item.ratingKey}:${item.grandparentTitle ?? ''}:${item.title}:${itemIdx}`)}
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
													onclick={() => {
														close();
														void mediaDetailsModal.open(item.ratingKey, {
															preferSeries: item.mediaType === 'show',
															...(sid ? { serverId: sid } : {}),
															mediaAvailable: item.mediaAvailable,
															title: displayTitle,
															...(normalizedType === 'track' ? { historyQuery: item.title } : {}),
															serverName: sid ? serversStore.byId(sid)?.name : null
														});
													}}
													class="group flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-2.5 py-1.5 text-left transition-colors hover:bg-subtle/80 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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
												<div class="flex w-full items-center justify-between gap-2 rounded-lg bg-elevated px-2.5 py-1.5 text-left">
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
						{:else if dayMediaState.status === 'loaded'}
							<p data-testid="daily-media-empty" class="text-xs text-fg-muted">
								No played media details recorded
							</p>
						{/if}

						{#if day.playCount > 0}
							<div class={cn(dayMediaState.status !== 'idle' ? 'border-t border-border pt-2' : 'pt-0.5')}>
								<a
									href={bucketHistoryHref(day)}
									data-sveltekit-reset={typeof window !== 'undefined' && window.location.pathname === '/history' ? 'false' : undefined}
									onclick={(e) => {
										if (onInspectDay && e.button === 0 && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey) {
											e.preventDefault();
											const window = bucketWindow(day);
											close();
											onInspectDay(window);
											return;
										}
										close();
									}}
									class="inline-flex min-h-6 items-center gap-1 rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									<span>{onInspectDay ? 'Filter in Playback Log' : 'View plays in log'}</span>
									<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
								</a>
							</div>
						{/if}
					</div>
				{/if}
			{/snippet}
			</BarChart>
		</div>
	{/if}
</div>
