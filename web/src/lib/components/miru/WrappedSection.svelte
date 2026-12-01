<script lang="ts">
	import { tick } from 'svelte';
	import ArrowUpRight from '@lucide/svelte/icons/arrow-up-right';
	import Calendar from '@lucide/svelte/icons/calendar';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Flame from '@lucide/svelte/icons/flame';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatCount, formatDurationSec, formatStatPercent } from '$lib/utils';
	import {
		buildDuplicateTitleSet,
		formatMediaTitleWithYear,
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
		resolvePatternPosterSrc
	} from '$lib/wrappedHighlights';
	import { isWrappedSeason } from '$lib/wrappedSeason';

	type Props = {
		wrapped: WrappedStatsResponse | null;
		loading?: boolean;
		refreshing?: boolean;
		error?: string | null;
		year: number;
		years: number[];
		onyearchange: (year: number) => void;
		subjectName: string;
		analyticsMetric: AnalyticsMetricPreference;
		fullPageHref?: string | null;
	};

	let {
		wrapped,
		loading = false,
		refreshing = false,
		error = null,
		year,
		years,
		onyearchange,
		subjectName,
		analyticsMetric,
		fullPageHref = null
	}: Props = $props();

	let sheetOpen = $state(false);
	const sectionTitle = isWrappedSeason() ? 'Year in Review' : 'Highlights';

	const yearOptions = $derived<SegmentOption<number>[]>(years.map((y) => ({ value: y, label: String(y) })));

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
		if (!wrapped) return 'No plays';
		const parts = [wrapped.peakMonth, wrapped.peakDayOfWeek].filter(
			(part): part is string => Boolean(part && part.trim())
		);
		return parts.length > 0 ? parts.join(' · ') : 'No plays';
	});

	const topMoviesMode = $derived(resolveTopMoviesRankingMode(wrapped));
	const standoutPick = $derived(wrapped?.highlights?.standoutPick ?? null);
	const deckCards = $derived(
		buildHighlightsAndPatternsDeck(wrapped, { timeFormat: preferencesStore.prefs.timeFormat })
	);
	const previewDeckCards = $derived(deckCards.slice(0, 3));
	const sheetTopMovies = $derived((wrapped?.topMovies ?? []).slice(0, 3));
	const sheetTopShows = $derived((wrapped?.topShows ?? []).slice(0, 3));
	const sheetMovieDuplicates = $derived(buildDuplicateTitleSet(sheetTopMovies));
	const sheetShowDuplicates = $derived(buildDuplicateTitleSet(sheetTopShows));
	const sheetShowsHasViewers = $derived(showsHaveViewerReach(sheetTopShows));

	const topMediaTile = $derived.by(() => {
		if (!wrapped) {
			return { label: 'Top Movie & Show', primary: 'No movies', secondary: 'Show: No shows' };
		}
		const movieDuplicates = buildDuplicateTitleSet(wrapped.topMovies);
		const showDuplicates = buildDuplicateTitleSet(wrapped.topShows);
		const topMovie = wrapped.topMovies[0];
		const topShow = wrapped.topShows[0];
		const topMovieLabel = topMovie?.title
			? formatMediaTitleWithYear(topMovie, movieDuplicates)
			: null;
		const topShowLabel = topShow?.title ? formatMediaTitleWithYear(topShow, showDuplicates) : null;

		if (topMoviesMode !== 'longest' && topMovieLabel) {
			return {
				label: 'Top Movie & Show',
				primary: topMovieLabel,
				secondary: `Show: ${topShowLabel ?? 'No shows'}`
			};
		}
		if (topShowLabel) {
			return {
				label: topMovieLabel ? 'Top Show & Movies' : 'Top Show',
				primary: topShowLabel,
				secondary:
					wrapped.uniqueMoviesCount > 0
						? `${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} watched`
						: 'No movies'
			};
		}
		if (topMoviesMode === 'longest' && topMovieLabel) {
			return {
				label: 'Movies Watched',
				primary:
					wrapped.uniqueMoviesCount > 0
						? `${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} finished`
						: 'Movies watched',
				secondary: `Longest film: ${topMovieLabel}`
			};
		}
		if (wrapped.uniqueMoviesCount > 0) {
			return {
				label: 'Movies Watched',
				primary: `${formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} watched`,
				secondary: 'No shows'
			};
		}
		return {
			label: 'Top Movie & Show',
			primary: 'No movies',
			secondary: 'Show: No shows'
		};
	});

	const wrappedMonthBars = $derived.by<BarPoint[]>(() =>
		(wrapped?.playsByMonth ?? []).map((m) => ({
			id: String(m.month),
			label: m.monthName,
			value: analyticsMetric === 'duration' ? m.watchDurationSec : m.playCount,
			tooltip: `${m.monthName} ${wrapped?.year ?? year}: ${formatCount(m.playCount, 'play', 'plays')} (${formatDurationSec(m.watchDurationSec)})`,
			ariaLabel: `${m.monthName} ${wrapped?.year ?? year}: ${formatCount(m.playCount, 'play', 'plays')}, ${formatDurationSec(m.watchDurationSec)}`
		}))
	);

	function openMediaInline(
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

	async function openMediaFromSheet(
		item: {
			ratingKey: string;
			title: string;
			grandparentTitle?: string | null;
			mediaAvailable?: boolean | null;
			serverId?: string | null;
		},
		preferSeries = false
	) {
		sheetOpen = false;
		await tick();
		const sid = item.serverId?.trim() || null;
		void mediaDetailsModal.open(item.ratingKey, {
			...(preferSeries ? { preferSeries: true } : {}),
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: item.mediaAvailable,
			title: item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title,
			serverName: sid ? serversStore.byId(sid)?.name : null
		});
	}
</script>

<section use:smoothResize class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
	<div class="flex flex-wrap items-center justify-between gap-3">
		<div class="flex items-center gap-2.5">
			<div class="flex h-9 w-9 items-center justify-center rounded-lg bg-cyan-soft text-cyan-hi">
				<Sparkles class="h-4 w-4" aria-hidden="true" />
			</div>
			<div>
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					{sectionTitle}
				</h2>
				<p class="text-xs text-fg-secondary">
					Annual playback highlights, binge streaks, and favorite titles for {wrapped?.year ?? year}
				</p>
			</div>
		</div>

		<div class="flex flex-wrap items-center gap-2">
			{#if yearOptions.length > 0}
				<SegmentedControl options={yearOptions} value={year} onchange={onyearchange} label={`${sectionTitle} year`} mono />
			{/if}

			<Button
				variant="outline"
				size="sm"
				disabled={!wrapped || wrapped.totalPlays === 0}
				onclick={() => (sheetOpen = true)}
			>
				<Calendar class="h-3.5 w-3.5" aria-hidden="true" />
				Open Summary
			</Button>

			{#if fullPageHref}
				<a
					href={fullPageHref}
					class={cn(
						buttonVariants({ variant: 'secondary', size: 'sm' }),
						'focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring'
					)}
				>
					Full Page
					<ArrowUpRight class="h-3.5 w-3.5" aria-hidden="true" />
				</a>
			{/if}
		</div>
	</div>

	{#if error}
		<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
			{error}
		</div>
	{:else if loading && !wrapped}
		<p class="py-6 text-center text-xs text-fg-muted">
			Loading {year} {sectionTitle}…
		</p>
	{:else if wrapped && wrapped.totalPlays === 0}
		<EmptyState
			compact
			title={`No plays recorded in ${wrapped.year}`}
			description={`${subjectName}'s annual watch highlights appear here once playback is recorded for this year.`}
			class={cn('py-6 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}
		/>
	{:else if wrapped}
		<div class={cn('grid grid-cols-2 gap-3 transition-opacity duration-150 motion-reduce:transition-none sm:grid-cols-4', refreshing && 'opacity-65')}>
			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="font-heading text-xs font-semibold text-fg-muted">
					{wrapped.year} Watch Time
				</span>
				<p class="mt-1 font-mono text-base font-bold text-fg-primary tabular-nums">
					{formatDurationSec(wrapped.totalWatchDurationSec)}
				</p>
				<p class="text-xs text-fg-secondary">
					{formatCount(wrapped.totalPlays, 'play', 'plays')} across {formatCount(wrapped.activeDaysCount, 'active day', 'active days')}
				</p>
			</div>

			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="font-heading text-xs font-semibold text-fg-muted">
					Binge & Completion
				</span>
				<p class="mt-1 font-mono text-base font-bold text-cyan-hi tabular-nums">
					{wrapped.longestBingeStreakDays}d streak · {formatStatPercent(wrapped.averageCompletionPercent, 0)}
				</p>
				<p class="text-xs text-fg-secondary">
					{formatCount(wrapped.completedPlays, 'completed session', 'completed sessions')}
				</p>
			</div>

			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="font-heading text-xs font-semibold text-fg-muted">
					{topMediaTile.label}
				</span>
				<p class="mt-1 truncate font-heading text-xs font-semibold text-fg-primary">
					{topMediaTile.primary}
				</p>
				<p class="truncate text-xs text-fg-secondary">
					{topMediaTile.secondary}
				</p>
			</div>

			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="font-heading text-xs font-semibold text-fg-muted">
					Peak Activity
				</span>
				<p class="mt-1 font-heading text-sm font-bold text-fg-primary">
					{peakActivityLabel}
				</p>
				<p class="text-xs text-fg-secondary">
					{formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} · {formatCount(wrapped.uniqueShowsCount, 'show', 'shows')}
				</p>
			</div>
		</div>

		{#if standoutPick || previewDeckCards.length > 0}
			<div class={cn('flex flex-col gap-2 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
				{#if standoutPick}
					<button
						type="button"
						onclick={(e) => openMediaInline(standoutPick, false, e.currentTarget)}
						class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
					>
						<div class="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1">
							<Tag tone="primary">Standout Pick</Tag>
							<span class="truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
								{standoutPick.year ? `${standoutPick.title} (${standoutPick.year})` : standoutPick.title}
							</span>
							<Tag tone="neutral" class="whitespace-normal leading-snug">
								{formatStandoutReason(standoutPick)}
							</Tag>
						</div>
						<ChevronRight
							class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
							aria-hidden="true"
						/>
					</button>
				{/if}

				{#if previewDeckCards.length > 0}
					<div class="grid grid-cols-1 gap-2 sm:grid-cols-3">
						{#each previewDeckCards as card (card.id)}
							{@const accent = getPatternThemeAccent(card.theme)}
							{@const posterSrc = resolvePatternPosterSrc(card.mediaRef)}
							{#if card.mediaRef}
								<button
									type="button"
									data-pattern-theme={card.theme ?? 'neutral'}
									onclick={(e) => openMediaInline(card.mediaRef!, card.mediaRef!.mediaType === 'show', e.currentTarget)}
									class="group flex min-w-0 cursor-pointer items-start gap-2.5 rounded-lg bg-elevated px-3 py-2.5 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
								>
									{#if posterSrc}
										<ProxiedImage
											src={posterSrc}
											serverId={card.mediaRef.serverId}
											alt=""
											fallbackLabel={card.mediaRef.title}
											class="h-[54px] w-9 shrink-0 rounded-md overflow-hidden"
										/>
									{:else}
										<span class={cn('flex h-7 w-7 shrink-0 items-center justify-center rounded-md', card.theme ? accent.iconWrapClass : 'bg-surface text-fg-secondary')}>
											<WrappedPatternIcon kind={card.kind} theme={card.theme} class="h-3.5 w-3.5" />
										</span>
									{/if}
									<div class="min-w-0 flex-1">
										<div class="flex items-center justify-between gap-1.5">
											<span class="truncate font-mono text-xs uppercase tracking-wider text-fg-secondary">
												{card.eyebrow}
											</span>
											<ChevronRight
												class="h-3.5 w-3.5 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
												aria-hidden="true"
											/>
										</div>
										<p class="mt-0.5 truncate font-heading text-xs font-semibold text-fg-primary group-hover:text-cyan-hi">
											{card.headline}
										</p>
										<p class="truncate text-xs text-fg-secondary">{card.subtitle}</p>
										<span class={cn('mt-0.5 block truncate font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
											{card.metricLabel}
										</span>
									</div>
								</button>
							{:else}
								<div data-pattern-theme={card.theme ?? 'neutral'} class="flex min-w-0 items-start gap-2.5 rounded-lg bg-elevated px-3 py-2.5">
									<span class={cn('flex h-7 w-7 shrink-0 items-center justify-center rounded-md', card.theme ? accent.iconWrapClass : 'bg-surface text-fg-secondary')}>
										<WrappedPatternIcon kind={card.kind} theme={card.theme} class="h-3.5 w-3.5" />
									</span>
									<div class="min-w-0 flex-1">
										<span class="block truncate font-mono text-xs uppercase tracking-wider text-fg-secondary">
											{card.eyebrow}
										</span>
										<p class="mt-0.5 truncate font-heading text-xs font-semibold text-fg-primary">{card.headline}</p>
										<p class="truncate text-xs text-fg-secondary">{card.subtitle}</p>
										<span class={cn('mt-0.5 block truncate font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
											{card.metricLabel}
										</span>
									</div>
								</div>
							{/if}
						{/each}
					</div>
				{/if}
			</div>
		{/if}
	{/if}
</section>

<Sheet
	bind:open={sheetOpen}
	onOpenChange={(v) => (sheetOpen = v)}
	title={`${subjectName} · ${year} ${sectionTitle}`}
	description="Annual playback summary, monthly cadence, top media, and most-rewatched favorites"
>
	{#if !wrapped}
		<p class="py-8 text-center text-xs text-fg-muted">
			{loading ? `Loading ${sectionTitle}…` : `No ${sectionTitle} data available`}
		</p>
	{:else}
		<div class="flex flex-col gap-4">
			<div class="grid grid-cols-2 gap-2.5">
				<div class="rounded-lg bg-elevated p-3">
					<span class="font-heading text-xs font-semibold text-fg-muted">Total Watch Time</span>
					<p class="mt-1 font-mono text-lg font-bold text-cyan-hi tabular-nums">
						{formatDurationSec(wrapped.totalWatchDurationSec)}
					</p>
					<p class="text-xs text-fg-secondary">{formatCount(wrapped.totalPlays, 'play', 'plays')}</p>
				</div>
				<div class="rounded-lg bg-elevated p-3">
					<span class="font-heading text-xs font-semibold text-fg-muted">Longest Streak</span>
					<p class="mt-1 flex items-center gap-1 font-mono text-lg font-bold text-fg-primary tabular-nums">
						<Flame class="h-4 w-4 text-fg-secondary" aria-hidden="true" />
						{formatCount(wrapped.longestBingeStreakDays, 'day', 'days')}
					</p>
					<p class="text-xs text-fg-secondary">
						{formatStatPercent(wrapped.averageCompletionPercent)} avg completion
					</p>
				</div>
			</div>

			<div class="flex flex-col gap-2 rounded-lg bg-elevated p-3">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Monthly Activity ({wrapped.year})
					</span>
					{#if wrapped.peakMonth}
						<Tag tone="neutral">Peak: {wrapped.peakMonth}</Tag>
					{/if}
				</div>
				<BarChart
					points={wrappedMonthBars}
					heightClass="h-28"
					formatTick={formatMonthTick}
					ariaLabel={analyticsMetric === 'duration'
						? `Monthly watch time for ${wrapped.year}`
						: `Monthly plays for ${wrapped.year}`}
				/>
			</div>

			{#if standoutPick}
				<div class="flex flex-col gap-1.5">
					<div class="flex flex-wrap items-center gap-1.5">
						<Tag tone="primary">Standout Pick</Tag>
						<Tag tone="neutral" class="whitespace-normal leading-snug">
							{formatStandoutReason(standoutPick)}
						</Tag>
					</div>
					<button
						type="button"
						onclick={() => void openMediaFromSheet(standoutPick)}
						class="group flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2 text-left text-xs transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100"
					>
						<div class="min-w-0">
							<p class="truncate font-medium text-fg-primary group-hover:text-cyan-hi">
								{standoutPick.year ? `${standoutPick.title} (${standoutPick.year})` : standoutPick.title}
							</p>
							<p class="font-mono text-xs text-fg-muted tabular-nums">
								{formatDurationSec(standoutPick.watchDurationSec)} · {formatStatPercent(standoutPick.completionPercent, 0)} completed
							</p>
						</div>
						<ChevronRight class="h-3.5 w-3.5 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0" aria-hidden="true" />
					</button>
				</div>
			{/if}

			{#if deckCards.length > 0}
				<div class="flex flex-col gap-1.5">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">
						Highlights &amp; Patterns ({wrapped.year})
					</h3>
					{#each deckCards as card (card.id)}
						{@const accent = getPatternThemeAccent(card.theme)}
						{@const posterSrc = resolvePatternPosterSrc(card.mediaRef)}
						{#if card.mediaRef}
							<button
								type="button"
								data-pattern-theme={card.theme ?? 'neutral'}
								onclick={() => void openMediaFromSheet(card.mediaRef!, card.mediaRef!.mediaType === 'show')}
								class="group flex w-full cursor-pointer items-start gap-2.5 rounded-lg bg-elevated px-3 py-2.5 text-left text-xs transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100"
							>
								{#if posterSrc}
									<ProxiedImage
										src={posterSrc}
										serverId={card.mediaRef.serverId}
										alt=""
										fallbackLabel={card.mediaRef.title}
										class="h-[54px] w-9 shrink-0 rounded-md overflow-hidden"
									/>
								{:else}
									<span class={cn('flex h-7 w-7 shrink-0 items-center justify-center rounded-md', card.theme ? accent.iconWrapClass : 'bg-surface text-fg-secondary')}>
										<WrappedPatternIcon kind={card.kind} theme={card.theme} class="h-3.5 w-3.5" />
									</span>
								{/if}
								<div class="min-w-0 flex-1">
									<div class="flex items-center justify-between gap-1.5">
										<span class="truncate font-mono text-xs uppercase tracking-wider text-fg-secondary">
											{card.eyebrow}
										</span>
										<ChevronRight class="h-3.5 w-3.5 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0" aria-hidden="true" />
									</div>
									<p class="mt-0.5 truncate font-medium text-fg-primary group-hover:text-cyan-hi">{card.headline}</p>
									<p class="text-xs text-fg-secondary">{card.subtitle}</p>
									<span class={cn('mt-0.5 block truncate font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
										{card.metricLabel}
									</span>
								</div>
							</button>
						{:else}
							<div data-pattern-theme={card.theme ?? 'neutral'} class="flex items-start gap-2.5 rounded-lg bg-elevated px-3 py-2.5 text-xs">
								<span class={cn('flex h-7 w-7 shrink-0 items-center justify-center rounded-md', card.theme ? accent.iconWrapClass : 'bg-surface text-fg-secondary')}>
									<WrappedPatternIcon kind={card.kind} theme={card.theme} class="h-3.5 w-3.5" />
								</span>
								<div class="min-w-0 flex-1">
									<span class="block truncate font-mono text-xs uppercase tracking-wider text-fg-secondary">
										{card.eyebrow}
									</span>
									<p class="mt-0.5 truncate font-medium text-fg-primary">{card.headline}</p>
									<p class="text-xs text-fg-secondary">{card.subtitle}</p>
									<span class={cn('mt-0.5 block truncate font-mono text-xs font-medium tabular-nums', accent.metricClass)}>
										{card.metricLabel}
									</span>
								</div>
							</div>
						{/if}
					{/each}
				</div>
			{/if}

			{#if sheetTopMovies.length > 0}
				<div class="flex flex-col gap-1.5">
					<div class="flex flex-wrap items-baseline justify-between gap-x-2 gap-y-0.5">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">
							{topMoviesCardHeading(wrapped.year, topMoviesMode)}
						</h3>
						<span class="text-xs text-fg-muted">{topMoviesModeCaption(topMoviesMode)}</span>
					</div>
					{#each sheetTopMovies as movie, idx (movie.ratingKey)}
						{@const movieLabel = formatMediaTitleWithYear(movie, sheetMovieDuplicates)}
						<button
							type="button"
							onclick={() => void openMediaFromSheet(movie)}
							class="group flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2 text-left text-xs transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100"
						>
							<div class="min-w-0">
								<p class="truncate font-medium text-fg-primary group-hover:text-cyan-hi">
									{#if topMoviesMode !== 'longest'}<span class="font-mono tabular-nums">{idx + 1}.</span> {/if}{movieLabel}
								</p>
								<p class="font-mono text-xs text-fg-muted tabular-nums">
									{formatTopMovieMeta(movie, topMoviesMode)}
								</p>
							</div>
							<ChevronRight class="h-3.5 w-3.5 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0" aria-hidden="true" />
						</button>
					{/each}
				</div>
			{/if}

			{#if sheetTopShows.length > 0}
				<div class="flex flex-col gap-1.5">
					<div class="flex flex-wrap items-baseline justify-between gap-x-2 gap-y-0.5">
						<h3 class="font-heading text-xs font-semibold text-fg-primary">Top Shows ({wrapped.year})</h3>
						{#if sheetShowsHasViewers}
							<span class="text-xs text-fg-muted">Balanced by viewers &amp; activity</span>
						{/if}
					</div>
					{#each sheetTopShows as show, idx (show.ratingKey || show.title)}
						{@const showLabel = formatMediaTitleWithYear(show, sheetShowDuplicates)}
						<button
							type="button"
							onclick={() => void openMediaFromSheet(show, true)}
							class="group flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2 text-left text-xs transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100"
						>
							<div class="min-w-0">
								<p class="truncate font-medium text-fg-primary group-hover:text-cyan-hi">
									<span class="font-mono tabular-nums">{idx + 1}.</span> {showLabel}
								</p>
								<p class="font-mono text-xs text-fg-muted tabular-nums">
									{formatTopShowMeta(show)}
								</p>
							</div>
							<ChevronRight class="h-3.5 w-3.5 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0" aria-hidden="true" />
						</button>
					{/each}
				</div>
			{/if}

			{#if wrapped.mostRewatched.length > 0}
				<div class="flex flex-col gap-1.5">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">
						Most Rewatched ({wrapped.year})
					</h3>
					{#each wrapped.mostRewatched.slice(0, 3) as item (item.ratingKey)}
						<button
							type="button"
							onclick={() => void openMediaFromSheet(item, item.mediaType === 'show')}
							class="group flex w-full cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2 text-left text-xs transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100"
						>
							<div class="min-w-0">
								<p class="truncate font-medium text-fg-primary group-hover:text-cyan-hi">
									{item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
								</p>
								<p class="font-mono text-xs text-fg-muted tabular-nums">
									{formatRewatchedMeta(item)}
								</p>
							</div>
							<span class="flex shrink-0 items-center gap-1.5">
								<Tag tone="neutral" mono>{rewatchBadgeCount(item)}x</Tag>
								<ChevronRight class="h-3.5 w-3.5 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0" aria-hidden="true" />
							</span>
						</button>
					{/each}
				</div>
			{/if}
		</div>
	{/if}
</Sheet>
