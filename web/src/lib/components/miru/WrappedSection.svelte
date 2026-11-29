<script lang="ts">
	import Calendar from '@lucide/svelte/icons/calendar';
	import Flame from '@lucide/svelte/icons/flame';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import type { AnalyticsMetricPreference, WrappedStatsResponse } from '$api/types';
	import BarChart, { type BarPoint } from '$components/miru/BarChart.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { formatCount, formatDurationSec, formatStatPercent } from '$lib/utils';

	type Props = {
		wrapped: WrappedStatsResponse | null;
		loading?: boolean;
		error?: string | null;
		year: number;
		years: number[];
		onyearchange: (year: number) => void;
		subjectName: string;
		analyticsMetric: AnalyticsMetricPreference;
	};

	let {
		wrapped,
		loading = false,
		error = null,
		year,
		years,
		onyearchange,
		subjectName,
		analyticsMetric
	}: Props = $props();

	let sheetOpen = $state(false);

	const yearOptions = $derived<SegmentOption<number>[]>(years.map((y) => ({ value: y, label: String(y) })));

	const wrappedMonthBars = $derived.by<BarPoint[]>(() =>
		(wrapped?.playsByMonth ?? []).map((m) => ({
			label: m.monthName,
			value: analyticsMetric === 'duration' ? m.watchDurationSec : m.playCount,
			tooltip: `${m.monthName} ${wrapped?.year ?? year}: ${formatCount(m.playCount, 'play', 'plays')} (${formatDurationSec(m.watchDurationSec)})`
		}))
	);
</script>

<section class="flex flex-col gap-4 rounded-xl border border-cyan/40 bg-surface p-4">
	<div class="flex flex-wrap items-center justify-between gap-3">
		<div class="flex items-center gap-2.5">
			<div class="flex h-9 w-9 items-center justify-center rounded-lg bg-cyan-soft text-cyan-hi">
				<Sparkles class="h-4 w-4" aria-hidden="true" />
			</div>
			<div>
				<h2 class="font-heading text-sm font-semibold text-fg-primary">
					Year in Review
				</h2>
				<p class="text-[11px] text-fg-secondary">
					Annual playback highlights, binge streaks, and favorite titles for {year}
				</p>
			</div>
		</div>

		<div class="flex flex-wrap items-center gap-2">
			{#if yearOptions.length > 0}
				<SegmentedControl options={yearOptions} value={year} onchange={onyearchange} label="Year in Review year" mono />
			{/if}

			<Button
				variant="cyan"
				size="sm"
				disabled={!wrapped || wrapped.totalPlays === 0}
				onclick={() => (sheetOpen = true)}
			>
				<Calendar class="h-3.5 w-3.5" aria-hidden="true" />
				Open Summary
			</Button>
		</div>
	</div>

	{#if error}
		<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
			{error}
		</div>
	{:else if loading && !wrapped}
		<p class="py-6 text-center font-mono text-xs text-fg-muted">
			Loading {year} Year in Review…
		</p>
	{:else if wrapped && wrapped.totalPlays === 0}
		<EmptyState
			compact
			title={`No plays recorded in ${wrapped.year}`}
			description="Your annual watch highlights appear here once playback is recorded for this year."
			class="py-6"
		/>
	{:else if wrapped}
		<div class="grid grid-cols-2 gap-3 sm:grid-cols-4">
			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="text-[10px] font-semibold uppercase tracking-wider text-fg-muted">
					{wrapped.year} Watch Time
				</span>
				<p class="mt-1 font-mono text-base font-bold text-fg-primary tabular-nums">
					{formatDurationSec(wrapped.totalWatchDurationSec)}
				</p>
				<p class="text-[10px] text-fg-secondary">
					{formatCount(wrapped.totalPlays, 'play', 'plays')} across {formatCount(wrapped.activeDaysCount, 'active day', 'active days')}
				</p>
			</div>

			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="text-[10px] font-semibold uppercase tracking-wider text-fg-muted">
					Binge & Completion
				</span>
				<p class="mt-1 font-mono text-base font-bold text-cyan-hi tabular-nums">
					{wrapped.longestBingeStreakDays}d streak · {formatStatPercent(wrapped.averageCompletionPercent, 0)}
				</p>
				<p class="text-[10px] text-fg-secondary">
					{formatCount(wrapped.completedPlays, 'completed session', 'completed sessions')}
				</p>
			</div>

			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="text-[10px] font-semibold uppercase tracking-wider text-fg-muted">
					Top Movie & Show
				</span>
				<p class="mt-1 truncate font-heading text-xs font-semibold text-fg-primary">
					{wrapped.topMovies[0]?.title ?? 'No movies'}
				</p>
				<p class="truncate text-[10px] text-fg-secondary">
					Show: {wrapped.topShows[0]?.title ?? 'No shows'}
				</p>
			</div>

			<div class="rounded-lg bg-elevated px-3 py-2.5">
				<span class="text-[10px] font-semibold uppercase tracking-wider text-fg-muted">
					Peak Activity
				</span>
				<p class="mt-1 font-mono text-sm font-bold text-primary-text">
					{wrapped.peakMonth ? `${wrapped.peakMonth} · ${wrapped.peakDayOfWeek ?? ''}` : 'No plays'}
				</p>
				<p class="text-[10px] text-fg-secondary">
					{formatCount(wrapped.uniqueMoviesCount, 'movie', 'movies')} · {formatCount(wrapped.uniqueShowsCount, 'show', 'shows')}
				</p>
			</div>
		</div>
	{/if}
</section>

<Sheet
	bind:open={sheetOpen}
	onOpenChange={(v) => (sheetOpen = v)}
	title={`${subjectName} · ${year} Year in Review`}
	description="Annual playback summary, monthly cadence, top media, and most-rewatched favorites"
>
	{#if !wrapped}
		<p class="py-8 text-center font-mono text-xs text-fg-muted">
			{loading ? 'Loading Year in Review…' : 'No Year in Review data available'}
		</p>
	{:else}
		<div class="flex flex-col gap-4">
			<div class="grid grid-cols-2 gap-2.5">
				<div class="rounded-lg border border-border bg-elevated p-3">
					<span class="text-[10px] font-semibold uppercase text-fg-muted">Total Watch Time</span>
					<p class="mt-1 font-mono text-lg font-bold text-cyan-hi tabular-nums">
						{formatDurationSec(wrapped.totalWatchDurationSec)}
					</p>
					<p class="text-[10px] text-fg-secondary">{formatCount(wrapped.totalPlays, 'play', 'plays')}</p>
				</div>
				<div class="rounded-lg border border-border bg-elevated p-3">
					<span class="text-[10px] font-semibold uppercase text-fg-muted">Longest Streak</span>
					<p class="mt-1 flex items-center gap-1 font-mono text-lg font-bold text-primary-text tabular-nums">
						<Flame class="h-4 w-4" aria-hidden="true" />
						{formatCount(wrapped.longestBingeStreakDays, 'day', 'days')}
					</p>
					<p class="text-[10px] text-fg-secondary">
						{formatStatPercent(wrapped.averageCompletionPercent)} avg completion
					</p>
				</div>
			</div>

			<div class="flex flex-col gap-2 rounded-lg border border-border bg-elevated p-3">
				<div class="flex items-center justify-between">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Monthly Activity ({wrapped.year})
					</span>
					{#if wrapped.peakMonth}
						<Tag tone="cyan" mono>Peak: {wrapped.peakMonth}</Tag>
					{/if}
				</div>
				<BarChart points={wrappedMonthBars} heightClass="h-28" />
			</div>

			{#if wrapped.topMovies.length > 0}
				<div class="flex flex-col gap-1.5">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">Top Movies ({wrapped.year})</h3>
					{#each wrapped.topMovies.slice(0, 3) as movie, idx (movie.ratingKey)}
						<div class="flex items-center justify-between rounded-lg bg-elevated px-3 py-2 text-xs">
							<span class="truncate font-medium text-fg-primary">
								{idx + 1}. {movie.title}
							</span>
							<span class="shrink-0 font-mono text-[11px] text-fg-secondary tabular-nums">
								{formatCount(movie.playCount, 'play', 'plays')} · {formatDurationSec(movie.watchDurationSec)}
							</span>
						</div>
					{/each}
				</div>
			{/if}

			{#if wrapped.topShows.length > 0}
				<div class="flex flex-col gap-1.5">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">Top Shows ({wrapped.year})</h3>
					{#each wrapped.topShows.slice(0, 3) as show, idx (show.title)}
						<div class="flex items-center justify-between rounded-lg bg-elevated px-3 py-2 text-xs">
							<span class="truncate font-medium text-fg-primary">
								{idx + 1}. {show.title}
							</span>
							<span class="shrink-0 font-mono text-[11px] text-fg-secondary tabular-nums">
								{formatCount(show.playCount, 'play', 'plays')} · {formatDurationSec(show.watchDurationSec)}
							</span>
						</div>
					{/each}
				</div>
			{/if}

			{#if wrapped.mostRewatched.length > 0}
				<div class="flex flex-col gap-1.5">
					<h3 class="font-heading text-xs font-semibold text-fg-primary">
						Most Rewatched ({wrapped.year})
					</h3>
					{#each wrapped.mostRewatched.slice(0, 3) as item (item.ratingKey)}
						<div class="flex items-center justify-between rounded-lg bg-elevated px-3 py-2 text-xs">
							<span class="truncate font-medium text-fg-primary">
								{item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
							</span>
							<Tag tone="primary" mono>{item.playCount}x</Tag>
						</div>
					{/each}
				</div>
			{/if}
		</div>
	{/if}
</Sheet>
