<script lang="ts">
	import type { HTMLInputAttributes } from 'svelte/elements';
	import { cn } from '$lib/utils';

	type CheckboxSize = 'sm' | 'md' | 'lg';
	type CheckboxTone = 'default' | 'danger';

	const BOX_SIZE_CLASSES: Record<CheckboxSize, string> = {
		sm: 'h-3.5 w-3.5 rounded-[4px]',
		md: 'h-4 w-4 rounded-[5px]',
		lg: 'h-5 w-5 rounded-md'
	};

	const ICON_SIZE_CLASSES: Record<CheckboxSize, string> = {
		sm: 'h-2.5 w-2.5',
		md: 'h-3 w-3',
		lg: 'h-3.5 w-3.5'
	};

	type Props = Omit<HTMLInputAttributes, 'type' | 'size' | 'checked' | 'class'> & {
		checked?: boolean;
		indeterminate?: boolean;
		onCheckedChange?: (checked: boolean) => void;
		/**
		 * Render as an `aria-hidden` visual indicator inside an outer control
		 * (e.g. `<button role="checkbox">` or a multi-select `BitsSelect.Item`)
		 * that already owns keyboard/ARIA semantics.
		 */
		decorative?: boolean;
		/** Compact (`sm`, 14×14px) for menus, standard (`md`, 16×16px) for forms, or roomy (`lg`, 20×20px) for list rows */
		size?: CheckboxSize;
		/** Color tone when checked (`danger` for destructive confirmations) */
		tone?: CheckboxTone;
		ref?: HTMLInputElement | null;
		class?: string;
	};

	let {
		checked = $bindable(false),
		indeterminate = false,
		onCheckedChange,
		onchange,
		decorative = false,
		size = 'md',
		tone = 'default',
		disabled = false,
		ref = $bindable(null),
		class: className = '',
		...rest
	}: Props = $props();

	const visualState = $derived(indeterminate ? 'indeterminate' : checked ? 'checked' : 'unchecked');
	const showMark = $derived(checked || indeterminate);

	$effect(() => {
		if (ref) {
			ref.indeterminate = indeterminate;
		}
	});

	function handleChange(e: Event & { currentTarget: HTMLInputElement }) {
		const next = e.currentTarget.checked;
		checked = next;
		onCheckedChange?.(next);
		onchange?.(e);
	}
</script>

<span
	aria-hidden={decorative ? 'true' : undefined}
	data-disabled={disabled ? 'true' : undefined}
	class={cn(
		'miru-checkbox relative inline-flex shrink-0 items-center justify-center align-middle select-none',
		BOX_SIZE_CLASSES[size],
		!decorative && disabled && 'opacity-50',
		className
	)}
>
	{#if decorative}
		<span
			data-state={visualState}
			data-tone={tone}
			data-disabled={disabled ? 'true' : undefined}
			class={cn('miru-checkbox-box block h-full w-full border', BOX_SIZE_CLASSES[size])}
		></span>
	{:else}
		<input
			bind:this={ref}
			type="checkbox"
			{checked}
			{disabled}
			onchange={handleChange}
			data-state={visualState}
			data-tone={tone}
			class={cn(
				'miru-checkbox-box m-0 block h-full w-full appearance-none border cursor-pointer focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed [-webkit-tap-highlight-color:transparent]',
				BOX_SIZE_CLASSES[size]
			)}
			{...rest}
		/>
	{/if}

	<svg
		aria-hidden="true"
		viewBox="0 0 16 16"
		fill="none"
		data-visible={showMark ? 'true' : 'false'}
		class={cn(
			'miru-checkbox-mark pointer-events-none absolute',
			ICON_SIZE_CLASSES[size],
			tone === 'danger' ? 'text-danger-fg' : 'text-switch-knob-on'
		)}
	>
		{#if indeterminate}
			<path
				d="M3.5 8h9"
				stroke="currentColor"
				stroke-width={size === 'sm' ? '2.8' : '2.4'}
				stroke-linecap="round"
				class="miru-checkbox-path"
			/>
		{:else}
			<path
				d="M3.25 8.5 6.5 11.75 12.75 4.75"
				stroke="currentColor"
				stroke-width={size === 'sm' ? '2.8' : '2.4'}
				stroke-linecap="round"
				stroke-linejoin="round"
				class="miru-checkbox-path"
			/>
		{/if}
	</svg>
</span>
