<script lang="ts">
	import { serversStore } from '$stores/servers.svelte';
	import { getServerStatus } from '$lib/serverStatus';
	import { cn } from '$lib/utils';

	type Props = {
		selectedServerId: string | null;
		onchange: (serverId: string | null) => void;
		class?: string;
	};

	let { selectedServerId, onchange, class: className = '' }: Props = $props();

	let scrollerEl: HTMLDivElement | undefined = $state();
	let canScrollRight = $state(false);

	function updateOverflow() {
		if (!scrollerEl) {
			canScrollRight = false;
			return;
		}
		canScrollRight = scrollerEl.scrollWidth - scrollerEl.clientWidth - scrollerEl.scrollLeft > 4;
	}

	$effect(() => {
		const el = scrollerEl;
		void serversStore.servers.length;
		if (!el) return;
		updateOverflow();
		if (typeof ResizeObserver === 'undefined') return;
		const observer = new ResizeObserver(() => updateOverflow());
		observer.observe(el);
		return () => observer.disconnect();
	});
</script>

{#if serversStore.servers.length > 1}
	<div class={cn('relative', className)}>
		<div
			bind:this={scrollerEl}
			onscroll={updateOverflow}
			role="group"
			aria-label="Filter by media server"
			class="flex flex-nowrap items-center gap-1.5 overflow-x-auto p-0.5 sm:flex-wrap sm:overflow-visible sm:p-0"
		>
		<button
			type="button"
			aria-pressed={selectedServerId === null}
			onclick={() => onchange(null)}
			class={cn(
				'inline-flex shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-lg border px-2.5 py-1.5 font-heading text-xs font-semibold transition-colors',
				selectedServerId === null
					? 'border-cyan/60 bg-cyan-soft text-cyan-hi'
					: 'border-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
			)}
		>
			All Servers
		</button>
		{#each serversStore.servers as server (server.id)}
			{@const active = selectedServerId === server.id}
			{@const status = server.configured ? getServerStatus(server, { stale: serversStore.stale }) : null}
			<button
				type="button"
				aria-pressed={active}
				title={status ? `${server.name}: ${status.label}` : `${server.name}: not connected`}
				onclick={() => onchange(server.id)}
				class={cn(
					'inline-flex shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-lg border px-2.5 py-1.5 font-heading text-xs font-semibold transition-colors',
					active
						? 'border-cyan/60 bg-cyan-soft text-cyan-hi'
						: 'border-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
				)}
			>
				<span
					aria-hidden="true"
					data-status={status?.kind ?? 'not-connected'}
					class={cn('h-1.5 w-1.5 rounded-full', status?.dotClass ?? 'bg-fg-muted')}
				></span>
				<span class="font-heading text-xs font-medium text-fg-muted">{server.serverType.toUpperCase()}</span>
				<span>{server.name}</span>
				{#if !server.configured}
					<span class="font-normal text-fg-muted">(Disconnected)</span>
				{/if}
			</button>
		{/each}
		</div>
		{#if canScrollRight}
			<div
				aria-hidden="true"
				class="pointer-events-none absolute inset-y-0 right-0 w-7 bg-gradient-to-l from-canvas to-transparent sm:hidden"
			></div>
		{/if}
	</div>
{/if}
