<script lang="ts">
	import type { AnalyticsMetricPreference, StatsRange, TopMediaStatDto } from '$api/types';
	import { cn, formatCount, formatDurationSec, statBarWidth } from '$lib/utils';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';

	export type TopWatchedItem = TopMediaStatDto & { kind: 'TV Show' | 'Movie' };

	type Props = {
		items: TopWatchedItem[];
		range: StatsRange;
		metric: AnalyticsMetricPreference;
		loading?: boolean;
		headingTag?: 'h2' | 'h3';
		onselect: (item: TopWatchedItem) => void;
		class?: string;
	};

	let {
		items,
		range,
		metric,
		loading = false,
		headingTag = 'h3',
		onselect,
		class: className = ''
	}: Props = $props();

	const maxMetricValue = $derived(
		Math.max(
			1,
			...items.map((item) => (metric === 'duration' ? item.watchDurationSec : item.playCount))
		)
	);
</script>

<div
	class={cn(
		'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none',
		className
	)}
>
	<div class="flex items-baseline justify-between gap-2">
		{#if headingTag === 'h2'}
			<h2 class="font-heading text-sm font-semibold text-fg-primary">Top Watched ({range})</h2>
		{:else}
			<h3 class="font-heading text-sm font-semibold text-fg-primary">Top Watched ({range})</h3>
		{/if}
		<span class="text-xs text-fg-muted">
			{metric === 'duration' ? 'By watch time' : 'By plays'}
		</span>
	</div>

	{#if items.length === 0}
		<div
			class="flex flex-1 items-center justify-center rounded-lg bg-elevated/50 py-8 text-xs text-fg-muted"
		>
			{loading ? 'Loading stats…' : 'No plays in this range'}
		</div>
	{:else}
		<ol class="flex flex-col gap-2">
			{#each items as item, idx (`${item.kind}:${item.ratingKey}:${idx}`)}
				{@const itemVal = metric === 'duration' ? item.watchDurationSec : item.playCount}
				<li>
					<button
						type="button"
						onclick={() => onselect(item)}
						title={`View details for ${item.title}`}
						class="group flex w-full cursor-pointer items-center gap-3 rounded-xl border border-border/70 bg-elevated/75 px-3 py-2 text-left transition-[background-color,border-color,box-shadow,transform] duration-150 ease-[var(--ease-out-quart)] hover:border-cyan/60 hover:bg-subtle/70 hover:shadow-xs active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:hover:shadow-none motion-reduce:active:scale-100"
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
								class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors group-hover:text-cyan-hi"
							>
								{item.title}
							</p>
							<p class="truncate text-xs text-fg-muted">
								{item.kind} · {metric === 'duration'
									? formatCount(item.playCount, 'play', 'plays')
									: formatDurationSec(item.watchDurationSec)}
							</p>
							<div class="mt-0.5 h-1 w-full overflow-hidden rounded-full bg-subtle">
								<div
									data-share-bar
									class={cn(
										'h-full min-w-0.5 rounded-full transition-[width] duration-500 ease-[var(--ease-out-quart)]',
										idx === 0 ? 'bg-cyan' : 'bg-cyan/55'
									)}
									style:width={statBarWidth((itemVal / maxMetricValue) * 100)}
								></div>
							</div>
						</div>
						<div class="flex shrink-0 items-center gap-1.5">
							<span class="font-mono text-xs font-semibold text-fg-primary tabular-nums">
								{metric === 'duration'
									? formatDurationSec(item.watchDurationSec)
									: formatCount(item.playCount, 'play', 'plays')}
							</span>
							<ChevronRight
								class="h-4 w-4 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:group-hover:translate-x-0"
								aria-hidden="true"
							/>
						</div>
					</button>
				</li>
			{/each}
		</ol>
	{/if}
</div>
