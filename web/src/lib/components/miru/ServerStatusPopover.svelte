<script lang="ts">
	import { Popover } from 'bits-ui';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import type { MediaServerSummaryDto } from '$api/types';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { getServerStatus } from '$lib/serverStatus';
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
						: 'bg-accent'
	);
	const visibleSummary = $derived(allUnknown ? `?/${statuses.length} unknown` : `${upCount}/${statuses.length} up`);
	// Starts with the visible count, so the name contains what sighted users see (WCAG 2.5.3)
	const summaryLabel = $derived(
		`${visibleSummary}. Media server status: ${statuses.map(({ server, status }) => `${formatDisambiguatedServerName(server, servers)} ${status.label}`).join(', ')}`
	);
</script>

<Popover.Root bind:open>
	<Popover.Trigger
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
	</Popover.Trigger>
	<Popover.Portal>
		<Popover.Content
			side="bottom"
			align="end"
			sideOffset={8}
			collisionPadding={12}
			aria-label="Media server status"
			class="miru-popover z-50 w-64 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
		>
			<Popover.Arrow class="text-border-strong" width={10} height={5} />
			<p class="mb-2 font-heading text-xs font-semibold text-fg-muted">
				Media servers
			</p>
			<ServerStatusList {servers} {stale} />
		</Popover.Content>
	</Popover.Portal>
</Popover.Root>
