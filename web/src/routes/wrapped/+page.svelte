<script lang="ts">
	import { untrack } from 'svelte';
	import { replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import AlertCircle from '@lucide/svelte/icons/alert-circle';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import LoaderCircle from '@lucide/svelte/icons/loader-circle';
	import Music from '@lucide/svelte/icons/music';
	import RotateCw from '@lucide/svelte/icons/rotate-cw';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import { api, unwrap } from '$api/client';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import HighlightPatternCard from '$components/miru/HighlightPatternCard.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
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

	function parseQueryScope(raw: string | null): AdminWrappedScope | null {
		const trimmed = raw?.trim().toLowerCase();
		if (trimmed === 'server') return 'server';
		if (trimmed === 'personal') return 'personal';
		return null;
	}

	function wrappedScopeFromKey(key: string): string {
		// wrapped:<year>:<metric>:<scopeKey>:<tz> (scopeKey may contain ':', e.g. 'self:acc-1')
		const parts = key.split(':');
		return parts.slice(3, -1).join(':');
	}

	function formatButtonAriaLabel(parts: ReadonlyArray<string | null | undefined>): string {
		return parts
			.map((part) => part?.trim())
			.filter((part): part is string => Boolean(part))
			.join('. ');
	}

	const wrappedSeason = $derived(isWrappedSeason(new Date(), preferencesStore.prefs.timeZone));
	const defaultWrappedYear = $derived(
		getDefaultWrappedYear(new Date(), preferencesStore.prefs.timeZone)
	);
	let lastDefaultWrappedYear = untrack(() => defaultWrappedYear);

	const initialQueryYear = parseQueryYear(page.url.searchParams.get('year'));
	const initialQueryScope = parseQueryScope(page.url.searchParams.get('scope'));
	let selectedYear = $state<number>(initialQueryYear ?? lastDefaultWrappedYear);
	let pinnedDeepLinkYears = $state<number[]>(initialQueryYear !== null ? [initialQueryYear] : []);
	let lastAppliedQueryYear = initialQueryYear;
	let adminScope = $state<AdminWrappedScope>(initialQueryScope ?? 'personal');
	let lastAppliedQueryScope = initialQueryScope;

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric === 'duration' ? 'duration' : 'plays'
	);
	let chartMetricOverride = $state<AnalyticsMetricPreference | null>(null);
	const chartMetric = $derived<AnalyticsMetricPreference>(chartMetricOverride ?? analyticsMetric);

	const deepLinkUserId = $derived.by(() => {
		if (!authStore.isAdmin) return null;
		const raw = page.url.searchParams.get('userId')?.trim();
		return raw ? raw : null;
	});

	const queryYear = $derived(parseQueryYear(page.url.searchParams.get('year')));
	const queryScope = $derived(parseQueryScope(page.url.searchParams.get('scope')));

	$effect(() => {
		const nextQueryYear = queryYear;
		if (nextQueryYear !== lastAppliedQueryYear) {
			lastAppliedQueryYear = nextQueryYear;
			if (nextQueryYear !== null) {
				selectedYear = nextQueryYear;
				if (!pinnedDeepLinkYears.includes(nextQueryYear)) {
					pinnedDeepLinkYears = [...pinnedDeepLinkYears, nextQueryYear];
				}
			}
		}
	});

	$effect(() => {
		const nextQueryScope = queryScope;
		if (nextQueryScope !== lastAppliedQueryScope) {
			lastAppliedQueryScope = nextQueryScope;
			if (nextQueryScope !== null) {
				adminScope = nextQueryScope;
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
		getWrappedYearOptions(
			selectedYear,
			new Date(),
			preferencesStore.prefs.timeZone,
			pinnedDeepLinkYears
		).map((y) => ({ value: y, label: String(y) }))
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

	function syncWrappedUrl(nextYear: number, nextScope: AdminWrappedScope) {
		if (typeof window === 'undefined') return;
		const nextUrl = new URL(page.url.href);
		if (nextYear !== defaultWrappedYear) {
			nextUrl.searchParams.set('year', String(nextYear));
		} else {
			nextUrl.searchParams.delete('year');
		}
		if (showAdminScopeToggle && nextScope === 'server') {
			nextUrl.searchParams.set('scope', 'server');
		} else {
			nextUrl.searchParams.delete('scope');
		}
		const targetPath = `${nextUrl.pathname}${nextUrl.search}${nextUrl.hash}`;
		lastAppliedQueryYear = parseQueryYear(nextUrl.searchParams.get('year'));
		lastAppliedQueryScope = parseQueryScope(nextUrl.searchParams.get('scope'));
		try {
			void Promise.resolve(replaceState(targetPath, page.state ?? {})).catch(() => {});
		} catch {
			// Router may be inactive in isolated unit tests
		}
	}

	function selectYear(nextYear: number) {
		selectedYear = nextYear;
		syncWrappedUrl(nextYear, adminScope);
	}

	function selectScope(nextScope: AdminWrappedScope) {
		adminScope = nextScope;
		syncWrappedUrl(selectedYear, nextScope);
	}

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
			clearOnError: false,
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
	const fetching = $derived(wrappedQuery.fetching);
	const error = $derived(wrappedQuery.error);

	const showServerProvenance = $derived(serversStore.hasMultipleServers);
	function resolveServerLabel(serverId: string | null | undefined): string | null {
		if (!showServerProvenance) return null;
		const id = serverId?.trim();
		if (!id) return null;
		const srv = serversStore.byId(id);
		if (!srv) return null;
		return serversStore.disambiguatedNamesById.get(srv.id) ?? srv.name;
	}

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

	const offSeasonDescription = $derived(
		deepLinkUserId
			? 'Annual Year in Review recaps are available from December 1 through January 7.'
			: 'Your annual Year in Review is available from December 1 through January 7.'
	);

	const offSeasonAction = $derived(
		deepLinkUserId
			? { label: 'Back to User profile', href: `/users/${encodeURIComponent(deepLinkUserId)}` }
			: { label: 'Back to Live Activity', href: '/' }
	);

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

	const serverNameResolver = $derived(showServerProvenance ? resolveServerLabel : null);

	const peakActivitySubtitle = $derived.by(() => {
		if (!wrapped) return '';
		return formatPeakActivitySubtitle(wrapped, serverNameResolver);
	});

	const chartMetricOptions = $derived<ReadonlyArray<SegmentOption<AnalyticsMetricPreference>>>([
		{ value: 'plays', label: 'Plays' },
		{ value: 'duration', label: isMusicOnlyYear ? 'Listening Time' : 'Watch Time' }
	]);

	const monthlyChartHeading = $derived.by(() => {
		const year = wrapped?.year ?? selectedYear;
		if (chartMetric === 'duration') {
			return isMusicOnlyYear
				? `Monthly Listening Time (${year})`
				: `Monthly Watch Time (${year})`;
		}
		return `Monthly Plays (${year})`;
	});

	const monthBars = $derived.by<BarPoint[]>(() =>
		(wrapped?.playsByMonth ?? []).map((m) => ({
			id: String(m.month),
			label: m.monthName,
			value: chartMetric === 'duration' ? m.watchDurationSec : m.playCount,
			tooltip: `${m.monthName} ${wrapped?.year ?? selectedYear}: ${formatCount(m.playCount, 'play', 'plays')} (${formatDurationSec(m.watchDurationSec)})`,
			ariaLabel: `${m.monthName} ${wrapped?.year ?? selectedYear}: ${formatCount(m.playCount, 'play', 'plays')}, ${formatDurationSec(m.watchDurationSec)}`
		}))
	);

	const maxMonthBarValue = $derived(Math.max(...monthBars.map((bar) => bar.value), 0));

	const chartPeakSummary = $derived.by(() => {
		if (!wrapped) return null;
		const months = wrapped.playsByMonth ?? [];
		let peak: (typeof months)[number] | null = null;
		let peakVal = 0;
		for (const m of months) {
			const val = chartMetric === 'duration' ? m.watchDurationSec : m.playCount;
			if (val > peakVal) {
				peakVal = val;
				peak = m;
			}
		}
		if (peak && peakVal > 0) {
			const formattedValue =
				chartMetric === 'duration'
					? formatDurationSec(peak.watchDurationSec)
					: formatCount(peak.playCount, 'play', 'plays');
			return `Peak: ${peak.monthName} · ${formattedValue}`;
		}
		return wrapped.peakMonth ? `Peak: ${wrapped.peakMonth}` : null;
	});

	function formatMonthTick(value: number): string {
		if (chartMetric === 'duration') {
			if (value <= 0) return '0m';
			if (value >= 3600) {
				const hours = value / 3600;
				return hours < 10 && !Number.isInteger(Math.round(hours * 2) / 2)
					? `${Math.round(hours)}h`
					: `${Number.isInteger(hours) ? hours : hours.toFixed(hours < 10 ? 1 : 0)}h`;
			}
			return `${Math.max(1, Math.round(value / 60))}m`;
		}
		const rounded = Math.round(value);
		if (rounded > 0 && rounded === Math.round(maxMonthBarValue)) {
			return formatCount(rounded, 'play', 'plays');
		}
		return String(rounded);
	}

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
	<div role="status" aria-live="polite" class="sr-only">
		{#if refreshing}
			Updating Year in Review for {selectedYear}…
		{/if}
	</div>

	<PageHeader title="Year in Review" subtitle={headerSubtitle} back={headerBack}>
		{#snippet badges()}
			{#if wrappedSeason && deepLinkUserId && deepLinkSubjectName}
				<Tag tone="neutral">{deepLinkSubjectName}</Tag>
			{/if}
			{#if wrappedSeason && showServerProvenance}
				<Tag tone="neutral">
					Across {serversStore.configuredServers.length} servers
				</Tag>
			{/if}
			{#if wrappedSeason && refreshing}
				<span
					aria-hidden="true"
					data-testid="wrapped-refresh-indicator"
					class="inline-flex items-center gap-1.5 rounded-md border border-border bg-elevated px-2 py-1 font-heading text-xs font-medium text-fg-secondary"
				>
					<LoaderCircle class="h-3.5 w-3.5 animate-spin text-cyan-hi motion-reduce:animate-none" />
					Updating…
				</span>
			{/if}
		{/snippet}
		{#snippet actions()}
			{#if wrappedSeason && !authStore.isUnlinkedUser}
				{#if deepLinkUserId}
					<a
						href="/wrapped"
						class={cn(
							buttonVariants({ variant: 'outline', size: 'sm' }),
							'min-h-11 sm:min-h-8 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring'
						)}
					>
						{hasLinkedMediaUsers ? 'Back to My Review' : 'Server-wide'}
					</a>
				{:else if showAdminScopeToggle}
					<SegmentedControl
						options={SCOPE_OPTIONS}
						value={adminScope}
						onchange={selectScope}
						label="Year in Review scope"
						mobileTouchTarget
					/>
				{/if}
				<SegmentedControl
					options={yearOptions}
					value={selectedYear}
					onchange={selectYear}
					label="Year in Review year"
					mono
					mobileTouchTarget
				/>
			{/if}
		{/snippet}
	</PageHeader>

	{#if !wrappedSeason}
		<EmptyState
			icon={Sparkles}
			title="Year in Review returns December 1"
			description={offSeasonDescription}
			action={offSeasonAction}
		/>
	{:else if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="Year in Review" />
	{:else if error && !wrapped}
		<div
			role="alert"
			class="flex flex-col items-center justify-center gap-3 rounded-xl border border-danger/45 bg-surface px-6 py-10 text-center shadow-xs dark:shadow-none"
		>
			<div
				aria-hidden="true"
				class="flex h-11 w-11 items-center justify-center rounded-full bg-danger-soft text-danger"
			>
				<AlertCircle class="h-5 w-5" />
			</div>
			<div class="flex flex-col gap-1">
				<p class="font-heading text-sm font-semibold text-fg-primary">
					Couldn’t load {selectedYear} Year in Review
				</p>
				<p class="max-w-md text-xs text-fg-secondary">
					{error}. Check your connection or try loading the summary again.
				</p>
			</div>
			<Button
				variant="primary"
				size="sm"
				disabled={fetching}
				onclick={() => void wrappedQuery.refetch()}
				class="min-h-11 sm:min-h-8"
			>
				<RotateCw class={cn('h-3.5 w-3.5', fetching && 'animate-spin motion-reduce:animate-none')} aria-hidden="true" />
				Try again
			</Button>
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
		<div
			data-testid="wrapped-content"
			aria-busy={refreshing}
			class={cn('flex flex-col gap-4 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}
		>
			{#if error}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
				>
					<div class="flex min-w-0 items-center gap-2">
						<AlertCircle class="h-4 w-4 shrink-0" aria-hidden="true" />
						<span>
							{wrapped.year !== selectedYear
								? `Couldn’t load ${selectedYear} Year in Review (${error}). Showing ${wrapped.year} below.`
								: `Couldn’t refresh ${selectedYear} Year in Review (${error}).`}
						</span>
					</div>
					<Button
						variant="outline"
						size="sm"
						disabled={fetching}
						onclick={() => void wrappedQuery.refetch()}
						class="min-h-11 shrink-0 sm:min-h-8"
					>
						<RotateCw class={cn('h-3.5 w-3.5', fetching && 'animate-spin motion-reduce:animate-none')} aria-hidden="true" />
						Try again
					</Button>
				</div>
			{/if}
			<EmptyState title={`No plays recorded in ${wrapped.year}`} description={emptyDescription} />
		</div>
	{:else if wrapped}
		<div
			data-testid="wrapped-content"
			aria-busy={refreshing}
			class={cn('flex flex-col gap-5 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}
		>
			{#if error}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
				>
					<div class="flex min-w-0 items-center gap-2">
						<AlertCircle class="h-4 w-4 shrink-0" aria-hidden="true" />
						<span>
							{wrapped.year !== selectedYear
								? `Couldn’t load ${selectedYear} Year in Review (${error}). Showing ${wrapped.year} below.`
								: `Couldn’t refresh ${selectedYear} Year in Review (${error}).`}
						</span>
					</div>
					<Button
						variant="outline"
						size="sm"
						disabled={fetching}
						onclick={() => void wrappedQuery.refetch()}
						class="min-h-11 shrink-0 sm:min-h-8"
					>
						<RotateCw class={cn('h-3.5 w-3.5', fetching && 'animate-spin motion-reduce:animate-none')} aria-hidden="true" />
						Try again
					</Button>
				</div>
			{/if}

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
						{@const standoutTitle = standoutPick.year
							? `${standoutPick.title} (${standoutPick.year})`
							: standoutPick.title}
						{@const standoutReason = formatStandoutReason(standoutPick)}
						{@const standoutServer = resolveServerLabel(standoutPick.serverId)}
						{@const standoutSessions =
							standoutPick.sessionCount === 1
								? 'Single sitting'
								: formatCount(standoutPick.sessionCount, 'session', 'sessions')}
						<div use:smoothResize>
							<button
								type="button"
								data-testid="standout-pick-card"
								aria-label={formatButtonAriaLabel([
									`Standout Pick: ${standoutTitle}`,
									standoutReason,
									`${formatDurationSec(standoutPick.watchDurationSec)}, ${formatStatPercent(standoutPick.completionPercent, 0)} completed`,
									standoutServer
								])}
								onclick={(e) => openMedia(standoutPick, false, e.currentTarget)}
								class="group flex w-full cursor-pointer items-center gap-3.5 rounded-2xl border border-primary/35 bg-surface p-3 text-left shadow-xs transition-[background-color,border-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:border-primary/60 hover:bg-elevated/45 active:scale-[0.995] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none motion-reduce:transition-none motion-reduce:active:scale-100 sm:gap-4"
							>
								<ProxiedImage
									src={standoutPick.thumbUrl}
									serverId={standoutPick.serverId}
									alt=""
									fallbackLabel={standoutPick.title}
									variant="poster"
									width={72}
									height={108}
									aspect="poster"
									sizes="(min-width: 640px) 72px, 64px"
									eager
									class="h-[96px] w-16 shrink-0 rounded-sm ring-1 ring-border/70 sm:h-[108px] sm:w-[72px]"
								/>
								<span class="flex min-w-0 flex-1 flex-col gap-3 md:flex-row md:items-center md:justify-between md:gap-6">
									<span class="flex min-w-0 flex-1 flex-col gap-1.5">
										<span class="flex flex-wrap items-center gap-1.5">
											<Tag tone="primary">Standout Pick</Tag>
											<Tag tone="neutral" class="whitespace-normal leading-snug">
												{standoutReason}
											</Tag>
											{#if showServerProvenance && standoutPick.serverId}
												<ServerBadge serverId={standoutPick.serverId} />
											{/if}
										</span>
										<span class="block truncate font-heading text-base font-semibold leading-snug text-fg-primary transition-colors duration-150 group-hover:text-cyan-hi motion-reduce:transition-none sm:text-lg">
											{standoutTitle}
										</span>
									</span>
									<span class="flex shrink-0 flex-wrap items-center gap-x-5 gap-y-1.5 md:border-l md:border-border md:pl-5">
										<span class="flex flex-col">
											<span class="font-heading text-xs font-medium text-fg-muted">Watch Time</span>
											<span class="font-mono text-sm font-bold text-fg-primary tabular-nums">
												{formatDurationSec(standoutPick.watchDurationSec)}
											</span>
										</span>
										<span class="flex flex-col">
											<span class="font-heading text-xs font-medium text-fg-muted">Completion</span>
											<span class="font-mono text-sm font-bold text-cyan-hi tabular-nums">
												{formatStatPercent(standoutPick.completionPercent, 0)}
											</span>
										</span>
										<span class="flex flex-col">
											<span class="font-heading text-xs font-medium text-fg-muted">Sessions</span>
											<span class="font-heading text-sm font-semibold text-fg-primary">
												{standoutSessions}
											</span>
										</span>
									</span>
								</span>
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
				<div class="flex flex-wrap items-center justify-between gap-2">
					<div class="flex flex-wrap items-center gap-2">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							{monthlyChartHeading}
						</h2>
						{#if chartPeakSummary}
							<Tag tone="neutral">{chartPeakSummary}</Tag>
						{/if}
					</div>
					<SegmentedControl
						options={chartMetricOptions}
						value={chartMetric}
						onchange={(next) => (chartMetricOverride = next)}
						label="Monthly activity metric"
						mobileTouchTarget
					/>
				</div>
				<BarChart
					points={monthBars}
					heightClass="h-44"
					formatTick={formatMonthTick}
					ariaLabel={chartMetric === 'duration'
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
									{@const movieLabel = formatMediaTitleWithYear(movie, movieDuplicateTitles, serverNameResolver)}
									{@const movieMeta = formatTopMovieMeta(movie, topMoviesMode)}
									{@const movieServer = resolveServerLabel(movie.serverId)}
									<button
										type="button"
										aria-label={formatButtonAriaLabel([
											topMoviesMode === 'longest' ? movieLabel : `#${idx + 1} ${movieLabel}`,
											movieMeta,
											movieServer
										])}
										onclick={(e) => openMedia(movie, false, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
									>
										<span class="flex min-w-0 items-center gap-2.5">
											{#if topMoviesMode !== 'longest'}
												<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
													{String(idx + 1).padStart(2, '0')}
												</span>
											{/if}
											<span class="block min-w-0">
												<span class="block truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{movieLabel}
												</span>
												<span class="block font-mono text-xs text-fg-muted tabular-nums">
													{movieMeta}
												</span>
												{#if movieServer && movie.serverId}
													<span class="mt-1 block">
														<ServerBadge serverId={movie.serverId} class="py-0.5" />
													</span>
												{/if}
											</span>
										</span>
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
									{@const showLabel = formatMediaTitleWithYear(show, showDuplicateTitles, serverNameResolver)}
									{@const showMeta = formatTopShowMeta(show)}
									{@const showServer = resolveServerLabel(show.serverId)}
									<button
										type="button"
										aria-label={formatButtonAriaLabel([
											`#${idx + 1} ${showLabel}`,
											showMeta,
											showServer
										])}
										onclick={(e) => openMedia(show, true, e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
									>
										<span class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<span class="block min-w-0">
												<span class="block truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{showLabel}
												</span>
												<span class="block font-mono text-xs text-fg-muted tabular-nums">
													{showMeta}
												</span>
												{#if showServer && show.serverId}
													<span class="mt-1 block">
														<ServerBadge serverId={show.serverId} class="py-0.5" />
													</span>
												{/if}
											</span>
										</span>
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
									{@const rewatchTitle = item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
									{@const rewatchMeta = formatRewatchedMeta(item)}
									{@const rewatchCount = rewatchBadgeCount(item)}
									{@const rewatchServer = resolveServerLabel(item.serverId)}
									<button
										type="button"
										aria-label={formatButtonAriaLabel([
											`#${idx + 1} ${rewatchTitle}`,
											`${rewatchMeta}, ${rewatchCount}x`,
											rewatchServer
										])}
										onclick={(e) => openMedia(item, item.mediaType === 'show', e.currentTarget)}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
									>
										<span class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<span class="block min-w-0">
												<span class="block truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
													{rewatchTitle}
												</span>
												<span class="block font-mono text-xs text-fg-muted tabular-nums">
													{rewatchMeta}
												</span>
												{#if rewatchServer && item.serverId}
													<span class="mt-1 block">
														<ServerBadge serverId={item.serverId} class="py-0.5" />
													</span>
												{/if}
											</span>
										</span>
										<span class="flex shrink-0 items-center gap-1.5">
											<Tag tone="neutral" mono>{rewatchCount}x</Tag>
											<ChevronRight
												class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
												aria-hidden="true"
											/>
										</span>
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
						{#each visibleTopTracks as track, idx (`${track.serverId ?? ''}:${track.ratingKey}:${idx}`)}
							{@const trackTitle = formatTopTrackTitle(track)}
							{@const trackMeta = formatTopTrackMeta(track, analyticsMetric)}
							{@const trackBadge = formatTopTrackBadge(track, analyticsMetric)}
							{@const trackServer = resolveServerLabel(track.serverId)}
							<button
								type="button"
								aria-label={formatButtonAriaLabel([
									`#${idx + 1} ${trackTitle}`,
									trackMeta,
									trackServer
								])}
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
								<span class="flex min-w-0 items-center gap-2.5">
									<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
										{String(idx + 1).padStart(2, '0')}
									</span>
									<span class="block min-w-0">
										<span class="block truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
											{trackTitle}
										</span>
										<span class="block truncate font-mono text-xs text-fg-muted tabular-nums">
											{trackMeta}
										</span>
										{#if trackServer && track.serverId}
											<span class="mt-1 block">
												<ServerBadge serverId={track.serverId} class="py-0.5" />
											</span>
										{/if}
									</span>
								</span>
								<span class="flex shrink-0 items-center gap-1.5">
									<Tag tone="neutral" mono>{trackBadge}</Tag>
									<ChevronRight
										class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
										aria-hidden="true"
									/>
								</span>
							</button>
						{/each}
					</div>
				</section>
			{/if}
		</div>
	{/if}
</div>
