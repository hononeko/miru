<script lang="ts">
	import Heart from '@lucide/svelte/icons/heart';
	import Leaf from '@lucide/svelte/icons/leaf';
	import Moon from '@lucide/svelte/icons/moon';
	import Snowflake from '@lucide/svelte/icons/snowflake';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Sprout from '@lucide/svelte/icons/sprout';
	import Sun from '@lucide/svelte/icons/sun';
	import TreePine from '@lucide/svelte/icons/tree-pine';
	import type { WrappedPatternTheme } from '$api/types';

	type Props = {
		theme: WrappedPatternTheme;
		class?: string;
	};

	let { theme, class: className = 'h-3.5 w-3.5' }: Props = $props();
</script>

{#if theme === 'festive'}
	<TreePine class={className} aria-hidden="true" />
{:else if theme === 'halloween'}
	<Moon class={className} aria-hidden="true" />
{:else if theme === 'valentines'}
	<Heart class={className} aria-hidden="true" />
{:else if theme === 'new_year'}
	<Sparkles class={className} aria-hidden="true" />
{:else if theme === 'spring'}
	<Sprout class={className} aria-hidden="true" />
{:else if theme === 'summer'}
	<Sun class={className} aria-hidden="true" />
{:else if theme === 'autumn'}
	<Leaf class={className} aria-hidden="true" />
{:else if theme === 'winter'}
	<Snowflake class={className} aria-hidden="true" />
{/if}
