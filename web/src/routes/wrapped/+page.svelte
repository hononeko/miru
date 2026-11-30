<script lang="ts">
	import { untrack } from 'svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import WrappedSection from '$components/miru/WrappedSection.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { formatCount, formatDurationSec, formatStatPercent } from '$lib/utils';

	const currentUtcYear = new Date().getUTCFullYear();
	const years = [currentUtcYear, currentUtcYear - 1, currentUtcYear - 2];
	const wrappedCacheKey = (year: number, metric: AnalyticsMetricPreference, serverId: string | null) =>
		`wrapped:${year}:${metric}:${serverId ?? 'all'}`;

	const initialMetric: AnalyticsMetricPreference =
		preferencesStore.prefs.analyticsMetric === 'duration' ? 'duration' : 'plays';
	const initialWrapped = readRouteCache<WrappedStatsResponse>(
		wrappedCacheKey(currentUtcYear, initialMetric, null)
	);

	let selectedYear = $state<number>(currentUtcYear);
	let selectedServerId = $state<string | null>(null);
	let wrapped = $state<WrappedStatsResponse | null>(initialWrapped);
	let loading = $state(initialWrapped === null);
	let error = $state<string | null>(null);
	let loadSeq = 0;

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric === 'duration' ? 'duration' : 'plays'
	);

	const subjectName = $derived(
		authStore.principal?.displayName || authStore.principal?.username || 'Your'
	);

	const monthBars = $derived.by<BarPoint[]>(() =>
		(wrapped?.playsByMonth ?? []).map((m) => ({
			label: m.monthName,
			value: analyticsMetric === 'duration' ? m.watchDurationSec : m.playCount,
			tooltip: `${m.monthName} ${wrapped?.year ?? selectedYear}: ${formatCount(m.playCount, 'play', 'plays')} (${formatDurationSec(m.watchDurationSec)})`
		}))
	);

	async function loadWrapped(
		year: number,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		scopedAdminUserId: string | null
	) {
		const seq = ++loadSeq;
		const key = wrappedCacheKey(year, metric, serverId);
		const cached = readRouteCache<WrappedStatsResponse>(key);
		if (cached) {
			wrapped = cached;
			loading = false;
		} else {
			loading = wrapped === null;
		}
		error = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year },
						query: {
							metric,
							...(scopedAdminUserId ? { userId: scopedAdminUserId } : {}),
							...(serverId ? { serverId } : {})
						}
					}
				})
			);
			if (seq === loadSeq) {
				wrapped = res;
				writeRouteCache(key, res);
			}
		} catch (e) {
			if (seq === loadSeq) {
				wrapped = null;
				error = e instanceof MiruApiError ? e.detail : 'Failed to load Year in Review';
			}
		} finally {
			if (seq === loadSeq) {
				loading = false;
			}
		}
	}

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
		}
	});

	$effect(() => {
		if (authStore.loading || authStore.isUnlinkedUser) {
			loading = false;
			return;
		}
		// Regular viewers are always scoped server-side to their linked media users.
		// Admins with linked media users see their own personal Wrapped here (server-wide if unlinked).
		const scopedAdminUserId =
			authStore.isAdmin &&
			authStore.principal?.accountId &&
			(authStore.principal.linkedMediaUserIds?.length ?? 0) > 0
				? authStore.principal.accountId
				: null;
		const year = selectedYear;
		const metric = analyticsMetric;
		const serverId = selectedServerId;
		untrack(() => {
			void loadWrapped(year, metric, serverId, scopedAdminUserId);
		});
	});
</script>

<svelte:head>
	<title>Year in Review ({selectedYear}) · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		title="Year in Review"
		subtitle={`Your ${selectedYear} playback highlights, monthly cadence, and top titles`}
	/>

	{#if !authStore.isUnlinkedUser}
		<ServerFilterBar {selectedServerId} onchange={(id) => (selectedServerId = id)} />
	{/if}

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="Year in Review" />
	{:else}
		<WrappedSection
			{wrapped}
			{loading}
			{error}
			year={selectedYear}
			{years}
			onyearchange={(y) => (selectedYear = y)}
			{subjectName}
			{analyticsMetric}
		/>

		{#if wrapped && wrapped.totalPlays > 0}
			<section class="grid grid-cols-1 gap-4 lg:grid-cols-12">
				<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 lg:col-span-7">
					<div class="flex items-center justify-between gap-2">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Monthly Activity ({wrapped.year})
						</h2>
						{#if wrapped.peakMonth}
							<Tag tone="neutral" mono>Peak: {wrapped.peakMonth}</Tag>
						{/if}
					</div>
					<BarChart points={monthBars} heightClass="h-44" />
				</div>

				<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 lg:col-span-5">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Top Platforms ({wrapped.year})
					</h2>
					{#if wrapped.topPlatforms.length === 0}
						<p class="text-xs text-fg-muted">No platform activity recorded for {wrapped.year}.</p>
					{:else}
						<div class="flex flex-col gap-2">
							{#each wrapped.topPlatforms.slice(0, 5) as plat (plat.platform)}
								<div class="flex items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2 text-xs">
									<span class="truncate font-heading font-semibold text-fg-primary">{plat.platform}</span>
									<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
										{formatCount(plat.playCount, 'play', 'plays')} · {formatStatPercent(plat.percent, 0)}
									</span>
								</div>
							{/each}
						</div>
					{/if}
				</div>
			</section>
		{/if}
	{/if}
</div>
