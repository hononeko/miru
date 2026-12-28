<script lang="ts">
	import Button from '$components/ui/Button.svelte';

	type Props = {
		shownCount: number;
		totalCount: number;
		singular: string;
		plural: string;
		loadingMore: boolean;
		loadMoreError: string | null;
		onloadmore: () => void | Promise<void>;
	};

	let {
		shownCount,
		totalCount,
		singular,
		plural,
		loadingMore,
		loadMoreError,
		onloadmore
	}: Props = $props();
</script>

{#if loadMoreError}
	<div
		role="alert"
		class="flex flex-wrap items-center justify-between gap-3 rounded-lg border border-danger/50 bg-danger-soft px-4 py-2.5 text-xs text-danger"
	>
		<span>{loadMoreError}</span>
		<button
			type="button"
			onclick={() => void onloadmore()}
			class="shrink-0 cursor-pointer rounded-sm font-heading text-xs font-semibold text-danger hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			Try again
		</button>
	</div>
{/if}

{#if shownCount < totalCount}
	<div class="flex flex-wrap items-center justify-between gap-3 pt-1">
		<span class="text-xs text-fg-muted">
			Showing <span class="font-mono tabular-nums">{shownCount.toLocaleString()}</span> of <span class="font-mono tabular-nums">{totalCount.toLocaleString()}</span> {totalCount === 1 ? singular : plural}
		</span>
		<Button
			variant="outline"
			size="sm"
			disabled={loadingMore}
			onclick={() => void onloadmore()}
		>
			{loadingMore ? 'Loading more…' : 'Load more'}
		</Button>
	</div>
{/if}
