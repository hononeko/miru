<script lang="ts">
	import type { MediaServerSummaryDto } from '$api/types';
	import { getProviderDisplayName } from '$lib/providers/core';
	import { formatDisambiguatedServerName, getServerDisambiguator } from '$lib/serverLabels';
	import { getServerStatus } from '$lib/serverStatus';
	import { cn } from '$lib/utils';
	import ServerProviderGlyph from './ServerProviderGlyph.svelte';

	type Props = {
		servers: MediaServerSummaryDto[];
		stale?: boolean;
		class?: string;
	};

	let { servers, stale = false, class: className = '' }: Props = $props();
</script>

<ul aria-label="Media server status" class={cn('flex flex-col gap-0.5', className)}>
	{#each servers as server (server.id)}
		{@const status = getServerStatus(server, { stale })}
		{@const disambiguator = getServerDisambiguator(server, servers)}
		{@const fullName = formatDisambiguatedServerName(server, servers)}
		{@const providerName = getProviderDisplayName(server.serverType)}
		<li
			class={cn(
				'flex min-w-0 items-center justify-between gap-1.5 rounded-md px-1.5 py-1 transition-colors duration-150',
				status.kind === 'offline' && 'bg-danger-soft/50'
			)}
			title={`${fullName} (${providerName}): ${status.description}`}
			data-server-id={server.id}
			data-status={status.kind}
		>
			<span class="flex min-w-0 flex-1 items-center gap-1.5">
				<ServerProviderGlyph
					serverType={server.serverType}
					class={cn(
						'h-3.5 w-3.5 shrink-0',
						status.kind === 'offline' ? 'text-danger' : 'text-fg-muted'
					)}
				/>
				<span class="min-w-0 truncate font-heading text-xs font-medium text-fg-primary">
					{server.name}{#if disambiguator}<span class="ml-1 font-mono font-normal text-fg-muted">({disambiguator})</span>{/if}<span class="sr-only"> ({providerName})</span>
				</span>
			</span>
			<span class="inline-flex shrink-0 items-center gap-1 whitespace-nowrap">
				<span
					aria-hidden="true"
					class={cn(
						'shrink-0 rounded-full',
						status.kind === 'polling' ? 'h-[7px] w-[7px]' : 'h-1.5 w-1.5',
						status.dotClass,
						status.kind === 'reconnecting' && 'animate-pulse motion-reduce:animate-none'
					)}
				></span>
				<span
					class={cn(
						'font-heading text-xs',
						status.kind === 'offline'
							? 'font-semibold text-danger'
							: status.kind === 'reconnecting'
								? 'font-semibold text-warning'
								: status.kind === 'live' || status.kind === 'polling'
									? 'font-medium text-fg-secondary'
									: 'font-medium text-fg-muted'
					)}
				>
					{status.label}
					<span class="sr-only">: {status.description}</span>
				</span>
			</span>
		</li>
	{/each}
</ul>
