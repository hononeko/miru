<script lang="ts">
	import type { Snippet } from 'svelte';
	import { cn } from '$lib/utils';

	type Props = {
		label: string;
		value: string;
		subtitle?: string;
		class?: string;
		extra?: Snippet;
	};

	let {
		label,
		value,
		subtitle,
		class: className = '',
		extra
	}: Props = $props();
</script>

<div
	class={cn(
		'flex flex-col justify-between gap-1.5 rounded-xl border border-border bg-surface p-3 shadow-xs transition-colors duration-150 hover:border-border-strong sm:gap-2 sm:p-4 dark:shadow-none',
		className
	)}
>
	<span class="font-heading text-xs font-semibold text-fg-secondary">{label}</span>
	<div class="font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-2xl">
		{value}
	</div>
	{#if extra}
		{@render extra()}
	{/if}
	{#if subtitle}
		<!-- Wraps rather than truncates: the breakdown is the point of the subtitle on a narrow tile -->
		<p class="text-xs text-pretty text-fg-muted">{subtitle}</p>
	{/if}
</div>
