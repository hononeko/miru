<script lang="ts">
	import type { MediaServerSummaryDto } from '$api/types';
	import { formatDisambiguatedServerName, getServerDisambiguator } from '$lib/serverLabels';
	import { getServerStatus } from '$lib/serverStatus';
	import { cn } from '$lib/utils';
	import ServerBadge from './ServerBadge.svelte';

	type Props = {
		servers: MediaServerSummaryDto[];
		stale?: boolean;
		class?: string;
	};

	let { servers, stale = false, class: className = '' }: Props = $props();
</script>

<ul aria-label="Media server status" class={cn('flex flex-col gap-2.5', className)}>
	{#each servers as server (server.id)}
		{@const status = getServerStatus(server, { stale })}
		{@const disambiguator = getServerDisambiguator(server, servers)}
		{@const fullName = formatDisambiguatedServerName(server, servers)}
		<li
			class="flex min-w-0 flex-col gap-1"
			title={`${fullName}: ${status.description}`}
			data-server-id={server.id}
			data-status={status.kind}
		>
			<span class="flex min-w-0 items-center gap-1.5">
				<span
					aria-hidden="true"
					class={cn(
						'h-2 w-2 shrink-0 rounded-full',
						status.dotClass,
						status.kind === 'reconnecting' && 'animate-pulse motion-reduce:animate-none'
					)}
				></span>
				<span class="min-w-0 truncate font-heading text-xs font-semibold text-fg-primary">
					{server.name}
					{#if disambiguator}
						<span class="ml-1 font-mono font-normal text-fg-muted">({disambiguator})</span>
					{/if}
				</span>
			</span>
			<span class="flex min-w-0 items-center justify-between gap-1.5 pl-3.5">
				<span class={cn('truncate font-heading text-xs font-medium', status.textClass)}>
					{status.label}
					<span class="sr-only">: {status.description}</span>
				</span>
				<ServerBadge serverType={server.serverType} compact class="shrink-0 px-1.5 py-0.5 tracking-normal" />
			</span>
		</li>
	{/each}
</ul>
