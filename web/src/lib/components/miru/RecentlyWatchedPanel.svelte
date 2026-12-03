<script lang="ts">
	import { flip } from 'svelte/animate';
	import type { HistoryItemDto } from '$api/types';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { easeOutQuart, motionDuration, sweepIn, sweepOut } from '$lib/motion';
	import { serversStore } from '$stores/servers.svelte';
	import { cn } from '$lib/utils';
	import PlayRow from './PlayRow.svelte';

	type Props = {
		items: HistoryItemDto[];
		loading?: boolean;
		error?: string | null;
		analyticsHref: string;
		showUser?: boolean;
		/** Play IDs that just arrived from a finished live stream (drives sweepIn + handoff accent). */
		arrivedIds?: ReadonlySet<string>;
		class?: string;
	};

	let {
		items,
		loading = false,
		error = null,
		analyticsHref,
		showUser = true,
		arrivedIds,
		class: className = ''
	}: Props = $props();

	const hasArrivals = $derived((arrivedIds?.size ?? 0) > 0);
	const hasMusic = $derived(items.some((item) => item.mediaType.toLowerCase() === 'track'));
</script>

<section class={cn('flex flex-col gap-3', className)}>
	<div class="flex items-center justify-between gap-2">
		<h2 class="font-heading text-base font-semibold text-fg-primary">
			{hasMusic ? 'Recently Played' : 'Recently Watched'}
		</h2>
		<a
			href={analyticsHref}
			class="inline-flex min-h-6 shrink-0 items-center font-heading text-xs font-semibold text-cyan-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			Analytics & History →
		</a>
	</div>

	{#if error}
		<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if items.length === 0}
		<div class="rounded-xl border border-border bg-surface px-4 py-8 text-center text-xs text-fg-muted">
			{loading ? 'Loading recent plays…' : 'No plays recorded yet'}
		</div>
	{:else}
		<div
			use:smoothResize
			class={cn(
				'grid grid-cols-1 gap-3 transition-opacity duration-150 xl:grid-cols-2',
				loading && 'opacity-65'
			)}
		>
			{#each items as item, idx (item.id)}
				{@const arrived = arrivedIds?.has(item.id) ?? false}
				<div
					data-arrived={arrived ? 'true' : undefined}
					in:sweepIn={{ duration: arrived ? 260 : 0, delay: arrived ? Math.min(idx * 35, 105) : 0 }}
					out:sweepOut={{ duration: hasArrivals ? 150 : 0 }}
					animate:flip={{ duration: () => (hasArrivals ? motionDuration(260) : 0), easing: easeOutQuart }}
				>
					<PlayRow
						play={item}
						{showUser}
						showServer={serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
						showPoster
						clickableCard
						class={arrived ? 'miru-recent-arrived' : undefined}
					/>
				</div>
			{/each}
		</div>
	{/if}
</section>
