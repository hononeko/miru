<script lang="ts">
	import type { Snippet } from 'svelte';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import { api, unwrap } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		ClientStatsResponse,
		HeatmapRange,
		HeatmapStatsResponse,
		OverviewStatsResponse,
		StatsRange,
		TopMediaStatDto,
		TranscodeCausesScope,
		TranscodeCausesStatsResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import RangeTabs from '$components/ui/RangeTabs.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createMiruQuery, invalidateMiruQueries, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { resolveEffectiveTimeZone } from '$lib/wrappedHighlights';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { formatDurationSec } from '$lib/format/datetime';
	import { formatCount, formatStatPercent, statBarWidth } from '$lib/format/numbers';
	import { useMediaQuery } from '$lib/viewport';
	import { cn } from '$lib/utils';
	import ClientsCodecsPanel, { type ClientBreakdownDrilldown } from './ClientsCodecsPanel.svelte';
	import DailyActivityPanel from './DailyActivityPanel.svelte';
	import TopWatchedPanel from './TopWatchedPanel.svelte';
	import TranscodeCausesPanel, {
		type ActiveTranscodeFilter,
		type TranscodeCauseDrilldown,
		type TranscodeDecisionDrilldown
	} from './TranscodeCausesPanel.svelte';
	import ViewingHeatmap from './ViewingHeatmap.svelte';

	type Props = {
		selectedServerId: string | null;
		overviewRange?: StatsRange;
		onOverviewRangeChange?: (range: StatsRange) => void;
		heatmapRange?: HeatmapRange;
		onHeatmapRangeChange?: (range: HeatmapRange) => void;
		transcodeCausesScope?: TranscodeCausesScope;
		userPickedTranscodeScope?: boolean;
		onTranscodeCausesScopeChange?: (scope: TranscodeCausesScope, userPicked: boolean) => void;
		showTranscodeCauses?: boolean;
		activeTranscodeFilter?: ActiveTranscodeFilter | null;
		activeDecisionFilter?: 'hw_transcode' | 'sw_transcode' | null;
		onInspectDay?: (window: { from: string; to: string }) => void;
		onInspectPlayer?: (target: ClientBreakdownDrilldown) => void;
		onInspectPlatform?: (target: ClientBreakdownDrilldown) => void;
		onInspectHour?: (window: { from: string; to: string }) => void;
		onInspectTranscodeCause?: (target: TranscodeCauseDrilldown) => void;
		onInspectTranscodeDecision?: (target: TranscodeDecisionDrilldown) => void;
		onInspectChannel?: (channel: TopMediaStatDto, range: StatsRange) => void;
		/** Optional slot rendered between Clients & Codecs and Viewing Heatmap (e.g. non-admin collapsed transcode causes). */
		afterClients?: Snippet;
	};

	let {
		selectedServerId,
		overviewRange: controlledOverviewRange,
		onOverviewRangeChange,
		heatmapRange: controlledHeatmapRange,
		onHeatmapRangeChange,
		transcodeCausesScope: controlledTranscodeScope,
		userPickedTranscodeScope: controlledUserPickedTranscodeScope,
		onTranscodeCausesScopeChange,
		showTranscodeCauses = true,
		activeTranscodeFilter = null,
		activeDecisionFilter = null,
		onInspectDay,
		onInspectPlayer,
		onInspectPlatform,
		onInspectHour,
		onInspectTranscodeCause,
		onInspectTranscodeDecision,
		onInspectChannel,
		afterClients
	}: Props = $props();

	function normalizeRange(r: StatsRange): StatsRange {
		return r === 'all' ? '30d' : r;
	}

	const defaultRange = $derived(normalizeRange(preferencesStore.prefs.defaultStatsRange));
	let coldRangeOverride = $state<StatsRange | null>(null);
	let localRangeOverride = $derived<StatsRange>(defaultRange);
	const localRange = $derived<StatsRange>(coldRangeOverride ?? localRangeOverride);
	const range = $derived<StatsRange>(controlledOverviewRange ?? localRange);
	let explicitLocalHeatmapRange = $state<HeatmapRange | null>(null);
	const localHeatmapRange = $derived<HeatmapRange>(
		explicitLocalHeatmapRange ?? (range === '7d' ? '7d' : '30d')
	);
	const isStackedOverview = useMediaQuery('(max-width: 1023px)');

	let localTranscodeScope = $state<TranscodeCausesScope>('video_transcode');
	let localUserPickedTranscodeScope = $state(false);
	let overviewLoadedAtMs = $state<number | null>(null);

	const transcodeCausesScope = $derived<TranscodeCausesScope>(
		controlledTranscodeScope ?? localTranscodeScope
	);
	const userPickedTranscodeScope = $derived<boolean>(
		controlledUserPickedTranscodeScope ?? localUserPickedTranscodeScope
	);

	function updateTranscodeScope(next: TranscodeCausesScope, userPicked: boolean) {
		if (onTranscodeCausesScopeChange) {
			onTranscodeCausesScopeChange(next, userPicked);
		} else {
			localUserPickedTranscodeScope = userPicked;
			localTranscodeScope = next;
		}
	}

	const heatmapRange = $derived<HeatmapRange>(controlledHeatmapRange ?? localHeatmapRange);

	const awaitingPreferences = $derived(
		preferencesStore.loading && !preferencesStore.loaded && !preferencesStore.loadFailed
	);
	let rangeTabsAnimate = $state(
		!(preferencesStore.loading && !preferencesStore.loaded && !preferencesStore.loadFailed)
	);

	$effect(() => {
		if (awaitingPreferences) {
			rangeTabsAnimate = false;
			return;
		}
		if (rangeTabsAnimate) return;
		if (typeof requestAnimationFrame === 'function') {
			const id = requestAnimationFrame(() => {
				rangeTabsAnimate = true;
			});
			return () => {
				if (typeof cancelAnimationFrame === 'function') cancelAnimationFrame(id);
			};
		}
		rangeTabsAnimate = true;
	});

	function setOverviewRange(next: StatsRange) {
		explicitLocalHeatmapRange = null;
		if (onOverviewRangeChange) {
			onOverviewRangeChange(next);
		} else if (!preferencesStore.loaded) {
			coldRangeOverride = normalizeRange(next);
		} else {
			coldRangeOverride = null;
			localRangeOverride = normalizeRange(next);
		}
	}

	function setHeatmapRange(next: HeatmapRange) {
		if (onHeatmapRangeChange) {
			onHeatmapRangeChange(next);
		} else {
			explicitLocalHeatmapRange = next === (range === '7d' ? '7d' : '30d') ? null : next;
		}
	}

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	const overviewQuery = createMiruQuery<OverviewStatsResponse>(() => {
		const r = range;
		const m = analyticsMetric;
		const sid = selectedServerId;
		const tz = effectiveTimeZone;
		return {
			key: queryKeys.historyOverview(r, m, sid, tz),
			enabled: !authStore.isUnlinkedUser && !awaitingPreferences,
			fallbackError: 'Couldn’t load overview stats.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/overview', {
						params: {
							query: {
								range: r,
								metric: m,
								...(sid ? { serverId: sid } : {}),
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap),
			onSuccess: () => {
				overviewLoadedAtMs = Date.now();
			}
		};
	});

	const clientsQuery = createMiruQuery<ClientStatsResponse>(() => {
		const r = range;
		const m = analyticsMetric;
		const sid = selectedServerId;
		return {
			key: queryKeys.historyClients(r, m, sid),
			enabled: !authStore.isUnlinkedUser && !awaitingPreferences,
			fallbackError: 'Couldn’t load client and codec stats.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/clients', {
						params: {
							query: {
								range: r,
								metric: m,
								...(sid ? { serverId: sid } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const transcodeCausesQuery = createMiruQuery<TranscodeCausesStatsResponse>(() => {
		const r = range;
		const m = analyticsMetric;
		const s = transcodeCausesScope;
		const sid = selectedServerId;
		return {
			key: showTranscodeCauses ? queryKeys.historyTranscodeCauses(r, m, s, sid) : null,
			enabled: showTranscodeCauses && !authStore.isUnlinkedUser && !awaitingPreferences,
			keepPreviousData: true,
			fallbackError: 'Couldn’t load transcode root causes.',
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/transcode-causes', {
						params: {
							query: {
								range: r,
								metric: m,
								scope: s,
								...(sid ? { serverId: sid } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const heatmapQuery = createMiruQuery<HeatmapStatsResponse>(() => {
		const hr = heatmapRange;
		const m = analyticsMetric;
		const sid = selectedServerId;
		const tz = effectiveTimeZone;
		return {
			key: queryKeys.historyHeatmap(hr, m, sid, tz),
			enabled: !authStore.isUnlinkedUser && !awaitingPreferences,
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/heatmap', {
						params: {
							query: {
								range: hr,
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

	const overview = $derived(overviewQuery.data);
	const clientStats = $derived(clientsQuery.data);
	const transcodeCauses = $derived(transcodeCausesQuery.data);
	const heatmap = $derived(heatmapQuery.data);
	const loadingOverview = $derived(overviewQuery.loading || awaitingPreferences);
	const refreshingOverview = $derived(overviewQuery.refreshing);
	const loadingClients = $derived(clientsQuery.loading || awaitingPreferences);
	const refreshingClients = $derived(clientsQuery.refreshing);
	const loadingTranscodeCauses = $derived(transcodeCausesQuery.loading || awaitingPreferences);
	const refreshingTranscodeCauses = $derived(transcodeCausesQuery.refreshing);
	const loadingHeatmap = $derived(heatmapQuery.loading || awaitingPreferences);
	const refreshingHeatmap = $derived(heatmapQuery.refreshing);
	const overviewError = $derived(overviewQuery.error);
	const clientsError = $derived(clientsQuery.error);

	const awaitingAutoSwitchTranscodeScope = $derived(
		!userPickedTranscodeScope &&
			Boolean(transcodeCauses) &&
			transcodeCauses!.scope === 'video_transcode' &&
			transcodeCauses!.videoTranscodePlays === 0 &&
			(transcodeCauses!.lightweightConversionPlays ?? 0) > 0
	);

	const hasNewerLiveActivity = $derived(
		overviewLoadedAtMs !== null &&
			streamsStore.lastUpdatedAtMs !== null &&
			streamsStore.lastUpdatedAtMs > overviewLoadedAtMs + 5_000 &&
			!overviewQuery.fetching
	);

	function refreshAllAnalytics() {
		void overviewQuery.refetch();
		void invalidateMiruQueries('history:daily-media:');
		void clientsQuery.refetch();
		if (showTranscodeCauses) void transcodeCausesQuery.refetch();
		void heatmapQuery.refetch();
	}

	// Reset manual scope override when time range or server scope changes
	let lastTranscodeResetSig: string | null = null;
	$effect(() => {
		const sig = `${range}|${selectedServerId ?? ''}`;
		if (lastTranscodeResetSig === null) {
			lastTranscodeResetSig = sig;
			return;
		}
		if (sig === lastTranscodeResetSig) return;
		lastTranscodeResetSig = sig;
		if (onTranscodeCausesScopeChange) {
			onTranscodeCausesScopeChange(transcodeCausesScope, false);
		} else {
			localUserPickedTranscodeScope = false;
		}
	});

	// Auto-select All Conversions when a healthy server has 0 video transcodes but lightweight conversions exist
	$effect(() => {
		const stats = transcodeCausesQuery.data;
		if (
			!userPickedTranscodeScope &&
			transcodeCausesScope === 'video_transcode' &&
			stats &&
			stats.videoTranscodePlays === 0 &&
			(stats.lightweightConversionPlays ?? 0) > 0
		) {
			updateTranscodeScope('all_conversions', false);
		}
	});

	type DecisionSummaryItem = {
		key: string;
		colorClass: string;
		text: string;
	};

	const decisionSegments = $derived.by(() => {
		const breakdown = overview?.decisionBreakdown;
		if (!breakdown || !overview || overview.totalPlays <= 0) return [];
		const audioTranscode = breakdown.audioTranscode ?? 0;
		const videoTranscode = Math.max(0, breakdown.transcode - audioTranscode);
		const hwTranscode = Math.min(videoTranscode, Math.max(0, breakdown.hwTranscode ?? 0));
		const swTranscode = Math.max(0, videoTranscode - hwTranscode);
		const audioTranscodePct = Math.max(0, breakdown.audioTranscodePercent ?? 0);
		const videoTranscodePct = Math.max(0, breakdown.transcodePercent - audioTranscodePct);
		const hwShare = videoTranscode > 0 ? hwTranscode / videoTranscode : 0;
		const hwTranscodePct = videoTranscodePct * hwShare;
		const swTranscodePct = Math.max(0, videoTranscodePct - hwTranscodePct);

		const segments: Array<{ key: string; colorClass: string; percent: number }> = [
			{ key: 'direct-play', colorClass: 'bg-direct-play', percent: breakdown.directPlayPercent },
			{ key: 'direct-stream', colorClass: 'bg-direct-stream', percent: breakdown.directStreamPercent },
			{
				key: 'audio-transcode',
				colorClass: 'bg-direct-stream-soft ring-[1.5px] ring-inset ring-direct-stream',
				percent: audioTranscodePct
			}
		];
		if (hwTranscode > 0) {
			segments.push({ key: 'hw-transcode', colorClass: 'bg-hw-transcode', percent: hwTranscodePct });
		}
		if (swTranscode > 0) {
			segments.push({ key: 'sw-transcode', colorClass: 'bg-sw-transcode', percent: swTranscodePct });
		} else if (hwTranscode === 0 && videoTranscodePct > 0) {
			segments.push({ key: 'sw-transcode', colorClass: 'bg-sw-transcode', percent: videoTranscodePct });
		}
		return segments.filter((segment) => segment.percent > 0);
	});

	const decisionSummaryItems = $derived.by<DecisionSummaryItem[] | null>(() => {
		const breakdown = overview?.decisionBreakdown;
		if (!breakdown) return null;
		if (breakdown.total <= 0) return [];
		const audioTranscode = breakdown.audioTranscode ?? 0;
		const videoTranscode = Math.max(0, breakdown.transcode - audioTranscode);
		const hwTranscode = Math.min(videoTranscode, Math.max(0, breakdown.hwTranscode ?? 0));
		const swTranscode = Math.max(0, videoTranscode - hwTranscode);
		const audioTranscodePct = Math.max(0, breakdown.audioTranscodePercent ?? 0);
		const videoTranscodePct = Math.max(0, breakdown.transcodePercent - audioTranscodePct);
		const hwShare = videoTranscode > 0 ? hwTranscode / videoTranscode : 0;
		const hwTranscodePct = videoTranscodePct * hwShare;
		const swTranscodePct = Math.max(0, videoTranscodePct - hwTranscodePct);
		const showTimeShare = analyticsMetric === 'duration';
		const formatLegendItem = (count: number, label: string, percent: number) =>
			showTimeShare && count > 0
				? `${count.toLocaleString()} ${label} (${formatStatPercent(percent)} of time)`
				: `${count.toLocaleString()} ${label}`;

		const items: DecisionSummaryItem[] = [
			{
				key: 'direct-play',
				colorClass: 'bg-direct-play',
				text: formatLegendItem(breakdown.directPlay, 'Direct Play', breakdown.directPlayPercent)
			},
			{
				key: 'direct-stream',
				colorClass: 'bg-direct-stream',
				text: formatLegendItem(breakdown.directStream, 'Direct Stream', breakdown.directStreamPercent)
			}
		];
		if (audioTranscode > 0) {
			items.push({
				key: 'audio-transcode',
				colorClass: 'bg-direct-stream-soft ring-[1.5px] ring-inset ring-direct-stream',
				text: formatLegendItem(audioTranscode, 'Audio Transcode', audioTranscodePct)
			});
		}
		if (hwTranscode > 0) {
			items.push({
				key: 'hw-transcode',
				colorClass: 'bg-hw-transcode',
				text: formatLegendItem(hwTranscode, 'HW Transcode', hwTranscodePct)
			});
		}
		if (swTranscode > 0) {
			items.push({
				key: 'sw-transcode',
				colorClass: 'bg-sw-transcode',
				text: formatLegendItem(swTranscode, 'SW Transcode', swTranscodePct)
			});
		}
		if (hwTranscode === 0 && swTranscode === 0 && audioTranscode === 0) {
			items.push({
				key: 'transcode',
				colorClass: 'bg-hw-transcode',
				text: '0 Transcode'
			});
		}
		return items;
	});
</script>

<section id="activity-analytics" aria-label="Activity overview" class="flex scroll-mt-20 flex-col gap-4 md:scroll-mt-4">
	<div class="flex flex-wrap items-center justify-between gap-2">
		<h2 class="font-heading text-base font-semibold text-fg-primary">Activity Overview</h2>
		<div class="flex flex-wrap items-center gap-2">
			{#if hasNewerLiveActivity}
				<Button
					variant="outline"
					size="sm"
					data-testid="analytics-refresh-btn"
					onclick={refreshAllAnalytics}
					title="New plays arrived since analytics loaded"
					class="min-h-8"
				>
					<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
					<span>Refresh</span>
				</Button>
			{/if}
			<RangeTabs value={range} includeAll={false} animate={rangeTabsAnimate} onchange={setOverviewRange} />
		</div>
	</div>

	{#if overviewError}
		<div
			role="alert"
			data-testid="overview-error"
			class="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			<span>{overviewError}</span>
			<Button variant="outline" size="sm" onclick={() => void overviewQuery.refetch()}>
				Retry
			</Button>
		</div>
	{:else}
		<section
			use:smoothResize={{ duration: 220, collapseDuration: 165 }}
			aria-label="Overview metrics"
			class={cn(
				'grid grid-cols-1 divide-y divide-border overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 sm:grid-cols-2 sm:divide-x sm:divide-y-0 dark:shadow-none',
				refreshingOverview && overview && 'opacity-65'
			)}
		>
			<div class="flex flex-col justify-between gap-2 px-4 py-3">
				<div class="flex items-baseline justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Direct Play ({range}{#if analyticsMetric === 'duration'} · <span class="font-normal text-fg-muted">by watch time</span>{/if})
					</span>
					{#if loadingOverview && !overview}
						<Skeleton inline class="h-6 w-16" />
					{:else}
						<span class="font-mono text-lg font-bold tracking-tight text-fg-primary tabular-nums sm:text-xl">
							{overview?.decisionBreakdown
								? overview.decisionBreakdown.total > 0
									? formatStatPercent(overview.decisionBreakdown.directPlayPercent)
									: '—'
								: '—'}
						</span>
					{/if}
				</div>
				{#if loadingOverview && !overview}
					<div role="status" aria-busy="true" class="flex flex-col gap-2">
						<span class="sr-only">Loading…</span>
						<Skeleton rounded="full" class="h-1.5 w-full" />
						<Skeleton tone="muted" class="h-3.5 w-48 max-w-full" />
					</div>
				{:else}
					{#if overview?.decisionBreakdown && overview.totalPlays > 0}
						<div
							data-testid="decision-breakdown-bar"
							class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle"
						>
							{#each decisionSegments as segment (segment.key)}
								<div
									data-decision-segment={segment.key}
									class={cn(
										'h-full min-w-0.5 rounded-full transition-[width] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
										segment.colorClass
									)}
									style:width={statBarWidth(segment.percent)}
								></div>
							{/each}
						</div>
					{/if}
					{#if decisionSummaryItems === null}
						<p class="text-xs text-pretty text-fg-muted tabular-nums">Unavailable</p>
					{:else if decisionSummaryItems.length === 0}
						<p class="text-xs text-pretty text-fg-muted tabular-nums">No plays in this range</p>
					{:else}
						<div
							data-testid="decision-breakdown-summary"
							class="flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-fg-muted tabular-nums"
						>
							{#each decisionSummaryItems as item (item.key)}
								<span class="inline-flex items-center gap-1.5" data-decision-summary={item.key}>
									<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', item.colorClass)}></span>
									<span>{item.text}</span>
								</span>
							{/each}
						</div>
					{/if}
				{/if}
			</div>

			<div class="flex flex-col justify-between gap-2 px-4 py-3">
				<div class="flex items-baseline justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Watch Time ({range})
					</span>
					{#if loadingOverview && !overview}
						<Skeleton inline class="h-6 w-20" />
					{:else}
						<span class="font-mono text-lg font-bold tracking-tight text-fg-primary tabular-nums sm:text-xl">
							{overview ? (overview.totalPlays > 0 ? formatDurationSec(overview.totalWatchDurationSec) : '—') : '—'}
						</span>
					{/if}
				</div>
				{#if loadingOverview && !overview}
					<div role="status" aria-busy="true">
						<span class="sr-only">Loading…</span>
						<Skeleton tone="muted" class="h-3.5 w-40 max-w-full" />
					</div>
				{:else}
					<p class="text-xs text-pretty text-fg-muted tabular-nums" data-testid="watch-time-summary">
						{#if overview}
							{#if overview.totalPlays > 0}
								{authStore.isAdmin && overview.activeUsers > 0
									? `${formatCount(overview.totalPlays, 'play', 'plays')} · ${formatCount(overview.activeUsers, 'active user', 'active users')}`
									: formatCount(overview.totalPlays, 'play', 'plays')}
							{:else}
								No plays in this range
							{/if}
						{:else}
							Unavailable
						{/if}
					</p>
				{/if}
			</div>
		</section>

		<section
			use:smoothResize={{ duration: 220, collapseDuration: 165, enabled: !isStackedOverview.current }}
			class={cn(
				'grid grid-cols-1 gap-4 transition-opacity duration-150 lg:grid-cols-[minmax(0,1fr)_18rem] xl:grid-cols-[minmax(0,1fr)_19rem]',
				refreshingOverview && overview && 'opacity-65'
			)}
		>
			<DailyActivityPanel
				playsPerDay={overview?.playsPerDay ?? []}
				{range}
				metric={analyticsMetric}
				granularity={overview?.granularity ?? 'day'}
				{selectedServerId}
				timeZone={overview?.timeZone ?? effectiveTimeZone}
				loading={loadingOverview && !overview}
				{onInspectDay}
			/>

			<TopWatchedPanel
				shows={overview?.topShows ?? []}
				movies={overview?.topMovies ?? []}
				channels={overview?.topChannels ?? []}
				{range}
				metric={analyticsMetric}
				hasAnyPlays={Boolean(overview && overview.totalPlays > 0)}
				loading={loadingOverview && !overview}
				smoothHeight={isStackedOverview.current}
				onselect={(item, anchorEl) => {
					if (item.kind === 'Channel') {
						onInspectChannel?.(item, range);
						return;
					}
					const sid = item.serverId?.trim() || selectedServerId || null;
					void mediaDetailsModal.open(item.ratingKey, {
						preferSeries: item.kind === 'TV Show',
						...(sid ? { serverId: sid } : {}),
						mediaAvailable: item.mediaAvailable,
						title: item.title,
						serverName: sid ? serversStore.byId(sid)?.name : null,
						anchorEl
					});
				}}
			/>
		</section>
	{/if}

	<section class="flex flex-col gap-4" aria-label="Watch analytics">
		<ClientsCodecsPanel
			{clientStats}
			metric={analyticsMetric}
			loading={loadingClients && !clientStats}
			refreshing={refreshingClients}
			error={clientsError}
			onRetry={() => void clientsQuery.refetch()}
			{onInspectPlayer}
			{onInspectPlatform}
		/>
		{#if showTranscodeCauses}
			<TranscodeCausesPanel
				stats={awaitingAutoSwitchTranscodeScope ? null : transcodeCauses}
				scope={awaitingAutoSwitchTranscodeScope ? 'all_conversions' : transcodeCausesScope}
				metric={analyticsMetric}
				loading={(loadingTranscodeCauses && !transcodeCauses) || awaitingAutoSwitchTranscodeScope}
				refreshing={refreshingTranscodeCauses}
				error={transcodeCausesQuery.error}
				onRetry={() => void transcodeCausesQuery.refetch()}
				activeFilter={activeTranscodeFilter}
				{activeDecisionFilter}
				onchangeScope={(next) => {
					updateTranscodeScope(next, true);
				}}
				onInspectCause={onInspectTranscodeCause}
				onInspectDecision={onInspectTranscodeDecision}
			/>
		{:else if afterClients}
			{@render afterClients()}
		{/if}
		<ViewingHeatmap
			{heatmap}
			range={heatmapRange}
			metric={analyticsMetric}
			loading={loadingHeatmap && !heatmap}
			refreshing={refreshingHeatmap}
			error={heatmapQuery.error}
			onRetry={() => void heatmapQuery.refetch()}
			serverId={selectedServerId}
			showUser={authStore.isAdmin}
			rangeNote={range === '90d' ? 'Max 30d window' : null}
			onchangeRange={setHeatmapRange}
			{onInspectHour}
		/>
	</section>
</section>
