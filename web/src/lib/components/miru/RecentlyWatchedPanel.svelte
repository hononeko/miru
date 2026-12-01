<script lang="ts">
	import type { HistoryItemDto } from '$api/types';
	import { serversStore } from '$stores/servers.svelte';
	import { cn } from '$lib/utils';
	import PlayRow from './PlayRow.svelte';

	type Props = {
		items: HistoryItemDto[];
		loading?: boolean;
		error?: string | null;
		analyticsHref: string;
		showUser?: boolean;
		class?: string;
	};

	let {
		items,
		loading = false,
		error = null,
		analyticsHref,
		showUser = true,
		class: className = ''
	}: Props = $props();
</script>

<section class={cn('flex flex-col gap-3', className)}>
	<div class="flex items-center justify-between gap-2">
		<h2 class="font-heading text-base font-semibold text-fg-primary">Recently Watched</h2>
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
			class={cn(
				'grid grid-cols-1 gap-3 transition-opacity duration-150 xl:grid-cols-2',
				loading && 'opacity-65'
			)}
		>
			{#each items as item (item.id)}
				<PlayRow
					play={item}
					{showUser}
					showServer={serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
					showPoster
					clickableCard
				/>
			{/each}
		</div>
	{/if}
</section>
