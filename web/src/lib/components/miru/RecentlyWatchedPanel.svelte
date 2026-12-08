<script lang="ts">
	import { flip } from 'svelte/animate';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import type { HistoryItemDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { easeOutQuart, motionDuration, sweepIn, sweepOut } from '$lib/motion';
	import { serversStore } from '$stores/servers.svelte';
	import { cn } from '$lib/utils';
	import PlayRow from './PlayRow.svelte';

	type Props = {
		items: HistoryItemDto[];
		loading?: boolean;
		error?: string | null;
		onRetry?: () => void;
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
		onRetry,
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
			class="-mr-2 inline-flex min-h-9 shrink-0 items-center rounded-lg px-2 py-1.5 font-heading text-xs font-semibold text-cyan-hi transition-colors duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none [-webkit-tap-highlight-color:transparent]"
		>
			Analytics & History →
		</a>
	</div>

	{#if error}
		<div
			role="alert"
			class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			<span>{error}</span>
			{#if onRetry}
				<Button variant="outline" size="sm" onclick={onRetry}>
					<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
					Retry
				</Button>
			{/if}
		</div>
	{:else if items.length === 0 && loading}
		<div role="status" class="grid grid-cols-1 gap-3 xl:grid-cols-2">
			<span class="sr-only">Loading recent plays…</span>
			{#each [0, 1, 2, 3] as idx (idx)}
				<div
					aria-hidden="true"
					class="flex items-center gap-3 rounded-xl border border-border bg-surface p-3"
				>
					<div class="h-[78px] w-[52px] shrink-0 animate-pulse rounded-lg bg-elevated motion-reduce:animate-none sm:h-[84px] sm:w-14"></div>
					<div class="flex min-w-0 flex-1 flex-col gap-2">
						<div class="flex items-center justify-between gap-2">
							<div class="h-4 w-2/5 animate-pulse rounded bg-elevated motion-reduce:animate-none"></div>
							<div class="h-3.5 w-8 animate-pulse rounded bg-elevated motion-reduce:animate-none"></div>
						</div>
						<div class="h-3 w-3/5 animate-pulse rounded bg-elevated/80 motion-reduce:animate-none"></div>
						<div class="flex items-center justify-between gap-2 pt-1">
							<div class="h-5 w-20 animate-pulse rounded-full bg-elevated motion-reduce:animate-none"></div>
							<div class="h-3 w-28 animate-pulse rounded bg-elevated/80 motion-reduce:animate-none"></div>
						</div>
					</div>
				</div>
			{/each}
		</div>
	{:else if items.length === 0}
		<EmptyState
			compact
			title="No plays recorded yet"
			description="Completed playback sessions will appear here automatically."
			class="rounded-xl border border-dashed border-border-strong bg-surface/60 py-8"
		/>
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
