<script lang="ts" module>
	export type SelectOption<V extends string = string> = {
		value: V;
		label: string;
		disabled?: boolean;
	};
</script>

<script lang="ts" generics="T extends string">
	import type { Component } from 'svelte';
	import { Select as BitsSelect } from 'bits-ui';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { cn } from '$lib/utils';

	type SelectSize = 'sm' | 'md' | 'lg';
	type SelectSurface = 'canvas' | 'surface';

	const EMPTY_SENTINEL = '__miru_select_empty__';

	const SIZE_CLASSES: Record<SelectSize, string> = {
		sm: 'h-8 px-2.5 text-xs',
		md: 'h-9 px-3 text-sm font-medium',
		lg: 'h-10 px-3 py-2 text-sm'
	};

	const ITEM_SIZE_CLASSES: Record<SelectSize, string> = {
		sm: 'px-2.5 py-1.5 text-xs',
		md: 'px-2.5 py-2 text-sm',
		lg: 'px-2.5 py-2 text-sm'
	};

	const SURFACE_CLASSES: Record<SelectSurface, string> = {
		canvas: 'bg-canvas',
		surface: 'bg-surface'
	};

	type Props = {
		options: ReadonlyArray<SelectOption<T>>;
		value: T;
		onchange?: (value: T) => void;
		id?: string;
		name?: string;
		placeholder?: string;
		disabled?: boolean;
		/** Accessible label when not paired with a visible `<label for={id}>` */
		ariaLabel?: string;
		size?: SelectSize;
		surface?: SelectSurface;
		/** Stretch to fill container width (default true). Set false for compact inline filter bars. */
		fullWidth?: boolean;
		/** Use monospace font for trigger and options (e.g. IANA timezone names). */
		mono?: boolean;
		/** Prefer opening upward on mobile viewports (useful inside bottom-sheet modals). */
		openUpOnMobile?: boolean;
		/** Explicit preferred opening side; overrides `openUpOnMobile`. */
		side?: 'top' | 'bottom';
		/** Optional leading icon rendered inside the trigger button. */
		icon?: Component<{ class?: string }>;
		/** Optional compact trigger label override while keeping full option labels in the menu. */
		displayLabel?: string;
		/** Hide the trailing chevron icon (useful for tight icon-led mobile toolbars). */
		hideChevron?: boolean;
		class?: string;
		contentClass?: string;
	};

	let {
		options,
		value = $bindable(),
		onchange,
		id,
		name,
		placeholder = 'Select an option',
		disabled = false,
		ariaLabel,
		size = 'lg',
		surface = 'canvas',
		fullWidth = true,
		mono = false,
		openUpOnMobile = false,
		side,
		icon: Icon,
		displayLabel,
		hideChevron = false,
		class: className = '',
		contentClass = ''
	}: Props = $props();

	let open = $state(false);
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	function toInternal(v: string): string {
		return v === '' ? EMPTY_SENTINEL : v;
	}

	function fromInternal(v: string): T {
		return (v === EMPTY_SENTINEL ? '' : v) as T;
	}

	const internalValue = $derived(toInternal(value));
	const selectedOption = $derived(options.find((opt) => opt.value === value) ?? null);
	const resolvedSide = $derived(side ?? (openUpOnMobile && isMobile.current ? 'top' : 'bottom'));
	const items = $derived(
		options.map((opt) => ({
			value: toInternal(opt.value),
			label: opt.label,
			disabled: opt.disabled
		}))
	);

	function handleValueChange(next: string) {
		const mapped = fromInternal(next);
		value = mapped;
		onchange?.(mapped);
	}
</script>

<BitsSelect.Root
	type="single"
	bind:open
	value={internalValue}
	onValueChange={handleValueChange}
	{items}
	{name}
	{disabled}
	loop
>
	<BitsSelect.Trigger
		{id}
		aria-label={ariaLabel}
		class={cn(
			'group inline-flex cursor-pointer items-center justify-between gap-2 rounded-lg border border-input-border text-left text-fg-primary transition-[border-color,background-color] duration-150 hover:border-border-strong focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
			fullWidth ? 'flex w-full' : 'inline-flex w-auto',
			SIZE_CLASSES[size],
			SURFACE_CLASSES[surface],
			mono && 'font-mono',
			className
		)}
	>
		<span class={cn('inline-flex min-w-0 items-center gap-1.5', !selectedOption && 'text-fg-muted')}>
			{#if Icon}
				<span aria-hidden="true" class="inline-flex shrink-0 text-fg-muted">
					<Icon class="h-3.5 w-3.5" />
				</span>
			{/if}
			<span class="truncate">{displayLabel ?? selectedOption?.label ?? placeholder}</span>
		</span>
		{#if !hideChevron}
			<ChevronDown
				aria-hidden="true"
				class={cn(
					'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
					size === 'sm' && 'h-3.5 w-3.5',
					open && 'rotate-180 text-fg-primary'
				)}
			/>
		{/if}
	</BitsSelect.Trigger>

	<BitsSelect.Portal>
		<BitsSelect.Content
			side={resolvedSide}
			align="start"
			sideOffset={6}
			collisionPadding={12}
			avoidCollisions
			class={cn(
				'miru-popover z-[60] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none',
				fullWidth
					? 'w-[var(--bits-select-anchor-width)]'
					: 'min-w-[max(var(--bits-select-anchor-width),11rem)] max-w-[min(22rem,calc(100vw-1.5rem))]',
				contentClass
			)}
		>
			<BitsSelect.Viewport class="max-h-60 overflow-y-auto">
				{#each options as option (option.value)}
					<BitsSelect.Item
						value={toInternal(option.value)}
						label={option.label}
						disabled={option.disabled}
						class={cn(
							'flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg text-fg-primary outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 data-[highlighted]:bg-elevated data-[selected]:font-medium data-[selected]:text-cyan-hi',
							ITEM_SIZE_CLASSES[size],
							mono && 'font-mono'
						)}
					>
						{#snippet children({ selected })}
							<span class="truncate">{option.label}</span>
							{#if selected}
								<Check aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-cyan-hi" />
							{/if}
						{/snippet}
					</BitsSelect.Item>
				{/each}
			</BitsSelect.Viewport>
		</BitsSelect.Content>
	</BitsSelect.Portal>
</BitsSelect.Root>
