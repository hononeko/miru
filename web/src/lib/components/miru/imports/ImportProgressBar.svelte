<script lang="ts">
	import type { Snippet } from 'svelte';

	type Props = {
		ariaLabel: string;
		value?: number | null;
		min?: number;
		max?: number;
		/** Normalized 0..1 progress ratio for GPU-composited `scaleX()` fill; null renders indeterminate bar. */
		ratio?: number | null;
		tone?: 'accent' | 'danger';
		status: Snippet;
		aside?: Snippet;
	};

	let {
		ariaLabel,
		value = null,
		min = 0,
		max = 100,
		ratio = null,
		tone = 'accent',
		status,
		aside
	}: Props = $props();

	const clampedRatio = $derived(
		ratio !== null && Number.isFinite(ratio) ? Math.min(1, Math.max(0, ratio)) : null
	);
	const fillBgClass = $derived(tone === 'danger' ? 'bg-danger' : 'bg-accent');
</script>

<div class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3">
	<div class="flex flex-wrap items-center justify-between gap-2 text-xs">
		<span role="status" aria-live="polite" class="min-w-0 break-words font-medium text-fg-primary">
			{@render status()}
		</span>
		{#if aside}
			{@render aside()}
		{/if}
	</div>
	<div
		role="progressbar"
		aria-label={ariaLabel}
		aria-valuemin={min}
		aria-valuemax={max}
		aria-valuenow={value !== null ? value : undefined}
		class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
	>
		{#if clampedRatio !== null}
			<div
				class={`h-full w-full origin-left rounded-full ${fillBgClass} transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none`}
				style:transform={`scaleX(${clampedRatio.toFixed(4)})`}
			></div>
		{:else}
			<div
				class={`h-full w-2/5 rounded-full ${fillBgClass} animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65`}
			></div>
		{/if}
	</div>
</div>
