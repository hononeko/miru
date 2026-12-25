<script lang="ts">
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import type { MediaServerSummaryDto } from '$api/types';
	import Popover from '$components/ui/Popover.svelte';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { getServerStatus, POLLING_DOT_CLASS } from '$lib/serverStatus';
	import { cn } from '$lib/utils';
	import ServerStatusList from './ServerStatusList.svelte';

	type Props = {
		servers: MediaServerSummaryDto[];
		stale?: boolean;
		class?: string;
	};

	let { servers, stale = false, class: className = '' }: Props = $props();

	let open = $state(false);

	const statuses = $derived(servers.map((server) => ({ server, status: getServerStatus(server, { stale }) })));
	const allUnknown = $derived(stale || (statuses.length > 0 && statuses.every(({ status }) => status.kind === 'unknown')));
	// Reachable servers out of all of them, so the trigger does not rely on dot colours alone (WCAG 1.4.1)
	const upCount = $derived(
		statuses.filter(({ status }) => status.kind !== 'offline' && status.kind !== 'unknown').length
	);
	const degraded = $derived(!allUnknown && upCount < statuses.length);
	const anyReconnecting = $derived(
		!degraded && !allUnknown && statuses.some(({ status }) => status.kind === 'reconnecting')
	);
	const aggregateDotClass = $derived(
		degraded
			? 'bg-danger'
			: anyReconnecting
				? 'bg-warning animate-pulse motion-reduce:animate-none'
				: allUnknown
					? 'bg-fg-muted'
					: statuses.some(({ status }) => status.kind === 'live')
						? 'bg-success'
						: POLLING_DOT_CLASS
	);
	const visibleSummary = $derived(allUnknown ? `?/${statuses.length} unknown` : `${upCount}/${statuses.length} up`);
	// Starts with the visible count, so the name contains what sighted users see (WCAG 2.5.3)
	const summaryLabel = $derived(
		`${visibleSummary}. Media server status: ${statuses.map(({ server, status }) => `${formatDisambiguatedServerName(server, servers)} ${status.label}`).join(', ')}`
	);
</script>

<Popover
	bind:open
	side="bottom"
	align="end"
	ariaLabel="Media server status"
	class="w-64"
>
	{#snippet trigger({ props })}
		<button
			{...props}
			type="button"
			aria-label={summaryLabel}
			class={cn(
				'group inline-flex min-h-10 sm:h-8 sm:min-h-0 shrink-0 cursor-pointer items-center gap-1 rounded-full border px-2 transition-[border-color,transform,translate,scale] duration-150 active:scale-95 motion-reduce:active:scale-100 data-[state=open]:border-border-strong',
				degraded
					? 'border-danger/60 bg-danger-soft hover:border-danger'
					: 'border-input-border bg-elevated hover:border-accent',
				className
			)}
		>
			<span
				aria-hidden="true"
				data-testid="server-status-aggregate-dot"
				class={cn('h-2 w-2 shrink-0 rounded-full sm:hidden', aggregateDotClass)}
			></span>
			{#each statuses as { server, status } (server.id)}
				<span
					aria-hidden="true"
					data-testid="server-status-individual-dot"
					class={cn(
						'hidden h-2 w-2 rounded-full sm:inline-block',
						status.dotClass,
						status.kind === 'reconnecting' && 'animate-pulse motion-reduce:animate-none'
					)}
				></span>
			{/each}
			<span
				aria-hidden="true"
				class={cn(
					'ml-0.5 font-mono text-xs font-semibold tabular-nums',
					degraded ? 'text-danger' : 'text-fg-secondary'
				)}
			>
				{visibleSummary}
			</span>
			<ChevronDown
				class="h-3 w-3 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] group-data-[state=open]:rotate-180 motion-reduce:transition-none"
				aria-hidden="true"
			/>
		</button>
	{/snippet}
	<div class="mb-1.5 flex items-center justify-between gap-2">
		<p class="font-heading text-xs font-semibold text-fg-muted">
			Media servers
		</p>
		<span
			class={cn(
				'font-mono text-xs tabular-nums',
				degraded ? 'font-semibold text-danger' : anyReconnecting ? 'font-semibold text-warning' : 'text-fg-muted'
			)}
		>
			{visibleSummary}
		</span>
	</div>
	<ServerStatusList {servers} {stale} class="-mx-1.5" />
</Popover>
