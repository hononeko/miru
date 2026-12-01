<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import { page } from '$app/state';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import { buttonVariants } from '$components/ui/Button.svelte';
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
	import {
		buildDuplicateTitleSet,
		formatMediaTitleWithYear,
		formatPeakActivitySubtitle,
		formatRewatchedMeta,
		formatTopMovieMeta,
		formatTopShowMeta,
		resolveTopMoviesRankingMode,
		rewatchBadgeCount,
		showsHaveViewerReach,
		topMoviesCardHeading,
		topMoviesModeCaption
	} from '$lib/wrappedRanking';
	import {
		buildHighlightsAndPatternsDeck,
		formatStandoutReason,
		getPatternThemeAccent,
		resolveEffectiveTimeZone
	} from '$lib/wrappedHighlights';

	type AdminWrappedScope = 'personal' | 'server';

	const SCOPE_OPTIONS: ReadonlyArray<SegmentOption<AdminWrappedScope>> = [
		{ value: 'personal', label: 'My Review' },
		{ value: 'server', label: 'Server-wide' }
	];

	function parseQueryYear(raw: string | null): number | null {
		if (!raw) return null;
		const trimmed = raw.trim();
		if (!/^\d{4}$/.test(trimmed)) return null;
		const parsed = Number.parseInt(trimmed, 10);
		return parsed >= 1970 && parsed <= 2100 ? parsed : null;
	}

	const currentUtcYear = new Date().getUTCFullYear();
	const wrappedCacheKey = (
		year: number,
		metric: AnalyticsMetricPreference,
		scopeKey: string,
		tz: string | null
	) => `wrapped:${year}:${metric}:${scopeKey}:${tz ?? 'utc'}`;

	const initialMetric: AnalyticsMetricPreference =
		preferencesStore.prefs.analyticsMetric === 'duration' ? 'duration' : 'plays';
	const initialQueryUserId = authStore.isAdmin ? (page.url.searchParams.get('userId')?.trim() || null) : null;
	const initialQueryYear = parseQueryYear(page.url.searchParams.get('year'));
	const initialYear = initialQueryYear ?? currentUtcYear;
	const initialLinkedIds = authStore.principal?.linkedMediaUserIds ?? [];
	const initialScopeKey = initialQueryUserId
		? `user:${initialQueryUserId}`
		: authStore.isAdmin
			? initialLinkedIds.length > 0
				? `self:${authStore.principal?.accountId ?? initialLinkedIds[0]}`
				: 'server'
			: 'self';
	const initialTz =
		initialScopeKey === 'server'
			? null
			: resolveEffectiveTimeZone(preferencesStore.prefs.timeZone);
	const initialWrapped = readRouteCache<WrappedStatsResponse>(
		wrappedCacheKey(initialYear, initialMetric, initialScopeKey, initialTz)
	);

	let selectedYear = $state<number>(initialYear);
	let lastAppliedQueryYear = initialQueryYear;
	let adminScope = $state<AdminWrappedScope>('personal');
	let wrapped = $state<WrappedStatsResponse | null>(initialWrapped);
	let loading = $state(initialWrapped === null);
	let refreshing = $state(false);
	let error = $state<string | null>(null);
	let lastLoadedScopeKey: string | null = initialWrapped ? initialScopeKey : null;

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

	const deepLinkUserId = $derived.by(() => {
		if (!authStore.isAdmin) return null;
		const raw = page.url.searchParams.get('userId')?.trim();
		return raw ? raw : null;
	});

	const queryYear = $derived(parseQueryYear(page.url.searchParams.get('year')));

	$effect(() => {
		const nextQueryYear = queryYear;
		if (nextQueryYear !== lastAppliedQueryYear) {
			lastAppliedQueryYear = nextQueryYear;
			if (nextQueryYear !== null) {
				selectedYear = nextQueryYear;
			}
		}
	});

	const yearOptions = $derived.by<ReadonlyArray<SegmentOption<number>>>(() => {
		const set = new Set<number>([currentUtcYear, currentUtcYear - 1, currentUtcYear - 2, selectedYear]);
		return Array.from(set)
			.sort((a, b) => b - a)
			.map((y) => ({ value: y, label: String(y) }));
	});

	const hasLinkedMediaUsers = $derived(
		(authStore.principal?.linkedMediaUserIds?.length ?? 0) > 0
	);

	const showAdminScopeToggle = $derived(
		authStore.isAdmin && hasLinkedMediaUsers && !deepLinkUserId
	);

	const isServerWideView = $derived(
		!deepLinkUserId && authStore.isAdmin && (!hasLinkedMediaUsers || adminScope === 'server')
	);

	const deepLinkSubjectName = $derived.by(() => {
		if (!deepLinkUserId || !wrapped) return null;
		return (wrapped.displayName || wrapped.username)?.trim() || null;
	});

	const headerBack = $derived(
		deepLinkUserId
			? { href: `/users/${encodeURIComponent(deepLinkUserId)}`, label: 'User profile' }
			: undefined
	);

	const headerSubtitle = $derived.by(() => {
		if (deepLinkUserId) {
			return deepLinkSubjectName
				? `${deepLinkSubjectName}’s ${selectedYear} playback highlights, monthly cadence, and top titles`
				: `${selectedYear} playback highlights, monthly cadence, and top titles`;
		}
		if (isServerWideView) {
			return `Server-wide ${selectedYear} playback highlights, monthly cadence, and top titles`;
		}
		return `Your ${selectedYear} playback highlights, monthly cadence, and top titles`;
	});

	const emptyDescription = $derived.by(() => {
		if (deepLinkUserId) {
			return deepLinkSubjectName
				? `${deepLinkSubjectName}’s annual watch highlights appear here once playback is recorded for this year.`
				: 'Annual watch highlights for this user appear here once playback is recorded for this year.';
		}
		if (isServerWideView) {
			return 'Server-wide watch highlights appear here once playback is recorded for this year.';
		}
		return 'Your annual watch highlights appear here once playback is recorded for this year.';
	});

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

	const topMoviesMode = $derived(resolveTopMoviesRankingMode(wrapped));
	const visibleTopMovies = $derived((wrapped?.topMovies ?? []).slice(0, 5));
	const visibleTopShows = $derived((wrapped?.topShows ?? []).slice(0, 5));
	const movieDuplicateTitles = $derived(buildDuplicateTitleSet(visibleTopMovies));
	const showDuplicateTitles = $derived(buildDuplicateTitleSet(visibleTopShows));
	const topShowsHasViewers = $derived(showsHaveViewerReach(visibleTopShows));

	const personalHighlights = $derived(!isServerWideView ? (wrapped?.highlights ?? null) : null);
	const standoutPick = $derived(personalHighlights?.standoutPick ?? null);
	const deckCards = $derived(
		!isServerWideView
			? buildHighlightsAndPatternsDeck(wrapped, { timeFormat: preferencesStore.prefs.timeFormat })
			: []
	);
	const deckGridClass = $derived.by(() => {
		switch (deckCards.length) {
			case 1:
				return 'grid-cols-1';
			case 2:
			case 4:
				return 'grid-cols-1 sm:grid-cols-2';
			default:
				return 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3';
		}
	});

	const peakActivitySubtitle = $derived.by(() => {
		if (!wrapped) return '';
		return formatPeakActivitySubtitle(wrapped);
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
		item: {
			ratingKey: string;
			title: string;
			grandparentTitle?: string | null;
			mediaAvailable?: boolean | null;
			serverId?: string | null;
		},
		preferSeries = false,
		anchorEl?: HTMLElement | null
	) {
		const sid = item.serverId?.trim() || null;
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
		targetUserId: string | null,
		scopeKey: string,
		preferredTimeZone: string | null
	) {
		const isLatest = startWrappedRequest();
		clearRefreshTimer();
		const tz = scopeKey === 'server' ? null : resolveEffectiveTimeZone(preferredTimeZone);
		const key = wrappedCacheKey(year, metric, scopeKey, tz);
		const cached = readRouteCache<WrappedStatsResponse>(key);
		if (cached) {
			wrapped = cached;
			lastLoadedScopeKey = scopeKey;
			loading = false;
		} else if (scopeKey !== lastLoadedScopeKey) {
			wrapped = null;
			loading = true;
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
							...(targetUserId ? { userId: targetUserId } : {}),
							...(tz ? { tz } : {})
						}
					}
				})
			);
			if (isLatest()) {
				wrapped = res;
				lastLoadedScopeKey = scopeKey;
				writeRouteCache(key, res);
			}
		} catch (e) {
			if (isLatest()) {
				wrapped = null;
				lastLoadedScopeKey = null;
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
		if (authStore.loading || authStore.isUnlinkedUser) {
			loading = false;
			return;
		}
		// Regular viewers are always scoped server-side to their linked media users.
		// Admins can inspect a specific user via ?userId=, toggle My Review vs Server-wide when linked,
		// or view Server-wide directly when unlinked.
		let targetUserId: string | null = null;
		let scopeKey = 'self';
		if (deepLinkUserId) {
			targetUserId = deepLinkUserId;
			scopeKey = `user:${deepLinkUserId}`;
		} else if (authStore.isAdmin) {
			if (hasLinkedMediaUsers && adminScope === 'personal') {
				targetUserId =
					authStore.principal?.accountId ?? authStore.principal?.linkedMediaUserIds?.[0] ?? null;
				scopeKey = targetUserId ? `self:${targetUserId}` : 'server';
			} else {
				targetUserId = null;
				scopeKey = 'server';
			}
		}
		const year = selectedYear;
		const metric = analyticsMetric;
		const preferredTimeZone = preferencesStore.prefs.timeZone ?? null;
		untrack(() => {
			void loadWrapped(year, metric, targetUserId, scopeKey, preferredTimeZone);
		});
	});
</script>

<svelte:head>
	<title>{deepLinkSubjectName ? `${deepLinkSubjectName} · ` : ''}Year in Review ({selectedYear}) · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader title="Year in Review" subtitle={headerSubtitle} back={headerBack}>
		{#snippet badges()}
			{#if deepLinkUserId && deepLinkSubjectName}
				<Tag tone="neutral">{deepLinkSubjectName}</Tag>
			{/if}
		{/snippet}
		{#snippet actions()}
			{#if !authStore.isUnlinkedUser}
				{#if deepLinkUserId}
					<a
						href="/wrapped"
						class={cn(
							buttonVariants({ variant: 'outline', size: 'sm' }),
							'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring'
						)}
					>
						{hasLinkedMediaUsers ? 'Back to My Review' : 'Server-wide'}
					</a>
				{:else if showAdminScopeToggle}
					<SegmentedControl
						options={SCOPE_OPTIONS}
						value={adminScope}
						onchange={(next) => (adminScope = next)}
						label="Year in Review scope"
					/>
				{/if}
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
		<div class={cn('transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
			<EmptyState title={`No plays recorded in ${wrapped.year}`} description={emptyDescription} />
		</div>
	{:else if wrapped}
		<div class={cn('flex flex-col gap-5 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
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
					mono={false}
					subtitle={peakActivitySubtitle}
				/>
			</section>

			<!-- Unified Highlights & Patterns Deck + Confidence-Gated Standout Pick -->
			{#if standoutPick || deckCards.length > 0}
				<section aria-label="Highlights & Patterns" class="flex flex-col gap-3">
					<div class="flex items-center justify-between gap-2">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Highlights &amp; Patterns
						</h2>
					</div>

					{#if standoutPick}
						<div use:smoothResize class="flex flex-col gap-2.5 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
							<div class="flex flex-wrap items-center gap-2">
								<Tag tone="primary">Standout Pick</Tag>
								<Tag tone="neutral" class="whitespace-normal leading-snug">
									{formatStandoutReason(standoutPick)}
								</Tag>
							</div>
							<button
								type="button"
								onclick={(e) => openMedia(standoutPick, false, e.currentTarget)}
								class="group flex w-full cursor-pointer items-center justify-between gap-3 rounded-lg bg-elevated px-3 py-2.5 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
							>
								<div class="min-w-0">
									<p class="truncate font-heading text-sm font-semibold text-fg-primary group-hover:text-cyan-hi">
										{standoutPick.year ? `${standoutPick.title} (${standoutPick.year})` : standoutPick.title}
									</p>
									<p class="mt-0.5 font-mono text-xs text-fg-muted tabular-nums">
										{formatDurationSec(standoutPick.watchDurationSec)} · {formatStatPercent(standoutPick.completionPercent, 0)} completed
									</p>
								</div>
								<ChevronRight
									class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
									aria-hidden="true"
								/>
							</button>
						</div>
					{/if}

					{#if deckCards.length > 0}
						<div class={cn('grid gap-3 lg:gap-4', deckGridClass)}>
							{#each deckCards as card (card.id)}
								{@const accent = getPatternThemeAccent(card.theme)}
								{#if card.mediaRef}
									<button
										type="button"
										data-pattern-theme={card.theme ?? 'neutral'}
										onclick={(e) => openMedia(card.mediaRef!, card.mediaRef!.mediaType === 'show', e.currentTarget)}
										class={cn(
											'group flex min-w-0 cursor-pointer flex-col justify-between gap-2.5 rounded-xl border bg-surface p-4 text-left shadow-xs transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated/60 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 dark:shadow-none',
											accent.borderClass
										)}
									>
										<div class="flex items-center justify-between gap-2">
											<div class="flex min-w-0 items-center gap-2">
												{#if card.theme}
													<span class={cn('flex h-6 w-6 shrink-0 items-center justify-center rounded-md', accent.iconWrapClass)}>
														<WrappedPatternIcon theme={card.theme} class="h-3.5 w-3.5" />
													</span>
												{/if}
												<span class={cn('truncate font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
													{card.metricLabel}
												</span>
											</div>
											<ChevronRight
												class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
												aria-hidden="true"
											/>
										</div>
										<div class="min-w-0">
											<p class="font-heading text-sm font-semibold leading-snug text-fg-primary group-hover:text-cyan-hi">
												{card.headline}
											</p>
											<p class="mt-1 text-xs leading-relaxed text-fg-secondary">
												{card.subtitle}
											</p>
										</div>
									</button>
								{:else}
									<div
										data-pattern-theme={card.theme ?? 'neutral'}
										class={cn(
											'flex min-w-0 flex-col justify-between gap-2.5 rounded-xl border bg-surface p-4 shadow-xs dark:shadow-none',
											accent.borderClass
										)}
									>
										<div class="flex min-w-0 items-center gap-2">
											{#if card.theme}
												<span class={cn('flex h-6 w-6 shrink-0 items-center justify-center rounded-md', accent.iconWrapClass)}>
													<WrappedPatternIcon theme={card.theme} class="h-3.5 w-3.5" />
												</span>
											{/if}
											<span class={cn('truncate font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
												{card.metricLabel}
											</span>
										</div>
										<div class="min-w-0">
											<p class="font-heading text-sm font-semibold leading-snug text-fg-primary">
												{card.headline}
											</p>
											<p class="mt-1 text-xs leading-relaxed text-fg-secondary">
												{card.subtitle}
											</p>
										</div>
									</div>
								{/if}
							{/each}
						</div>
					{/if}
				</section>
			{/if}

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
						<div class="flex flex-wrap items-baseline justify-between gap-x-2 gap-y-0.5">
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								{topMoviesCardHeading(wrapped.year, topMoviesMode)}
							</h2>
							{#if visibleTopMovies.length > 0}
								<span class="text-xs text-fg-muted">
									{topMoviesModeCaption(topMoviesMode)}
								</span>
							{/if}
						</div>
						{#if visibleTopMovies.length === 0}
							<EmptyState compact title="No movies watched this year" />
						{:else}
							<div class="flex flex-col gap-2">
								{#each visibleTopMovies as movie, idx (movie.ratingKey)}
									{@const movieLabel = formatMediaTitleWithYear(movie, movieDuplicateTitles)}
									<button
										type="button"
										onclick={(e) => openMedia(movie, false, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											{#if topMoviesMode !== 'longest'}
												<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
													{String(idx + 1).padStart(2, '0')}
												</span>
											{/if}
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{movieLabel}
												</p>
												<p class="font-mono text-xs text-fg-muted tabular-nums">
													{formatTopMovieMeta(movie, topMoviesMode)}
												</p>
											</div>
										</div>
										<ChevronRight
											class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
											aria-hidden="true"
										/>
									</button>
								{/each}
							</div>
						{/if}
					</div>

					<div use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
						<div class="flex flex-wrap items-baseline justify-between gap-x-2 gap-y-0.5">
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Top Shows ({wrapped.year})
							</h2>
							{#if topShowsHasViewers}
								<span class="text-xs text-fg-muted">Balanced by viewers &amp; activity</span>
							{/if}
						</div>
						{#if visibleTopShows.length === 0}
							<EmptyState compact title="No shows watched this year" />
						{:else}
							<div class="flex flex-col gap-2">
								{#each visibleTopShows as show, idx (show.ratingKey || show.title)}
									{@const showLabel = formatMediaTitleWithYear(show, showDuplicateTitles)}
									<button
										type="button"
										onclick={(e) => openMedia(show, true, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{showLabel}
												</p>
												<p class="font-mono text-xs text-fg-muted tabular-nums">
													{formatTopShowMeta(show)}
												</p>
											</div>
										</div>
										<ChevronRight
											class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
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
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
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
													{formatRewatchedMeta(item)}
												</p>
											</div>
										</div>
										<div class="flex shrink-0 items-center gap-1.5">
											<Tag tone="neutral" mono>{rewatchBadgeCount(item)}x</Tag>
											<ChevronRight
												class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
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
