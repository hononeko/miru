<script lang="ts">
	import type { Snippet } from 'svelte';
	import { cn } from '$lib/utils';

	type Props = {
		label: string;
		value: string;
		subtitle?: string;
		mono?: boolean;
		class?: string;
		extra?: Snippet;
	};

	let {
		label,
		value,
		subtitle,
		mono = true,
		class: className = '',
		extra
	}: Props = $props();
</script>

<div
	class={cn(
		'flex flex-col justify-between gap-1.5 rounded-xl border border-border bg-surface p-3 shadow-xs transition-colors duration-150 motion-reduce:transition-none hover:border-border-strong sm:gap-2 sm:p-4 dark:shadow-none',
		className
	)}
>
	<span class="font-heading text-xs font-semibold text-fg-secondary">{label}</span>
	<div
		class={mono
			? 'font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums sm:text-2xl'
			: 'font-heading text-lg font-bold tracking-tight text-fg-primary sm:text-xl'}
	>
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
