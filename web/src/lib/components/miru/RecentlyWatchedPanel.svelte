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

<div
	class={cn(
		'flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none',
		className
	)}
>
	<div class="flex items-baseline justify-between gap-2">
		<h2 class="font-heading text-sm font-semibold text-fg-primary">Recently Watched</h2>
		<a
			href={analyticsHref}
			class="inline-flex min-h-6 shrink-0 items-center font-heading text-xs font-semibold text-cyan-hi transition-colors hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			Analytics & History →
		</a>
	</div>

	{#if error}
		<div class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2.5 text-xs text-danger">
			{error}
		</div>
	{:else if items.length === 0}
		<div class="flex flex-1 items-center justify-center rounded-lg bg-elevated/50 py-8 text-xs text-fg-muted">
			{loading ? 'Loading recent plays…' : 'No plays recorded yet'}
		</div>
	{:else}
		<div class={cn('flex flex-col gap-2 transition-opacity duration-150', loading && 'opacity-65')}>
			{#each items as item (item.id)}
				<PlayRow
					play={item}
					{showUser}
					showServer={serversStore.hasMultipleServers || serversStore.isDisconnected(item.serverId)}
					inset
					showPoster
				/>
			{/each}
		</div>
	{/if}
</div>
