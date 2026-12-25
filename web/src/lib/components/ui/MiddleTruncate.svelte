<script lang="ts">
	import { splitFilenameForMiddleTruncate } from '$lib/format/filenames';
	import { cn } from '$lib/utils';

	type Props = {
		text: string;
		/** Optional explicit tooltip override; defaults to `text`. */
		title?: string;
		class?: string;
	};

	let { text, title, class: className = '' }: Props = $props();

	const parts = $derived(splitFilenameForMiddleTruncate(text));

	let wrapperEl = $state<HTMLSpanElement | null>(null);
	let stemEl = $state<HTMLSpanElement | null>(null);
	let suffixEl = $state<HTMLSpanElement | null>(null);
	let fittedStem = $state<string | null>(null);

	function measureTextWidth(value: string, font: string): number | null {
		if (typeof document === 'undefined') return null;
		try {
			const canvas = document.createElement('canvas');
			const ctx = canvas.getContext('2d');
			if (!ctx) return null;
			ctx.font = font;
			return ctx.measureText(value).width;
		} catch {
			return null;
		}
	}

	function recomputeFittedStem() {
		if (!parts.suffix || !wrapperEl || !stemEl || !suffixEl) {
			fittedStem = null;
			return;
		}
		const availableTotal = wrapperEl.parentElement?.clientWidth ?? wrapperEl.clientWidth;
		const suffixWidth = suffixEl.getBoundingClientRect().width;
		if (availableTotal <= 0 || suffixWidth <= 0) {
			fittedStem = null;
			return;
		}
		const maxStemWidth = availableTotal - suffixWidth - 1;
		if (maxStemWidth <= 0) {
			fittedStem = null;
			return;
		}
		const style = getComputedStyle(stemEl);
		const font =
			style.font && style.font.trim().length > 0
				? style.font
				: `${style.fontWeight} ${style.fontSize} ${style.fontFamily}`;
		const fullWidth = measureTextWidth(parts.stem, font);
		if (fullWidth === null || fullWidth <= maxStemWidth) {
			fittedStem = null;
			return;
		}
		let lo = 1;
		let hi = parts.stem.length - 1;
		let best = 1;
		while (lo <= hi) {
			const mid = Math.floor((lo + hi) / 2);
			const width = measureTextWidth(`${parts.stem.slice(0, mid)}…`, font);
			if (width !== null && width <= maxStemWidth) {
				best = mid;
				lo = mid + 1;
			} else {
				hi = mid - 1;
			}
		}
		fittedStem = `${parts.stem.slice(0, best)}…`;
	}

	$effect(() => {
		// Re-run whenever `parts.stem` or `parts.suffix` changes.
		const _stem = parts.stem;
		const _suffix = parts.suffix;
		if (!_suffix || !wrapperEl || typeof ResizeObserver === 'undefined') {
			fittedStem = null;
			return;
		}
		const target = wrapperEl.parentElement ?? wrapperEl;
		recomputeFittedStem();
		const observer = new ResizeObserver(() => {
			recomputeFittedStem();
		});
		observer.observe(target);
		return () => observer.disconnect();
	});
</script>

<!-- Single sr-only text node keeps screen readers from splitting the filename across two flex runs,
     while select-none ensures dragging across the visible spans copies `text` once verbatim. -->
<span
	bind:this={wrapperEl}
	title={title ?? text}
	data-middle-truncate=""
	class={cn('inline-flex max-w-full min-w-0 items-baseline align-bottom', className)}
>
	{#if parts.suffix}
		<span class="sr-only select-none">{text}</span>
		<span bind:this={stemEl} aria-hidden="true" class="min-w-0 truncate">{fittedStem ?? parts.stem}</span><span bind:this={suffixEl} aria-hidden="true" class="shrink-0">{parts.suffix}</span>
	{:else}
		<span class="min-w-0 truncate">{parts.stem}</span>
	{/if}
</span>
