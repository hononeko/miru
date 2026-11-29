<script lang="ts" module>
	import type { Component } from 'svelte';

	export type SegmentOption<V> = {
		value: V;
		label: string;
		icon?: Component<{ class?: string }>;
		/** Longer description, shown as a tooltip */
		title?: string;
	};
</script>

<script lang="ts" generics="T extends string | number">
	import { cn } from '$lib/utils';

	/**
	 * Picks one of a few options: a time range, a view, a filter. A radio group, so keyboard users reach it with one
	 * Tab and move between options with the arrow keys, Home and End (DESIGN.md, Segmented controls).
	 */
	type Props = {
		options: ReadonlyArray<SegmentOption<T>>;
		/** The selected option; unset selects none, and the first option takes the Tab stop */
		value: T | null | undefined;
		onchange: (value: T) => void;
		/** Accessible name of the group, such as "Time range" */
		label: string;
		/** Monospace labels, for numbers such as 7d / 30d */
		mono?: boolean;
		/** Stretch to the container's width with equal segments, as in forms */
		fullWidth?: boolean;
		class?: string;
	};

	let { options, value, onchange, label, mono = false, fullWidth = false, class: className = '' }: Props = $props();

	const buttons: HTMLButtonElement[] = [];
	const selectedIndex = $derived(options.findIndex((option) => option.value === value));

	function select(index: number) {
		onchange(options[index].value);
		buttons[index]?.focus();
	}

	function handleKeydown(event: KeyboardEvent, index: number) {
		const last = options.length - 1;
		const next =
			event.key === 'ArrowRight' || event.key === 'ArrowDown'
				? index === last ? 0 : index + 1
				: event.key === 'ArrowLeft' || event.key === 'ArrowUp'
					? index === 0 ? last : index - 1
					: event.key === 'Home'
						? 0
						: event.key === 'End'
							? last
							: -1;
		if (next < 0) return;
		event.preventDefault();
		select(next);
	}
</script>

<div
	role="radiogroup"
	aria-label={label}
	class={cn(
		'items-center gap-0.5 rounded-lg border border-border bg-surface p-0.5',
		fullWidth ? 'grid' : 'inline-flex',
		className
	)}
	style:grid-template-columns={fullWidth ? `repeat(${options.length}, minmax(0, 1fr))` : undefined}
>
	{#each options as option, index (option.value)}
		{@const active = index === selectedIndex}
		{@const Icon = option.icon}
		<button
			bind:this={buttons[index]}
			type="button"
			role="radio"
			aria-checked={active}
			tabindex={active || (selectedIndex < 0 && index === 0) ? 0 : -1}
			title={option.title}
			onclick={() => onchange(option.value)}
			onkeydown={(event) => handleKeydown(event, index)}
			class={cn(
				'inline-flex min-h-7 cursor-pointer items-center justify-center gap-1.5 rounded-md border px-2.5 py-1 text-xs whitespace-nowrap transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-cyan active:scale-[0.97] motion-reduce:transition-none motion-reduce:active:scale-100',
				mono ? 'font-mono tabular-nums' : 'font-heading',
				active
					? 'border-cyan/60 bg-cyan-soft font-semibold text-cyan-hi'
					: 'border-transparent font-medium text-fg-secondary hover:text-fg-primary'
			)}
		>
			{#if Icon}
				<Icon class="h-3.5 w-3.5 shrink-0" />
			{/if}
			{option.label}
		</button>
	{/each}
</div>
