<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatCount, formatDurationSec, formatStatPercent, statBarScale } from '$lib/utils';

	const currentUtcYear = new Date().getUTCFullYear();
	const years = [currentUtcYear, currentUtcYear - 1, currentUtcYear - 2];
	const yearOptions: ReadonlyArray<SegmentOption<number>> = years.map((y) => ({
		value: y,
		label: String(y)
	}));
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
	let refreshing = $state(false);
	let error = $state<string | null>(null);

	const startWrappedRequest = latestRequest();
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	onDestroy(clearRefreshTimer);

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric === 'duration' ? 'duration' : 'plays'
	);

	const isServerWideAdmin = $derived(
		authStore.isAdmin && (authStore.principal?.linkedMediaUserIds?.length ?? 0) === 0
	);

	const headerSubtitle = $derived(
		isServerWideAdmin
			? `Server-wide ${selectedYear} playback highlights, monthly cadence, and top titles`
			: `Your ${selectedYear} playback highlights, monthly cadence, and top titles`
	);

	function formatMonthTick(value: number): string {
		if (analyticsMetric === 'duration') {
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

	const peakActivityLabel = $derived.by(() => {
		if (!wrapped) return '—';
		const parts = [wrapped.peakMonth, wrapped.peakDayOfWeek].filter(
			(part): part is string => Boolean(part && part.trim())
		);
		return parts.length > 0 ? parts.join(' · ') : '—';
	});

	const monthBars = $derived.by<BarPoint[]>(() =>
		(wrapped?.playsByMonth ?? []).map((m) => ({
			id: String(m.month),
			label: m.monthName,
			value: analyticsMetric === 'duration' ? m.watchDurationSec : m.playCount,
			tooltip: `${m.monthName} ${wrapped?.year ?? selectedYear}: ${formatCount(m.playCount, 'play', 'plays')} (${formatDurationSec(m.watchDurationSec)})`,
			ariaLabel: `${m.monthName} ${wrapped?.year ?? selectedYear}: ${formatCount(m.playCount, 'play', 'plays')}, ${formatDurationSec(m.watchDurationSec)}`
		}))
	);

	function openMedia(
		item: { ratingKey: string; title: string; grandparentTitle?: string | null; mediaAvailable?: boolean | null },
		preferSeries = false,
		anchorEl?: HTMLElement | null
	) {
		const sid = selectedServerId?.trim();
		void mediaDetailsModal.open(item.ratingKey, {
			...(preferSeries ? { preferSeries: true } : {}),
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: item.mediaAvailable,
			title: item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title,
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}

	async function loadWrapped(
		year: number,
		metric: AnalyticsMetricPreference,
		serverId: string | null,
		scopedAdminUserId: string | null
	) {
		const isLatest = startWrappedRequest();
		clearRefreshTimer();
		const key = wrappedCacheKey(year, metric, serverId);
		const cached = readRouteCache<WrappedStatsResponse>(key);
		if (cached) {
			wrapped = cached;
			loading = false;
		} else {
			loading = wrapped === null;
		}
		if (wrapped !== null) {
			refreshTimer = setTimeout(() => {
				if (isLatest()) refreshing = true;
			}, 150);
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
			if (isLatest()) {
				wrapped = res;
				writeRouteCache(key, res);
			}
		} catch (e) {
			if (isLatest()) {
				wrapped = null;
				error = e instanceof MiruApiError ? e.detail : 'Failed to load Year in Review';
			}
		} finally {
			if (isLatest()) {
				clearRefreshTimer();
				loading = false;
				refreshing = false;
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
	<PageHeader title="Year in Review" subtitle={headerSubtitle}>
		{#snippet actions()}
			{#if !authStore.isUnlinkedUser}
				<SegmentedControl
					options={yearOptions}
					value={selectedYear}
					onchange={(y) => (selectedYear = y)}
					label="Year in Review year"
					mono
				/>
			{/if}
		{/snippet}
	</PageHeader>

	{#if !authStore.isUnlinkedUser}
		<ServerFilterBar {selectedServerId} onchange={(id) => (selectedServerId = id)} />
	{/if}

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="Year in Review" />
	{:else if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if loading && !wrapped}
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted shadow-xs dark:shadow-none">
			Loading {selectedYear} Year in Review…
		</div>
	{:else if wrapped && wrapped.totalPlays === 0}
		<div class={cn('transition-opacity duration-150', refreshing && 'opacity-65')}>
			<EmptyState
				title={`No plays recorded in ${wrapped.year}`}
				description={isServerWideAdmin
					? 'Server-wide watch highlights appear here once playback is recorded for this year.'
					: 'Your annual watch highlights appear here once playback is recorded for this year.'}
			/>
		</div>
	{:else if wrapped}
		<div class={cn('flex flex-col gap-5 transition-opacity duration-150', refreshing && 'opacity-65')}>
			<!-- Summary KPI strip -->
			<section aria-label="Year summary" class="grid grid-cols-2 gap-3 sm:grid-cols-4 lg:gap-4">
				<KpiCard
					label={`${wrapped.year} Watch Time`}
					value={formatDurationSec(wrapped.totalWatchDurationSec)}
					subtitle={`${formatCount(wrapped.totalPlays, 'play', 'plays')} across ${formatCount(wrapped.activeDaysCount, 'active day', 'active days')}`}
				/>
				<KpiCard
					label="Binge & Completion"
					value={`${wrapped.longestBingeStreakDays}d · ${formatStatPercent(wrapped.averageCompletionPercent, 0)}`}
					subtitle={formatCount(wrapped.completedPlays, 'completed session', 'completed sessions')}
				/>
				<KpiCard
					label="Unique Titles"
					value={(wrapped.uniqueMoviesCount + wrapped.uniqueShowsCount).toLocaleString()}
					subtitle={`${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} · ${formatCount(wrapped.uniqueShowsCount, 'show', 'shows')}`}
				/>
				<KpiCard
					label="Peak Activity"
					value={peakActivityLabel}
					subtitle={wrapped.topMovies[0]?.title
						? `Top movie: ${wrapped.topMovies[0].title}`
						: wrapped.topShows[0]?.title
							? `Top show: ${wrapped.topShows[0].title}`
							: `${wrapped.year} peak cadence`}
				/>
			</section>

			<!-- Monthly Activity + Top Platforms -->
			<section class="grid grid-cols-1 gap-4 lg:grid-cols-12">
				<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs lg:col-span-7 dark:shadow-none">
					<div class="flex items-center justify-between gap-2">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Monthly Activity ({wrapped.year})
						</h2>
						{#if wrapped.peakMonth}
							<Tag tone="neutral">Peak: {wrapped.peakMonth}</Tag>
						{/if}
					</div>
					<BarChart
						points={monthBars}
						heightClass="h-44"
						formatTick={formatMonthTick}
						ariaLabel={analyticsMetric === 'duration'
							? `Monthly watch time for ${wrapped.year}`
							: `Monthly plays for ${wrapped.year}`}
					/>
				</div>

				<div use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs lg:col-span-5 dark:shadow-none">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">
						Top Platforms ({wrapped.year})
					</h2>
					{#if wrapped.topPlatforms.length === 0}
						<EmptyState compact title={`No platform activity recorded for ${wrapped.year}`} />
					{:else}
						<div class="flex flex-col gap-2.5">
							{#each wrapped.topPlatforms.slice(0, 5) as plat, idx (plat.platform)}
								<div class="flex flex-col gap-1">
									<div class="flex items-center justify-between gap-2 text-xs">
										<span class="truncate font-medium text-fg-primary">{plat.platform}</span>
										<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
											{analyticsMetric === 'duration'
												? formatDurationSec(plat.watchDurationSec)
												: formatCount(plat.playCount, 'play', 'plays')} · {formatStatPercent(plat.percent, 0)}
										</span>
									</div>
									<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
										<div
											class={cn(
												'h-full w-full origin-left rounded-full transition-transform duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
												idx === 0 ? 'bg-chart-1' : 'bg-chart-2'
											)}
											style:transform={statBarScale(plat.percent)}
										></div>
									</div>
								</div>
							{/each}
						</div>
					{/if}
				</div>
			</section>

			<!-- Top Movies, Top Shows & Most Rewatched -->
			{#if wrapped.topMovies.length > 0 || wrapped.topShows.length > 0 || wrapped.mostRewatched.length > 0}
				<section class="grid grid-cols-1 gap-4 lg:grid-cols-3">
					<div use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Top Movies ({wrapped.year})
						</h2>
						{#if wrapped.topMovies.length === 0}
							<EmptyState compact title="No movies watched this year" />
						{:else}
							<div class="flex flex-col gap-2">
								{#each wrapped.topMovies.slice(0, 5) as movie, idx (movie.ratingKey)}
									<button
										type="button"
										onclick={(e) => openMedia(movie, false, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{movie.title}
												</p>
												<p class="font-mono text-xs text-fg-muted tabular-nums">
													{formatCount(movie.playCount, 'play', 'plays')} · {formatDurationSec(movie.watchDurationSec)}
												</p>
											</div>
										</div>
										<ChevronRight
											class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:group-hover:translate-x-0"
											aria-hidden="true"
										/>
									</button>
								{/each}
							</div>
						{/if}
					</div>

					<div use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Top Shows ({wrapped.year})
						</h2>
						{#if wrapped.topShows.length === 0}
							<EmptyState compact title="No shows watched this year" />
						{:else}
							<div class="flex flex-col gap-2">
								{#each wrapped.topShows.slice(0, 5) as show, idx (show.ratingKey || show.title)}
									<button
										type="button"
										onclick={(e) => openMedia(show, true, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{show.title}
												</p>
												<p class="font-mono text-xs text-fg-muted tabular-nums">
													{formatCount(show.playCount, 'play', 'plays')} · {formatDurationSec(show.watchDurationSec)}
												</p>
											</div>
										</div>
										<ChevronRight
											class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:group-hover:translate-x-0"
											aria-hidden="true"
										/>
									</button>
								{/each}
							</div>
						{/if}
					</div>

					<div use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Most Rewatched ({wrapped.year})
						</h2>
						{#if wrapped.mostRewatched.length === 0}
							<EmptyState compact title="Nothing watched twice this year" />
						{:else}
							<div class="flex flex-col gap-2">
								{#each wrapped.mostRewatched.slice(0, 5) as item, idx (item.ratingKey)}
									<button
										type="button"
										onclick={(e) => openMedia(item, item.mediaType === 'show', e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
												</p>
												<p class="font-mono text-xs text-fg-muted tabular-nums">
													{formatCount(item.playCount, 'play', 'plays')} · {formatDurationSec(item.watchDurationSec)}
												</p>
											</div>
										</div>
										<div class="flex shrink-0 items-center gap-1.5">
											<Tag tone="neutral" mono>{item.playCount}x</Tag>
											<ChevronRight
												class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:group-hover:translate-x-0"
												aria-hidden="true"
											/>
										</div>
									</button>
								{/each}
							</div>
						{/if}
					</div>
				</section>
			{/if}
		</div>
	{/if}
</div>
