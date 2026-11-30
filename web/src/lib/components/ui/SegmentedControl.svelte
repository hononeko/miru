<script lang="ts" module>
	import type { Component } from 'svelte';

	export type SegmentOption<V> = {
		value: V;
		label: string;
		icon?: Component<{ class?: string }>;
		/** Longer description, shown as a tooltip */
		title?: string;
		disabled?: boolean;
	};
</script>

<script lang="ts" generics="T extends string | number">
	import { cn } from '$lib/utils';

	/**
	 * Picks one of a few options: a time range, a view, a filter. Defaults to a radio group; pass role="tablist" when
	 * switching page panels so screen readers announce tabs (DESIGN.md, Segmented controls).
	 */
	type Props = {
		options: ReadonlyArray<SegmentOption<T>>;
		/** The selected option; unset selects none, and the first enabled option takes the Tab stop */
		value: T | null | undefined;
		onchange: (value: T) => void;
		/** Accessible name of the group, such as "Time range" */
		label: string;
		/** Monospace labels, for numbers such as 7d / 30d */
		mono?: boolean;
		/** Stretch to the container's width with equal segments, as in forms */
		fullWidth?: boolean;
		/** Use "tablist" when the control switches distinct tab panels */
		role?: 'radiogroup' | 'tablist';
		/** When role="tablist", sets id="{idPrefix}-tab-{value}" and aria-controls="{idPrefix}-panel-{value}" */
		idPrefix?: string;
		class?: string;
	};

	let {
		options,
		value,
		onchange,
		label,
		mono = false,
		fullWidth = false,
		role = 'radiogroup',
		idPrefix,
		class: className = ''
	}: Props = $props();

	let buttons = $state<(HTMLButtonElement | null)[]>([]);
	const selectedIndex = $derived(options.findIndex((option) => option.value === value && !option.disabled));
	const firstEnabledIndex = $derived(options.findIndex((option) => !option.disabled));
	const isTabs = $derived(role === 'tablist');

	function findEnabledIndex(start: number, step: 1 | -1): number {
		for (let offset = 0; offset < options.length; offset++) {
			const idx = (start + step * offset + options.length) % options.length;
			if (!options[idx]?.disabled) return idx;
		}
		return -1;
	}

	function select(index: number) {
		const option = options[index];
		if (!option || option.disabled) return;
		onchange(option.value);
		buttons[index]?.focus();
	}

	function handleKeydown(event: KeyboardEvent, index: number) {
		if (options.length === 0) return;
		const last = options.length - 1;
		const next =
			event.key === 'ArrowRight' || event.key === 'ArrowDown'
				? findEnabledIndex((index + 1) % options.length, 1)
				: event.key === 'ArrowLeft' || event.key === 'ArrowUp'
					? findEnabledIndex((index - 1 + options.length) % options.length, -1)
					: event.key === 'Home'
						? findEnabledIndex(0, 1)
						: event.key === 'End'
							? findEnabledIndex(last, -1)
							: -1;
		if (next < 0) return;
		event.preventDefault();
		select(next);
	}
</script>

<div
	{role}
	aria-label={label}
	class={cn(
		'items-center gap-0.5 rounded-lg border border-border bg-surface p-0.5',
		fullWidth ? 'grid w-full' : 'inline-flex max-w-full overflow-x-auto',
		className
	)}
	style:grid-template-columns={fullWidth ? `repeat(${Math.max(1, options.length)}, minmax(0, 1fr))` : undefined}
>
	{#each options as option, index (option.value)}
		{@const active = index === selectedIndex}
		{@const Icon = option.icon}
		<button
			bind:this={buttons[index]}
			type="button"
			id={isTabs && idPrefix ? `${idPrefix}-tab-${option.value}` : undefined}
			role={isTabs ? 'tab' : 'radio'}
			aria-checked={isTabs ? undefined : active}
			aria-selected={isTabs ? active : undefined}
			aria-controls={isTabs && idPrefix ? `${idPrefix}-panel-${option.value}` : undefined}
			disabled={option.disabled}
			tabindex={option.disabled ? -1 : active || (selectedIndex < 0 && index === firstEnabledIndex) ? 0 : -1}
			title={option.title}
			onclick={() => !option.disabled && onchange(option.value)}
			onkeydown={(event) => handleKeydown(event, index)}
			class={cn(
				'inline-flex min-h-8 sm:min-h-7 shrink-0 cursor-pointer items-center justify-center gap-1.5 rounded-md border px-2.5 py-1 text-xs transition-[background-color,border-color,color,transform] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring active:scale-[0.97] disabled:pointer-events-none disabled:opacity-50 motion-reduce:transition-none motion-reduce:active:scale-100',
				fullWidth ? 'whitespace-normal text-center leading-tight' : 'whitespace-nowrap',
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
