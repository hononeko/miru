<script lang="ts">
	import type { Snippet } from 'svelte';
	import { modeCrossfadeIn, modeCrossfadeOut } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		/** Discriminant key; changing it pins and fades out the previous content before settling in the next. */
		mode: string | number | boolean;
		/** Optional classes for the outer `relative` host container. */
		class?: string;
		/** Optional classes for the keyed inner content wrapper. */
		innerClass?: string;
		/** Optional enter duration override in ms (defaults to `modeCrossfadeIn` default). */
		duration?: number;
		/** Optional exit duration override in ms (defaults to `modeCrossfadeOut` default). */
		exitDuration?: number;
		/** Optional enter delay override in ms (defaults to `modeCrossfadeIn` default). */
		delay?: number;
		/** Optional vertical settle offset in px (defaults to `modeCrossfadeIn` default). */
		y?: number;
		children: Snippet;
	};

	let {
		mode,
		class: className = '',
		innerClass = '',
		duration,
		exitDuration,
		delay,
		y,
		children
	}: Props = $props();
</script>

<div class={cn('relative', className)}>
	{#key mode}
		<div
			class={innerClass || undefined}
			in:modeCrossfadeIn={{ duration, delay, y }}
			out:modeCrossfadeOut={{ duration: exitDuration }}
		>
			{@render children()}
		</div>
	{/key}
</div>
