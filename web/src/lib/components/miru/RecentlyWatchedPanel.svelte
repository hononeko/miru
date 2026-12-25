<script lang="ts">
	import { flip } from 'svelte/animate';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import type { HistoryItemDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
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
		/** Opens full play diagnostics (`PlayDetailContent`) when clicked */
		onOpenPlay?: (play: HistoryItemDto) => void;
		/** Highlights the currently selected play when its details sheet is open */
		selectedPlayId?: string | null;
		/** Play IDs that just arrived from a finished live stream (drives sweepIn + handoff accent). */
		arrivedIds?: ReadonlySet<string>;
		/** Optional active category scope badge shown next to the heading (e.g. "Video", "Live TV"). */
		filterLabel?: string | null;
		class?: string;
	};

	let {
		items,
		loading = false,
		error = null,
		onRetry,
		analyticsHref,
		showUser = true,
		onOpenPlay,
		selectedPlayId = null,
		arrivedIds,
		filterLabel = null,
		class: className = ''
	}: Props = $props();

	const hasArrivals = $derived((arrivedIds?.size ?? 0) > 0);
	const watchedItems = $derived(
		items.filter((item) => item.mediaType.trim().toLowerCase() !== 'track')
	);
</script>

<section class={cn('flex flex-col gap-3', className)}>
	<div class="flex items-center justify-between gap-2">
		<div class="flex min-w-0 items-center gap-2">
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Recently Watched
			</h2>
			{#if filterLabel}
				<span data-testid="recently-watched-filter-tag" class="inline-flex shrink-0">
					<Tag tone="neutral">{filterLabel}</Tag>
				</span>
			{/if}
		</div>
		<a
			href={analyticsHref}
			class="-mr-2 inline-flex min-h-11 shrink-0 items-center rounded-lg px-2 py-1.5 font-heading text-xs font-semibold text-accent-hi transition-colors duration-150 ease-[var(--ease-out-quart)] hover:bg-elevated hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:min-h-9 [-webkit-tap-highlight-color:transparent]"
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
	{:else if watchedItems.length === 0 && loading}
		<div role="status" aria-busy="true" class="grid grid-cols-1 gap-3 xl:grid-cols-2">
			<span class="sr-only">Loading recent plays…</span>
			{#each [0, 1, 2, 3] as idx (idx)}
				<div
					aria-hidden="true"
					class="flex items-start gap-3 rounded-2xl border border-border bg-surface p-3"
				>
					<Skeleton rounded="md" class="h-[78px] w-[52px] shrink-0 sm:h-[84px] sm:w-14" />
					<div class="flex min-w-0 flex-1 flex-col gap-2">
						<div class="flex items-center justify-between gap-2">
							<Skeleton class="h-4 w-2/5" />
							<Skeleton tone="muted" class="h-3.5 w-8" />
						</div>
						<Skeleton tone="muted" class="h-3 w-3/5" />
						<div class="flex items-center justify-between gap-2 pt-1">
							<Skeleton rounded="full" class="h-5 w-20" />
							<Skeleton tone="muted" class="h-3 w-28" />
						</div>
					</div>
				</div>
			{/each}
		</div>
	{:else if watchedItems.length === 0}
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
				'grid grid-cols-1 gap-3 transition-opacity duration-150 xl:grid-cols-2 xl:auto-rows-fr',
				loading && 'opacity-65'
			)}
		>
			{#each watchedItems as item, idx (item.id)}
				{@const arrived = arrivedIds?.has(item.id) ?? false}
				<div
					class="h-full"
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
						selected={selectedPlayId === item.id}
						onopen={onOpenPlay ? () => onOpenPlay(item) : undefined}
						class={arrived ? 'miru-recent-arrived' : undefined}
					/>
				</div>
			{/each}
		</div>
	{/if}
</section>

<style>
	@keyframes -global-miru-recent-border-glow {
		0% {
			border-color: color-mix(in srgb, var(--accent) 58%, var(--border));
			box-shadow: 0 0 0 1px color-mix(in srgb, var(--accent) 22%, transparent);
		}
		100% {
			border-color: var(--border);
			box-shadow: 0 0 0 0 transparent;
		}
	}

	@keyframes -global-miru-recent-sheen {
		0% {
			opacity: 0;
			transform: translateX(-110%) skewX(-16deg);
		}
		20% {
			opacity: 1;
		}
		100% {
			opacity: 0;
			transform: translateX(130%) skewX(-16deg);
		}
	}

	div[data-arrived='true'] :global(.miru-recent-arrived) {
		position: relative;
		overflow: hidden;
		isolation: isolate;
		animation: miru-recent-border-glow 720ms var(--ease-out-quart) both;
	}

	div[data-arrived='true'] :global(.miru-recent-arrived::after) {
		content: '';
		position: absolute;
		inset: 0;
		pointer-events: none;
		opacity: 0;
		background: linear-gradient(
			105deg,
			transparent 24%,
			color-mix(in srgb, var(--accent) 16%, transparent) 50%,
			transparent 76%
		);
		animation: miru-recent-sheen 520ms var(--ease-out-quart) 40ms both;
	}

	:global(:root[data-motion='reduced']) div[data-arrived='true'] :global(.miru-recent-arrived) {
		animation: none !important;
	}

	:global(:root[data-motion='reduced']) div[data-arrived='true'] :global(.miru-recent-arrived::after) {
		animation: none !important;
		display: none !important;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) div[data-arrived='true'] :global(.miru-recent-arrived) {
			animation: none !important;
		}

		:global(:root:not([data-motion='full'])) div[data-arrived='true'] :global(.miru-recent-arrived::after) {
			animation: none !important;
			display: none !important;
		}
	}
</style>
