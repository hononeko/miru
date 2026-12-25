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
</script>

<!-- Single sr-only text node keeps screen readers from splitting the filename across two flex runs,
     while select-none ensures dragging across the visible spans copies `text` once verbatim. -->
<span
	title={title ?? text}
	data-middle-truncate=""
	class={cn('inline-flex max-w-full min-w-0 items-baseline align-bottom', className)}
>
	{#if parts.suffix}
		<span class="sr-only select-none">{text}</span>
		<span aria-hidden="true" class="min-w-0 truncate">{parts.stem}</span><span aria-hidden="true" class="shrink-0">{parts.suffix}</span>
	{:else}
		<span class="min-w-0 truncate">{parts.stem}</span>
	{/if}
</span>
