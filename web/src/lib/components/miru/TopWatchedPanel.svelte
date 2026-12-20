<script lang="ts">
	import { untrack } from 'svelte';
	import type { AnalyticsMetricPreference, StatsRange, TopMediaStatDto } from '$api/types';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn, formatCount, formatDurationSec, statBarScale } from '$lib/utils';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';

	export type TopWatchedTab = 'shows' | 'movies';
	export type TopWatchedItem = TopMediaStatDto & { kind: 'TV Show' | 'Movie' };

	const MAX_ITEMS = 5;
	const TAB_OPTIONS: ReadonlyArray<SegmentOption<TopWatchedTab>> = [
		{ value: 'shows', label: 'Shows' },
		{ value: 'movies', label: 'Movies' }
	];

	type Props = {
		shows: TopMediaStatDto[];
		movies: TopMediaStatDto[];
		range: StatsRange;
		metric: AnalyticsMetricPreference;
		hasAnyPlays?: boolean;
		loading?: boolean;
		onselect: (item: TopWatchedItem, anchorEl?: HTMLElement | null) => void;
		class?: string;
	};

	let {
		shows,
		movies,
		range,
		metric,
		hasAnyPlays = false,
		loading = false,
		onselect,
		class: className = ''
	}: Props = $props();

	let selectedTab = $state<TopWatchedTab | null>(null);

	const activeTab = $derived.by<TopWatchedTab>(() => {
		if (selectedTab !== null) return selectedTab;
		if (shows.length === 0 && movies.length > 0) return 'movies';
		return 'shows';
	});

	$effect(() => {
		const hasShows = shows.length > 0;
		const hasMovies = movies.length > 0;
		const current = untrack(() => selectedTab);
		if (current === 'shows' && !hasShows && hasMovies) {
			selectedTab = null;
		} else if (current === 'movies' && !hasMovies && hasShows) {
			selectedTab = null;
		}
	});

	function handleTabChange(next: TopWatchedTab) {
		if (next === activeTab) return;
		selectedTab = next;
	}

	const activeKind = $derived<'TV Show' | 'Movie'>(activeTab === 'shows' ? 'TV Show' : 'Movie');
	const visibleItems = $derived((activeTab === 'shows' ? shows : movies).slice(0, MAX_ITEMS));

	const maxMetricValue = $derived(
		Math.max(
			1,
			...visibleItems.map((item) => (metric === 'duration' ? item.watchDurationSec : item.playCount))
		)
	);

	const emptyMessage = $derived.by(() => {
		if (loading) return 'Loading stats…';
		if (shows.length === 0 && movies.length === 0) {
			return hasAnyPlays ? 'No show or movie plays in this range' : 'No plays in this range';
		}
		return activeTab === 'shows' ? 'No show plays in this range' : 'No movie plays in this range';
	});
</script>

<div
	use:smoothResize
	class={cn(
		'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none',
		className
	)}
>
	<div class="flex flex-wrap items-start justify-between gap-2">
		<div class="min-w-0">
			<h3 class="font-heading text-sm font-semibold text-fg-primary">Top Watched ({range})</h3>
			<p class="text-xs text-fg-muted">
				{metric === 'duration' ? 'By watch time' : 'By plays'}
			</p>
		</div>
		<SegmentedControl
			options={TAB_OPTIONS}
			value={activeTab}
			onchange={handleTabChange}
			label="Top watched media type"
			role="tablist"
			idPrefix="top-watched"
		/>
	</div>

	<!-- Reserve 3 ranked rows (3 × 3.875rem + 2 × 0.5rem gap = 12.625rem) so switching between 0–3 shows and movies never shifts layout height -->
	<div
		role="tabpanel"
		id={`top-watched-panel-${activeTab}`}
		aria-labelledby={`top-watched-tab-${activeTab}`}
		class="flex min-h-[12.625rem] flex-1 flex-col"
	>
		{#if loading && visibleItems.length === 0}
			<div role="status" aria-busy="true" class="flex flex-col gap-2">
				<span class="sr-only">Loading stats…</span>
				{#each [82, 68, 56, 44, 34] as barPct, idx (idx)}
					<div class="flex items-center gap-3 rounded-md bg-elevated px-3 py-2.5">
						<Skeleton class="h-3.5 w-5 shrink-0" />
						<div class="flex min-w-0 flex-1 flex-col gap-1.5">
							<Skeleton class="h-3.5 w-3/4 max-w-44" />
							<Skeleton class="h-3 w-20" />
							<Skeleton rounded="full" class="mt-0.5 h-1" style={`width: ${barPct}%`} />
						</div>
						<Skeleton class="h-3.5 w-14 shrink-0" />
					</div>
				{/each}
			</div>
		{:else if visibleItems.length === 0}
			<div
				class="flex flex-1 items-center justify-center rounded-md bg-elevated/50 py-8 text-xs text-fg-muted"
			>
				{emptyMessage}
			</div>
		{:else}
			<ol class="flex flex-col gap-2">
				{#each visibleItems as item, idx (idx)}
					{@const itemVal = metric === 'duration' ? item.watchDurationSec : item.playCount}
					<li>
						<button
							type="button"
							onclick={(e) => onselect({ ...item, kind: activeKind }, e.currentTarget)}
							title={`View details for ${item.title}`}
							class="group flex w-full cursor-pointer items-center gap-2.5 rounded-md bg-elevated px-2.5 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
						>
							<span
								class={cn(
									'w-5 shrink-0 text-center font-mono text-xs font-bold tabular-nums',
									idx === 0 ? 'text-primary-text' : 'text-fg-muted'
								)}
							>
								{String(idx + 1).padStart(2, '0')}
							</span>
							<div class="flex min-w-0 flex-1 flex-col gap-1">
								<p
									class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors motion-reduce:transition-none group-hover:text-accent-hi"
								>
									{item.title}
								</p>
								<p class="truncate font-mono text-xs text-fg-muted tabular-nums">
									{metric === 'duration'
										? formatCount(item.playCount, 'play', 'plays')
										: formatDurationSec(item.watchDurationSec)}
								</p>
								<div class="mt-0.5 h-1 w-full overflow-hidden rounded-full bg-subtle">
									<div
										data-share-bar
										class={cn(
											'h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
											idx === 0 ? 'bg-accent-hi' : 'bg-accent'
										)}
										style:transform={statBarScale((itemVal / maxMetricValue) * 100)}
									></div>
								</div>
							</div>
							<div class="flex shrink-0 items-center gap-1">
								<span class="font-mono text-xs font-semibold text-fg-primary tabular-nums">
									{metric === 'duration'
										? formatDurationSec(item.watchDurationSec)
										: formatCount(item.playCount, 'play', 'plays')}
								</span>
								<ChevronRight
									class="h-3.5 w-3.5 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
									aria-hidden="true"
								/>
							</div>
						</button>
					</li>
				{/each}
			</ol>
		{/if}
	</div>
</div>
