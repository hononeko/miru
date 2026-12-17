<script lang="ts">
	import { untrack } from 'svelte';
	import { page } from '$app/state';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Music from '@lucide/svelte/icons/music';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import { api, unwrap } from '$api/client';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import HighlightPatternCard from '$components/miru/HighlightPatternCard.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatCount, formatDurationSec, formatStatPercent } from '$lib/utils';
	import {
		buildDuplicateTitleSet,
		formatMediaTitleWithYear,
		formatMusicRecapSummary,
		formatPeakActivitySubtitle,
		formatRewatchedMeta,
		formatTopMovieMeta,
		formatTopShowMeta,
		formatTopTrackBadge,
		formatTopTrackMeta,
		formatTopTrackTitle,
		resolveTopMoviesRankingMode,
		rewatchBadgeCount,
		showsHaveViewerReach,
		topMoviesCardHeading,
		topMoviesModeCaption
	} from '$lib/wrappedRanking';
	import {
		buildHighlightsAndPatternsDeck,
		formatStandoutReason,
		resolveEffectiveTimeZone
	} from '$lib/wrappedHighlights';
	import {
		getDefaultWrappedYear,
		getWrappedYearOptions,
		isCompletedWrappedYear,
		isWrappedSeason
	} from '$lib/wrappedSeason';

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

	function wrappedScopeFromKey(key: string): string {
		// wrapped:<year>:<metric>:<scopeKey>:<tz> (scopeKey may contain ':', e.g. 'self:acc-1')
		const parts = key.split(':');
		return parts.slice(3, -1).join(':');
	}

	const wrappedSeason = $derived(isWrappedSeason(new Date(), preferencesStore.prefs.timeZone));
	const defaultWrappedYear = $derived(
		getDefaultWrappedYear(new Date(), preferencesStore.prefs.timeZone)
	);
	let lastDefaultWrappedYear = untrack(() => defaultWrappedYear);

	const initialQueryYear = parseQueryYear(page.url.searchParams.get('year'));
	let selectedYear = $state<number>(initialQueryYear ?? lastDefaultWrappedYear);
	let lastAppliedQueryYear = initialQueryYear;
	let adminScope = $state<AdminWrappedScope>('personal');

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

	$effect(() => {
		const nextDefaultYear = defaultWrappedYear;
		if (nextDefaultYear !== lastDefaultWrappedYear) {
			const prevDefault = lastDefaultWrappedYear;
			lastDefaultWrappedYear = nextDefaultYear;
			if (queryYear === null && selectedYear === prevDefault) {
				selectedYear = nextDefaultYear;
			}
		}
	});

	const yearOptions = $derived.by<ReadonlyArray<SegmentOption<number>>>(() =>
		getWrappedYearOptions(selectedYear, new Date(), preferencesStore.prefs.timeZone).map((y) => ({ value: y, label: String(y) }))
	);

	const hasLinkedMediaUsers = $derived(
		(authStore.principal?.linkedMediaUserIds?.length ?? 0) > 0
	);

	const showAdminScopeToggle = $derived(
		authStore.isAdmin && hasLinkedMediaUsers && !deepLinkUserId
	);

	const isServerWideView = $derived(
		!deepLinkUserId && authStore.isAdmin && (!hasLinkedMediaUsers || adminScope === 'server')
	);

	const wrappedTarget = $derived.by<{ targetUserId: string | null; scopeKey: string }>(() => {
		if (deepLinkUserId) {
			return { targetUserId: deepLinkUserId, scopeKey: `user:${deepLinkUserId}` };
		}
		if (authStore.isAdmin) {
			if (hasLinkedMediaUsers && adminScope === 'personal') {
				const targetUserId =
					authStore.principal?.accountId ?? authStore.principal?.linkedMediaUserIds?.[0] ?? null;
				return {
					targetUserId,
					scopeKey: targetUserId ? `self:${targetUserId}` : 'server'
				};
			}
			return { targetUserId: null, scopeKey: 'server' };
		}
		return { targetUserId: null, scopeKey: 'self' };
	});

	const wrappedQuery = createMiruQuery<WrappedStatsResponse>(() => {
		const year = selectedYear;
		const metric = analyticsMetric;
		const { targetUserId, scopeKey } = wrappedTarget;
		const tz = resolveEffectiveTimeZone(preferencesStore.prefs.timeZone);
		const completed = isCompletedWrappedYear(year, new Date(), preferencesStore.prefs.timeZone);
		return {
			key: queryKeys.wrapped(year, metric, scopeKey, tz),
			enabled: wrappedSeason && !authStore.loading && !authStore.isUnlinkedUser,
			staleTimeMs: completed ? ROUTE_CACHE_TTL_MS : 0,
			keepPreviousData: (prev, next) => wrappedScopeFromKey(prev) === wrappedScopeFromKey(next),
			clearOnError: true,
			fallbackError: 'Failed to load Year in Review',
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/wrapped/{year}', {
						params: {
							path: { year },
							query: {
								metric,
								...(targetUserId ? { userId: targetUserId } : {}),
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const wrapped = $derived(wrappedQuery.data);
	const loading = $derived(wrappedQuery.loading);
	const refreshing = $derived(wrappedQuery.refreshing);
	const error = $derived(wrappedQuery.error);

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
		if (!wrappedSeason) {
			return 'Annual playback recap available December 1 through January 7';
		}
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
	const visibleTopTracks = $derived((wrapped?.topTracks ?? []).slice(0, 5));
	const musicRecapSummary = $derived(wrapped ? formatMusicRecapSummary(wrapped) : null);
	const isMusicOnlyYear = $derived(
		Boolean(
			wrapped &&
				wrapped.totalPlays > 0 &&
				(wrapped.totalMusicPlays ?? 0) === wrapped.totalPlays &&
				wrapped.uniqueMoviesCount === 0 &&
				wrapped.uniqueShowsCount === 0
		)
	);
	const hasMixedMusicAndVideo = $derived(
		Boolean(
			wrapped &&
				(wrapped.totalMusicPlays ?? 0) > 0 &&
				((wrapped.totalMusicPlays ?? 0) < wrapped.totalPlays ||
					wrapped.uniqueMoviesCount > 0 ||
					wrapped.uniqueShowsCount > 0)
		)
	);
	const movieDuplicateTitles = $derived(buildDuplicateTitleSet(visibleTopMovies));
	const showDuplicateTitles = $derived(buildDuplicateTitleSet(visibleTopShows));
	const topShowsHasViewers = $derived(showsHaveViewerReach(visibleTopShows));

	const personalHighlights = $derived(!isServerWideView ? (wrapped?.highlights ?? null) : null);
	const standoutPick = $derived(personalHighlights?.standoutPick ?? null);
	const deckCards = $derived(
		!isServerWideView
			? buildHighlightsAndPatternsDeck(wrapped, {
					timeFormat: preferencesStore.prefs.timeFormat,
					timeZone: wrapped?.timeZone ?? resolveEffectiveTimeZone(preferencesStore.prefs.timeZone)
				})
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
			historyQuery?: string | null;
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
			...(item.historyQuery ? { historyQuery: item.historyQuery } : {}),
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}
</script>

<svelte:head>
	<title>{wrappedSeason ? `${deepLinkSubjectName ? `${deepLinkSubjectName} · ` : ''}Year in Review (${selectedYear})` : 'Year in Review'} · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader title="Year in Review" subtitle={headerSubtitle} back={headerBack}>
		{#snippet badges()}
			{#if wrappedSeason && deepLinkUserId && deepLinkSubjectName}
				<Tag tone="neutral">{deepLinkSubjectName}</Tag>
			{/if}
		{/snippet}
		{#snippet actions()}
			{#if wrappedSeason && !authStore.isUnlinkedUser}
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

	{#if !wrappedSeason}
		<EmptyState
			icon={Sparkles}
			title="Year in Review returns December 1"
			description="Your annual Year in Review is available from December 1 through January 7."
			action={{ label: 'Back to Live Activity', href: '/' }}
		/>
	{:else if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="Year in Review" />
	{:else if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if loading && !wrapped}
		<div role="status" aria-busy="true" class="flex flex-col gap-5">
			<span class="sr-only">Loading {selectedYear} Year in Review…</span>
			<div class="grid grid-cols-2 gap-3 sm:grid-cols-4 lg:gap-4">
				{#each [0, 1, 2, 3] as idx (idx)}
					<div class="flex flex-col gap-2 rounded-xl border border-border bg-surface p-4">
						<Skeleton tone="muted" class="h-3.5 w-24" />
						<Skeleton class="h-7 w-28" />
						<Skeleton tone="muted" class="h-3.5 w-36 max-w-full" />
					</div>
				{/each}
			</div>
			<div class="grid grid-cols-1 gap-3 sm:grid-cols-2 lg:grid-cols-3">
				{#each [0, 1, 2] as idx (idx)}
					<div class="flex items-start gap-3 rounded-xl border border-border bg-surface p-4">
						<Skeleton rounded="md" class="h-[54px] w-9 shrink-0" />
						<div class="flex min-w-0 flex-1 flex-col gap-1.5">
							<Skeleton tone="muted" class="h-3 w-20" />
							<Skeleton class="h-4 w-3/4" />
							<Skeleton tone="muted" class="h-3 w-1/2" />
						</div>
					</div>
				{/each}
			</div>
			<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
				<Skeleton class="h-4 w-40" />
				<div class="flex h-44 items-end gap-2 rounded-lg bg-elevated/40 px-3 pt-4 pb-2.5">
					{#each [42, 58, 66, 48, 76, 84, 70, 56, 64, 88, 74, 62] as pct, idx (idx)}
						<div class="flex h-full flex-1 flex-col items-center justify-end gap-1.5">
							<Skeleton rounded="sm" class="w-full max-w-10" style={`height: ${pct}%`} />
							<Skeleton tone="muted" class="h-2.5 w-3/4 max-w-6" />
						</div>
					{/each}
				</div>
			</div>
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
					label={isMusicOnlyYear
						? `${wrapped.year} Listening Time`
						: hasMixedMusicAndVideo
							? `${wrapped.year} Play Time`
							: `${wrapped.year} Watch Time`}
					value={formatDurationSec(wrapped.totalWatchDurationSec)}
					subtitle={`${formatCount(wrapped.totalPlays, 'play', 'plays')} across ${formatCount(wrapped.activeDaysCount, 'active day', 'active days')}`}
				/>
				<KpiCard
					label={isMusicOnlyYear ? 'Streak & Completion' : 'Binge & Completion'}
					value={`${wrapped.longestBingeStreakDays}d · ${formatStatPercent(wrapped.averageCompletionPercent, 0)}`}
					subtitle={formatCount(wrapped.completedPlays, 'completed session', 'completed sessions')}
				/>
				<KpiCard
					label={isMusicOnlyYear ? 'Unique Tracks' : 'Unique Titles'}
					value={(
						isMusicOnlyYear
							? (wrapped.uniqueTracksCount ?? 0)
							: wrapped.uniqueMoviesCount + wrapped.uniqueShowsCount
					).toLocaleString()}
					subtitle={isMusicOnlyYear
						? formatCount(wrapped.totalMusicPlays ?? 0, 'music play', 'music plays')
						: hasMixedMusicAndVideo && (wrapped.uniqueTracksCount ?? 0) > 0
							? `${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} · ${formatCount(wrapped.uniqueShowsCount, 'show', 'shows')} · ${formatCount(wrapped.uniqueTracksCount ?? 0, 'track', 'tracks')}`
							: `${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} · ${formatCount(wrapped.uniqueShowsCount, 'show', 'shows')}`}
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
								class="group flex w-full cursor-pointer items-center justify-between gap-3 rounded-lg bg-elevated px-3 py-2.5 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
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
									class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
									aria-hidden="true"
								/>
							</button>
						</div>
					{/if}

					{#if deckCards.length > 0}
						<div class={cn('grid gap-3 lg:gap-4', deckGridClass)}>
							{#each deckCards as card (card.id)}
								<HighlightPatternCard
									eyebrow={card.eyebrow}
									headline={card.headline}
									subtitle={card.subtitle}
									metricLabel={card.metricLabel}
									kind={card.kind}
									theme={card.theme}
									mediaRef={card.mediaRef}
									surface="card"
									onselect={(ref, anchorEl) => openMedia(ref, ref.mediaType === 'show', anchorEl)}
								/>
							{/each}
						</div>
					{/if}
				</section>
			{/if}

			<!-- Monthly Activity -->
			<section class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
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
						? isMusicOnlyYear
							? `Monthly listening time for ${wrapped.year}`
							: hasMixedMusicAndVideo
								? `Monthly play time for ${wrapped.year}`
								: `Monthly watch time for ${wrapped.year}`
						: `Monthly plays for ${wrapped.year}`}
				/>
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
								{#each visibleTopMovies as movie, idx (`${movie.serverId ?? ''}:${movie.ratingKey}:${idx}`)}
									{@const movieLabel = formatMediaTitleWithYear(movie, movieDuplicateTitles)}
									<button
										type="button"
										onclick={(e) => openMedia(movie, false, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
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
											class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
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
								{#each visibleTopShows as show, idx (`${show.serverId ?? ''}:${show.ratingKey || show.title}:${idx}`)}
									{@const showLabel = formatMediaTitleWithYear(show, showDuplicateTitles)}
									<button
										type="button"
										onclick={(e) => openMedia(show, true, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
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
											class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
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
								{#each wrapped.mostRewatched.slice(0, 5) as item, idx (`${item.serverId ?? ''}:${item.ratingKey}:${idx}`)}
									<button
										type="button"
										onclick={(e) => openMedia(item, item.mediaType === 'show', e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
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
												class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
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

			<!-- Most Played Music (separated from watched video rankings) -->
			{#if visibleTopTracks.length > 0}
				<section
					use:smoothResize
					aria-label={`Most Played Music (${wrapped.year})`}
					class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none"
				>
					<div class="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-1">
						<div class="flex items-center gap-2">
							<Music class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Most Played Music ({wrapped.year})
							</h2>
						</div>
						{#if musicRecapSummary}
							<span class="font-mono text-xs text-fg-muted tabular-nums">
								{musicRecapSummary}
							</span>
						{/if}
					</div>
					<div class="grid grid-cols-1 gap-2 md:grid-cols-2">
						{#each visibleTopTracks as track, idx (`${track.serverId ?? ''}:${track.ratingKey}`)}
							<button
								type="button"
								onclick={(e) =>
									openMedia(
										{
											ratingKey: track.ratingKey,
											title: track.title,
											grandparentTitle: track.artist,
											historyQuery: track.title,
											mediaAvailable: track.mediaAvailable,
											serverId: track.serverId
										},
										false,
										e.currentTarget
									)}
								class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
							>
								<div class="flex min-w-0 items-center gap-2.5">
									<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
										{String(idx + 1).padStart(2, '0')}
									</span>
									<div class="min-w-0">
										<p class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
											{formatTopTrackTitle(track)}
										</p>
										<p class="truncate font-mono text-xs text-fg-muted tabular-nums">
											{formatTopTrackMeta(track, analyticsMetric)}
										</p>
									</div>
								</div>
								<div class="flex shrink-0 items-center gap-1.5">
									<Tag tone="neutral" mono>{formatTopTrackBadge(track, analyticsMetric)}</Tag>
									<ChevronRight
										class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
										aria-hidden="true"
									/>
								</div>
							</button>
						{/each}
					</div>
				</section>
			{/if}
		</div>
	{/if}
</div>
