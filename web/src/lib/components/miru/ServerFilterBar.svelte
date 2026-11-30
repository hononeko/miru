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
	let buttons = $state<(HTMLButtonElement | null)[]>([]);
	let indicator = $state<{ x: number; y: number; width: number; height: number } | null>(null);
	let animateIndicator = $state(false);
	let hasMeasured = false;
	let lastRect: { x: number; y: number; width: number; height: number } | null = null;

	const activeIndex = $derived.by(() => {
		if (selectedServerId === null) return 0;
		const serverIdx = serversStore.servers.findIndex((s) => s.id === selectedServerId);
		return serverIdx >= 0 ? serverIdx + 1 : 0;
	});

	function updateOverflow() {
		if (!scrollerEl) {
			canScrollRight = false;
			return;
		}
		canScrollRight = scrollerEl.scrollWidth - scrollerEl.clientWidth - scrollerEl.scrollLeft > 4;
	}

	function measureIndicator(allowAnimate: boolean) {
		const btn = buttons[activeIndex];
		if (!btn || btn.offsetWidth === 0 || btn.offsetHeight === 0) {
			if (lastRect !== null) {
				lastRect = null;
				indicator = null;
			}
			hasMeasured = false;
			return;
		}
		const next = {
			x: btn.offsetLeft,
			y: btn.offsetTop,
			width: btn.offsetWidth,
			height: btn.offsetHeight
		};
		if (
			lastRect &&
			lastRect.x === next.x &&
			lastRect.y === next.y &&
			lastRect.width === next.width &&
			lastRect.height === next.height
		) {
			return;
		}
		lastRect = next;
		if (!hasMeasured) {
			hasMeasured = true;
			animateIndicator = false;
			indicator = next;
			if (typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					animateIndicator = true;
				});
			}
		} else {
			animateIndicator = allowAnimate;
			indicator = next;
			if (!allowAnimate && typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					animateIndicator = true;
				});
			}
		}
	}

	$effect(() => {
		void activeIndex;
		void serversStore.servers.length;
		measureIndicator(true);
	});

	$effect(() => {
		const el = scrollerEl;
		void serversStore.servers.length;
		if (!el) return;
		updateOverflow();
		measureIndicator(false);
		if (typeof ResizeObserver === 'undefined') return;
		const observer = new ResizeObserver(() => {
			updateOverflow();
			measureIndicator(false);
		});
		observer.observe(el);
		return () => observer.disconnect();
	});
</script>

{#if serversStore.servers.length > 1}
	<div class={cn('relative inline-flex max-w-full self-start overflow-hidden rounded-lg border border-border bg-surface shadow-xs dark:shadow-none', className)}>
		<div
			bind:this={scrollerEl}
			onscroll={updateOverflow}
			role="group"
			aria-label="Filter by media server"
			class="relative flex flex-nowrap items-center gap-0.5 overflow-x-auto p-0.5 sm:flex-wrap sm:overflow-visible"
		>
			{#if indicator}
				<span
					aria-hidden="true"
					data-testid="server-filter-indicator"
					class={cn(
						'pointer-events-none absolute top-0 left-0 rounded-md border border-cyan/60 bg-cyan-soft',
						animateIndicator &&
							'transition-[transform,width,height] duration-[220ms] ease-[var(--ease-out-quart)] motion-reduce:transition-none'
					)}
					style:width={`${indicator.width}px`}
					style:height={`${indicator.height}px`}
					style:transform={`translate3d(${indicator.x}px, ${indicator.y}px, 0)`}
				></span>
			{/if}
			<button
				bind:this={buttons[0]}
				type="button"
				aria-pressed={selectedServerId === null}
				onclick={() => onchange(null)}
				class={cn(
					'relative z-[1] inline-flex min-h-8 sm:min-h-7 shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-md border px-2.5 py-1 font-heading text-xs font-semibold duration-150 ease-[var(--ease-out-quart)] active:scale-[0.97] motion-reduce:transition-none motion-reduce:active:scale-100',
					indicator
						? 'transition-[color,transform]'
						: 'transition-[color,background-color,border-color,transform]',
					selectedServerId === null
						? indicator
							? 'border-transparent text-cyan-hi'
							: 'border-cyan/60 bg-cyan-soft text-cyan-hi'
						: 'border-transparent text-fg-secondary hover:text-fg-primary'
				)}
			>
				All Servers
			</button>
			{#each serversStore.servers as server, i (server.id)}
				{@const active = selectedServerId === server.id}
				{@const status = server.configured ? getServerStatus(server, { stale: serversStore.stale }) : null}
				<button
					bind:this={buttons[i + 1]}
					type="button"
					aria-pressed={active}
					title={status ? `${server.name}: ${status.label}` : `${server.name}: not connected`}
					onclick={() => onchange(server.id)}
					class={cn(
						'relative z-[1] inline-flex min-h-8 sm:min-h-7 shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-md border px-2.5 py-1 font-heading text-xs font-semibold duration-150 ease-[var(--ease-out-quart)] active:scale-[0.97] motion-reduce:transition-none motion-reduce:active:scale-100',
						indicator
							? 'transition-[color,transform]'
							: 'transition-[color,background-color,border-color,transform]',
						active
							? indicator
								? 'border-transparent text-cyan-hi'
								: 'border-cyan/60 bg-cyan-soft text-cyan-hi'
							: 'border-transparent text-fg-secondary hover:text-fg-primary'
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
				class="pointer-events-none absolute inset-y-0 right-0 z-[2] w-7 bg-gradient-to-l from-surface to-transparent sm:hidden"
			></div>
		{/if}
	</div>
{/if}
