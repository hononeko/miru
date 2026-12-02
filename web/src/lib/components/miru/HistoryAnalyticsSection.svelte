<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AnalyticsMetricPreference,
		ClientStatsResponse,
		HeatmapRange,
		HeatmapStatsResponse,
		OverviewStatsResponse,
		StatsRange
	} from '$api/types';
	import RangeTabs from '$components/ui/RangeTabs.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { resolveEffectiveTimeZone } from '$lib/wrappedHighlights';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatCount,
		formatDurationSec,
		formatStatPercent,
		statBarWidth
	} from '$lib/utils';
	import ClientsCodecsPanel from './ClientsCodecsPanel.svelte';
	import DailyActivityPanel from './DailyActivityPanel.svelte';
	import TopWatchedPanel from './TopWatchedPanel.svelte';
	import ViewingHeatmap from './ViewingHeatmap.svelte';

	type Props = {
		selectedServerId: string | null;
		onInspectHour?: (window: { from: string; to: string }) => void;
	};

	let { selectedServerId, onInspectHour }: Props = $props();

	function normalizeRange(r: StatsRange): StatsRange {
		return r === 'all' ? '30d' : r;
	}

	const overviewKey = (
		r: StatsRange,
		m: AnalyticsMetricPreference,
		sid: string | null,
		tz: string | null
	) => `history:overview:${r}:${m}:${sid ?? 'all'}:${tz ?? 'utc'}`;
	const clientsKey = (r: StatsRange, m: AnalyticsMetricPreference, sid: string | null) =>
		`history:clients:${r}:${m}:${sid ?? 'all'}`;
	const heatmapKey = (
		hr: HeatmapRange,
		m: AnalyticsMetricPreference,
		sid: string | null,
		tz: string | null
	) => `history:heatmap:${hr}:${m}:${sid ?? 'all'}:${tz ?? 'utc'}`;

	let lastDefaultRange = normalizeRange(preferencesStore.prefs.defaultStatsRange);
	let range = $state<StatsRange>(lastDefaultRange);
	let heatmapRange = $state<HeatmapRange>('7d');

	const initialServerId = untrack(() => selectedServerId);
	const initialMetric = untrack(() => preferencesStore.prefs.analyticsMetric);
	const initialTz = untrack(() => resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));
	const initialOverview = readRouteCache<OverviewStatsResponse>(
		overviewKey(lastDefaultRange, initialMetric, initialServerId, initialTz)
	);
	const initialClients = readRouteCache<ClientStatsResponse>(
		clientsKey(lastDefaultRange, initialMetric, initialServerId)
	);
	const initialHeatmap = readRouteCache<HeatmapStatsResponse>(
		heatmapKey('7d', initialMetric, initialServerId, initialTz)
	);

	let overview = $state<OverviewStatsResponse | null>(initialOverview);
	let heatmap = $state<HeatmapStatsResponse | null>(initialHeatmap);
	let clientStats = $state<ClientStatsResponse | null>(initialClients);
	let loadingStats = $state(initialOverview === null || initialClients === null);
	let refreshingStats = $state(false);
	let loadingHeatmap = $state(initialHeatmap === null);
	let statsError = $state<string | null>(null);

	let statsRefreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearStatsRefreshTimer() {
		if (statsRefreshTimer !== null) {
			clearTimeout(statsRefreshTimer);
			statsRefreshTimer = null;
		}
	}

	onDestroy(clearStatsRefreshTimer);

	$effect(() => {
		const nextDefault = normalizeRange(preferencesStore.prefs.defaultStatsRange);
		if (nextDefault !== lastDefaultRange) {
			lastDefaultRange = nextDefault;
			range = nextDefault;
		}
	});

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	const decisionSegments = $derived.by(() => {
		const breakdown = overview?.decisionBreakdown;
		if (!breakdown || !overview || overview.totalPlays <= 0) return [];
		return [
			{ key: 'direct-play', colorClass: 'bg-direct-play', percent: breakdown.directPlayPercent },
			{ key: 'direct-stream', colorClass: 'bg-direct-stream', percent: breakdown.directStreamPercent },
			{ key: 'transcode', colorClass: 'bg-hw-transcode', percent: breakdown.transcodePercent }
		].filter((segment) => segment.percent > 0);
	});

	const startOverviewRequest = latestRequest();
	const startHeatmapRequest = latestRequest();

	async function loadOverview(
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) {
		const isLatest = startOverviewRequest();
		clearStatsRefreshTimer();
		if (authStore.isUnlinkedUser) {
			overview = null;
			clientStats = null;
			statsError = null;
			loadingStats = false;
			refreshingStats = false;
			return;
		}
		const oKey = overviewKey(selectedRange, selectedMetric, serverId, tz);
		const cKey = clientsKey(selectedRange, selectedMetric, serverId);
		const cachedOverview = readRouteCache<OverviewStatsResponse>(oKey);
		const cachedClients = readRouteCache<ClientStatsResponse>(cKey);
		if (cachedOverview) overview = cachedOverview;
		if (cachedClients) clientStats = cachedClients;

		const hasBothCached = cachedOverview !== null && cachedClients !== null;
		loadingStats = !hasBothCached;
		statsError = null;
		if (overview !== null) {
			statsRefreshTimer = setTimeout(() => {
				if (isLatest()) refreshingStats = true;
			}, 150);
		}
		const clientsQuery = {
			range: selectedRange,
			metric: selectedMetric,
			...(serverId ? { serverId } : {})
		};
		const overviewQuery = {
			...clientsQuery,
			...(tz ? { tz } : {})
		};
		try {
			const [overviewRes, clientsRes] = await Promise.all([
				api.GET('/api/v1/stats/overview', { params: { query: overviewQuery } }),
				api.GET('/api/v1/stats/clients', { params: { query: clientsQuery } })
			]);
			if (!isLatest()) return;
			overview = unwrap(overviewRes);
			clientStats = unwrap(clientsRes);
			writeRouteCache(oKey, overview);
			writeRouteCache(cKey, clientStats);
		} catch (e) {
			if (!isLatest()) return;
			statsError = e instanceof MiruApiError ? e.detail : 'Failed to load overview stats';
		} finally {
			if (isLatest()) {
				clearStatsRefreshTimer();
				loadingStats = false;
				refreshingStats = false;
			}
		}
	}

	async function loadHeatmap(
		selectedHeatmapRange: HeatmapRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) {
		const isLatest = startHeatmapRequest();
		if (authStore.isUnlinkedUser) {
			heatmap = null;
			loadingHeatmap = false;
			return;
		}
		const hKey = heatmapKey(selectedHeatmapRange, selectedMetric, serverId, tz);
		const cachedHeatmap = readRouteCache<HeatmapStatsResponse>(hKey);
		if (cachedHeatmap) {
			heatmap = cachedHeatmap;
			loadingHeatmap = false;
		} else {
			loadingHeatmap = true;
		}
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/heatmap', {
					params: {
						query: {
							range: selectedHeatmapRange,
							metric: selectedMetric,
							...(serverId ? { serverId } : {}),
							...(tz ? { tz } : {})
						}
					}
				})
			);
			if (isLatest()) {
				heatmap = res;
				writeRouteCache(hKey, res);
			}
		} catch {
			// Keep previous heatmap state if overview already reports error
		} finally {
			if (isLatest()) loadingHeatmap = false;
		}
	}

	$effect(() => {
		void authStore.isUnlinkedUser;
		const r = range;
		const m = analyticsMetric;
		const sid = selectedServerId;
		const tz = effectiveTimeZone;
		untrack(() => {
			void loadOverview(r, m, sid, tz);
		});
	});

	$effect(() => {
		void authStore.isUnlinkedUser;
		const hr = heatmapRange;
		const m = analyticsMetric;
		const sid = selectedServerId;
		const tz = effectiveTimeZone;
		untrack(() => {
			void loadHeatmap(hr, m, sid, tz);
		});
	});
</script>

<section aria-label="Activity overview" class="flex flex-col gap-4">
	<div class="flex flex-wrap items-center justify-between gap-2">
		<h2 class="font-heading text-base font-semibold text-fg-primary">Activity Overview</h2>
		<RangeTabs value={range} includeAll={false} onchange={(r) => (range = r)} />
	</div>

	{#if statsError}
		<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{statsError}
		</div>
	{:else}
		<section
			use:smoothResize
			aria-label="Overview metrics"
			class={cn(
				'grid grid-cols-1 divide-y divide-border overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 motion-reduce:transition-none sm:grid-cols-2 sm:divide-x sm:divide-y-0 dark:shadow-none',
				refreshingStats && overview && 'opacity-65'
			)}
		>
			<div class="flex flex-col justify-between gap-2 px-4 py-3">
				<div class="flex items-baseline justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Direct Play ({range})
					</span>
					<span class="font-mono text-lg font-bold tracking-tight text-fg-primary tabular-nums sm:text-xl">
						{overview?.decisionBreakdown
							? overview.decisionBreakdown.total > 0
								? formatStatPercent(overview.decisionBreakdown.directPlayPercent)
								: '—'
							: '—'}
					</span>
				</div>
				{#if overview?.decisionBreakdown && overview.totalPlays > 0}
					<div
						data-testid="decision-breakdown-bar"
						class="animate-panel-in flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle"
					>
						{#each decisionSegments as segment (segment.key)}
							<div
								data-decision-segment={segment.key}
								class={cn(
									'h-full min-w-0.5 rounded-full transition-[width] duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
									segment.colorClass
								)}
								style:width={statBarWidth(segment.percent)}
							></div>
						{/each}
					</div>
				{/if}
				<p class="text-xs text-pretty text-fg-muted">
					{#if overview?.decisionBreakdown}
						{overview.decisionBreakdown.total > 0
							? `${overview.decisionBreakdown.directPlay} Direct Play · ${overview.decisionBreakdown.directStream} Direct Stream · ${overview.decisionBreakdown.transcode} Transcode`
							: 'No plays yet'}
					{:else}
						{loadingStats ? 'Loading…' : 'Unavailable'}
					{/if}
				</p>
			</div>

			<div class="flex flex-col justify-between gap-2 px-4 py-3">
				<div class="flex items-baseline justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-secondary">
						Watch Time ({range})
					</span>
					<span class="font-mono text-lg font-bold tracking-tight text-fg-primary tabular-nums sm:text-xl">
						{overview ? (overview.totalPlays > 0 ? formatDurationSec(overview.totalWatchDurationSec) : '—') : '—'}
					</span>
				</div>
				<p class="text-xs text-pretty text-fg-muted">
					{#if overview}
						{overview.totalPlays > 0
							? `${formatCount(overview.totalPlays, 'play', 'plays')} · ${formatCount(overview.activeUsers, 'active user', 'active users')}`
							: 'No plays yet'}
					{:else}
						{loadingStats ? 'Loading…' : 'Unavailable'}
					{/if}
				</p>
			</div>
		</section>

		<section
			class={cn(
				'grid grid-cols-1 gap-4 transition-opacity duration-150 motion-reduce:transition-none lg:grid-cols-3',
				refreshingStats && overview && 'opacity-65'
			)}
		>
			<DailyActivityPanel
				playsPerDay={overview?.playsPerDay ?? []}
				{range}
				metric={analyticsMetric}
				{selectedServerId}
				timeZone={overview?.timeZone ?? effectiveTimeZone}
				loading={loadingStats && !overview}
				class="lg:col-span-2"
			/>

			<TopWatchedPanel
				shows={overview?.topShows ?? []}
				movies={overview?.topMovies ?? []}
				{range}
				metric={analyticsMetric}
				loading={loadingStats && !overview}
				onselect={(item, anchorEl) => {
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

		<section class="flex flex-col gap-4" aria-label="Watch analytics">
			<ClientsCodecsPanel {clientStats} metric={analyticsMetric} loading={loadingStats && !clientStats} />
			<ViewingHeatmap
				{heatmap}
				range={heatmapRange}
				metric={analyticsMetric}
				loading={loadingHeatmap && !heatmap}
				serverId={selectedServerId}
				onchangeRange={(next) => (heatmapRange = next)}
				{onInspectHour}
			/>
		</section>
	{/if}
</section>
