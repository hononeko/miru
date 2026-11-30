<script lang="ts">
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
	import { latestRequest } from '$lib/latestRequest';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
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

	let lastDefaultRange = normalizeRange(preferencesStore.prefs.defaultStatsRange);
	let range = $state<StatsRange>(lastDefaultRange);
	let heatmapRange = $state<HeatmapRange>('7d');
	let overview = $state<OverviewStatsResponse | null>(null);
	let heatmap = $state<HeatmapStatsResponse | null>(null);
	let clientStats = $state<ClientStatsResponse | null>(null);
	let loadingStats = $state(true);
	let loadingHeatmap = $state(true);
	let statsError = $state<string | null>(null);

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

	const startOverviewRequest = latestRequest();
	const startHeatmapRequest = latestRequest();

	async function loadOverview(
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		const isLatest = startOverviewRequest();
		if (authStore.isUnlinkedUser) {
			overview = null;
			clientStats = null;
			statsError = null;
			loadingStats = false;
			return;
		}
		loadingStats = true;
		statsError = null;
		const query = {
			range: selectedRange,
			metric: selectedMetric,
			...(serverId ? { serverId } : {})
		};
		try {
			const [overviewRes, clientsRes] = await Promise.all([
				api.GET('/api/v1/stats/overview', { params: { query } }),
				api.GET('/api/v1/stats/clients', { params: { query } })
			]);
			if (!isLatest()) return;
			overview = unwrap(overviewRes);
			clientStats = unwrap(clientsRes);
		} catch (e) {
			if (!isLatest()) return;
			statsError = e instanceof MiruApiError ? e.detail : 'Failed to load overview stats';
		} finally {
			if (isLatest()) loadingStats = false;
		}
	}

	async function loadHeatmap(
		selectedHeatmapRange: HeatmapRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null
	) {
		const isLatest = startHeatmapRequest();
		if (authStore.isUnlinkedUser) {
			heatmap = null;
			loadingHeatmap = false;
			return;
		}
		loadingHeatmap = true;
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/heatmap', {
					params: {
						query: {
							range: selectedHeatmapRange,
							metric: selectedMetric,
							...(serverId ? { serverId } : {})
						}
					}
				})
			);
			if (isLatest()) heatmap = res;
		} catch {
			// Keep previous heatmap state if overview already reports error
		} finally {
			if (isLatest()) loadingHeatmap = false;
		}
	}

	$effect(() => {
		void authStore.isUnlinkedUser;
		void loadOverview(range, analyticsMetric, selectedServerId);
	});

	$effect(() => {
		void authStore.isUnlinkedUser;
		void loadHeatmap(heatmapRange, analyticsMetric, selectedServerId);
	});

	const topWatched = $derived.by(() => {
		if (!overview) return [];
		const combined = [
			...(overview.topShows ?? []).map((s) => ({ ...s, kind: 'TV Show' as const })),
			...(overview.topMovies ?? []).map((m) => ({ ...m, kind: 'Movie' as const }))
		];
		return combined
			.sort((a, b) =>
				analyticsMetric === 'duration'
					? b.watchDurationSec - a.watchDurationSec || b.playCount - a.playCount
					: b.playCount - a.playCount || b.watchDurationSec - a.watchDurationSec
			)
			.slice(0, 5);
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
			aria-label="Overview metrics"
			class={cn(
				'grid grid-cols-1 divide-y divide-border rounded-xl border border-border bg-surface shadow-xs transition-opacity duration-150 sm:grid-cols-2 sm:divide-x sm:divide-y-0 dark:shadow-none',
				loadingStats && overview && 'opacity-65'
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
					<div class="flex h-1.5 w-full gap-0.5 overflow-hidden rounded-full bg-subtle">
						<div
							class={`h-full rounded-full bg-direct-play transition-[width] duration-500 ease-[var(--ease-out-quart)] ${overview.decisionBreakdown.directPlay > 0 ? 'min-w-0.5' : ''}`}
							style:width={statBarWidth(overview.decisionBreakdown.directPlayPercent)}
						></div>
						<div
							class={`h-full rounded-full bg-direct-stream transition-[width] duration-500 ease-[var(--ease-out-quart)] ${overview.decisionBreakdown.directStream > 0 ? 'min-w-0.5' : ''}`}
							style:width={statBarWidth(overview.decisionBreakdown.directStreamPercent)}
						></div>
						<div
							class={`h-full rounded-full bg-hw-transcode transition-[width] duration-500 ease-[var(--ease-out-quart)] ${overview.decisionBreakdown.transcode > 0 ? 'min-w-0.5' : ''}`}
							style:width={statBarWidth(overview.decisionBreakdown.transcodePercent)}
						></div>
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
				'grid grid-cols-1 gap-4 transition-opacity duration-150 lg:grid-cols-3',
				loadingStats && overview && 'opacity-65'
			)}
		>
			<DailyActivityPanel
				playsPerDay={overview?.playsPerDay ?? []}
				{range}
				metric={analyticsMetric}
				{selectedServerId}
				loading={loadingStats}
				class="lg:col-span-2"
			/>

			<TopWatchedPanel
				items={topWatched}
				{range}
				metric={analyticsMetric}
				loading={loadingStats}
				headingTag="h3"
				onselect={(item) =>
					void mediaDetailsModal.open(item.ratingKey, {
						preferSeries: item.kind === 'TV Show',
						...(selectedServerId ? { serverId: selectedServerId } : {})
					})}
			/>
		</section>

		<section class="flex flex-col gap-4" aria-label="Watch analytics">
			<ClientsCodecsPanel {clientStats} metric={analyticsMetric} loading={loadingStats} />
			<ViewingHeatmap
				{heatmap}
				range={heatmapRange}
				metric={analyticsMetric}
				loading={loadingHeatmap}
				serverId={selectedServerId}
				onchangeRange={(next) => (heatmapRange = next)}
				{onInspectHour}
			/>
		</section>
	{/if}
</section>
