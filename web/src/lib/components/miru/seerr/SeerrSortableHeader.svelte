<script lang="ts">
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ArrowUp from '@lucide/svelte/icons/arrow-up';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import { cn } from '$lib/utils';

	type Props = {
		label: string;
		direction: 'ascending' | 'descending' | 'none';
		align?: 'left' | 'right';
		title?: string;
		class?: string;
		onclick: () => void;
	};

	let {
		label,
		direction,
		align = 'right',
		title,
		class: className,
		onclick
	}: Props = $props();
</script>

<th
	scope="col"
	aria-sort={direction}
	class={cn('p-0', align === 'right' && 'text-right', className)}
>
	<button
		type="button"
		{onclick}
		{title}
		class={cn(
			'group inline-flex w-full cursor-pointer items-center gap-1 px-4 py-2.5 transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
			align === 'right' && 'justify-end',
			direction !== 'none' && 'text-fg-primary'
		)}
	>
		{label}
		{#if direction === 'none'}
			<ArrowUpDown class="h-3 w-3 opacity-50 transition-opacity group-hover:opacity-100" aria-hidden="true" />
		{:else if direction === 'descending'}
			<ArrowDown class="h-3 w-3 text-fg-primary" aria-hidden="true" />
		{:else}
			<ArrowUp class="h-3 w-3 text-fg-primary" aria-hidden="true" />
		{/if}
	</button>
</th>
