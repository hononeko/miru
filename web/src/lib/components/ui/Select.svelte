<script lang="ts" module>
	export type SelectOption<V extends string = string> = {
		value: V;
		label: string;
		disabled?: boolean;
	};
</script>

<script lang="ts" generics="T extends string">
	import { tick, type Component } from 'svelte';
	import { Select as BitsSelect } from 'bits-ui';
	import OverlayScrollbar from './OverlayScrollbar.svelte';
	import Popover from './Popover.svelte';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Search from '@lucide/svelte/icons/search';
	import X from '@lucide/svelte/icons/x';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { cn, shouldAutoFocusInput } from '$lib/utils';

	type SelectSize = 'sm' | 'md' | 'lg';
	type SelectSurface = 'canvas' | 'surface';

	const EMPTY_SENTINEL = '__miru_select_empty__';

	const SIZE_CLASSES: Record<SelectSize, string> = {
		sm: 'h-8 px-2.5 text-xs',
		md: 'h-9 px-3 text-sm font-medium',
		lg: 'h-10 px-3 py-2 text-sm'
	};

	const MOBILE_TOUCH_RESTORE_CLASSES: Record<SelectSize, string> = {
		sm: 'h-auto min-h-11 sm:h-8 sm:min-h-8',
		md: 'h-auto min-h-11 sm:h-9 sm:min-h-9',
		lg: 'h-auto min-h-11 sm:h-10 sm:min-h-10'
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
		/** Optional `aria-describedby` ID list for helper or validation text */
		ariaDescribedby?: string;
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
		/** Render a filterable popover listbox for large option sets (e.g. IANA timezones). */
		searchable?: boolean;
		/** Placeholder & aria-label for the search input when `searchable` is true. */
		searchPlaceholder?: string;
		/** Raise mobile trigger and dropdown option height to 44px (min-h-11) for touch ergonomics while keeping compact desktop height. */
		mobileTouchTarget?: boolean;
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
		ariaDescribedby,
		size = 'lg',
		surface = 'canvas',
		fullWidth = true,
		mono = false,
		openUpOnMobile = false,
		side,
		icon: Icon,
		displayLabel,
		hideChevron = false,
		searchable = false,
		searchPlaceholder = 'Search options…',
		mobileTouchTarget = false,
		class: className = '',
		contentClass = ''
	}: Props = $props();

	const listboxId = $derived(`${id ?? 'miru-select'}-listbox`);
	let open = $state(false);
	let searchQuery = $state('');
	let activeIndex = $state(0);
	let searchInputEl: HTMLInputElement | undefined = $state();
	let triggerEl: HTMLButtonElement | null = $state(null);
	let listboxEl: HTMLDivElement | undefined = $state();
	let popoverContentEl: HTMLDivElement | null = $state(null);
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	function optionId(idx: number): string {
		return `${listboxId}-opt-${idx}`;
	}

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

	const filteredOptions = $derived.by(() => {
		const q = searchQuery.trim().toLowerCase();
		if (!q) return options;
		return options.filter(
			(opt) => opt.label.toLowerCase().includes(q) || opt.value.toLowerCase().includes(q)
		);
	});

	const activeOptionId = $derived(
		activeIndex >= 0 && activeIndex < filteredOptions.length ? optionId(activeIndex) : undefined
	);

	const visibleTriggerLabel = $derived(displayLabel ?? selectedOption?.label ?? placeholder);
	const searchableAriaLabel = $derived(
		ariaLabel && visibleTriggerLabel ? `${ariaLabel}: ${visibleTriggerLabel}` : ariaLabel
	);

	$effect(() => {
		if (!searchable || !open) return;
		const count = filteredOptions.length;
		if (count === 0) {
			activeIndex = -1;
		} else if (activeIndex < 0 || activeIndex >= count) {
			activeIndex = 0;
		}
	});

	let viewportEl = $state<HTMLDivElement | null>(null);

	function handleValueChange(next: string) {
		const mapped = fromInternal(next);
		value = mapped;
		onchange?.(mapped);
	}

	async function handleSearchableOpenChange(next: boolean) {
		open = next;
		if (next) {
			searchQuery = '';
			const selectedIdx = options.findIndex((opt) => opt.value === value && !opt.disabled);
			activeIndex = selectedIdx >= 0 ? selectedIdx : 0;
			await tick();
			if (shouldAutoFocusInput()) {
				searchInputEl?.focus({ preventScroll: true });
			} else {
				popoverContentEl?.focus({ preventScroll: true });
			}
		}
	}

	function selectSearchableOption(option: SelectOption<T>) {
		if (option.disabled) return;
		value = option.value;
		onchange?.(option.value);
		open = false;
		searchQuery = '';
		void tick().then(() => triggerEl?.focus({ preventScroll: true }));
	}

	function moveActiveIndex(delta: number) {
		const list = filteredOptions;
		if (list.length === 0) return;
		let idx = activeIndex < 0 ? 0 : activeIndex;
		for (let step = 0; step < list.length; step++) {
			idx = (idx + delta + list.length) % list.length;
			if (!list[idx].disabled) {
				activeIndex = idx;
				listboxEl?.children[idx]?.scrollIntoView?.({ block: 'nearest' });
				return;
			}
		}
	}

	function handleSearchKeydown(e: KeyboardEvent) {
		if (e.key === 'ArrowDown') {
			e.preventDefault();
			moveActiveIndex(1);
		} else if (e.key === 'ArrowUp') {
			e.preventDefault();
			moveActiveIndex(-1);
		} else if (e.key === 'Enter') {
			const candidate = filteredOptions[activeIndex];
			if (candidate && !candidate.disabled) {
				e.preventDefault();
				selectSearchableOption(candidate);
			}
		}
	}
</script>

{#if searchable}
	<Popover
		{open}
		onOpenChange={(next) => void handleSearchableOpenChange(next)}
		triggerDisabled={disabled}
		bind:contentRef={popoverContentEl}
		side={resolvedSide}
		align="start"
		sideOffset={6}
		showArrow={false}
		onOpenAutoFocus={(e) => {
			e.preventDefault();
			if (shouldAutoFocusInput()) {
				searchInputEl?.focus({ preventScroll: true });
			} else {
				popoverContentEl?.focus({ preventScroll: true });
			}
		}}
		onkeydown={handleSearchKeydown}
		class={cn(
			'z-[60] overflow-hidden p-1',
			fullWidth
				? 'w-[var(--bits-popover-anchor-width)]'
				: 'min-w-[max(var(--bits-popover-anchor-width),14rem)] max-w-[min(26rem,calc(100vw-1.5rem))]',
			contentClass
		)}
	>
		{#snippet trigger({ props })}
			<button
				{...props}
				bind:this={triggerEl}
				type="button"
				{id}
				{disabled}
				aria-label={searchableAriaLabel}
				aria-describedby={ariaDescribedby}
				aria-haspopup="dialog"
				aria-expanded={open}
				class={cn(
					'group inline-flex cursor-pointer items-center justify-between gap-2 rounded-lg border border-input-border text-left text-fg-primary transition-[border-color,background-color] duration-150 hover:border-border-strong focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
					fullWidth ? 'flex w-full' : 'inline-flex w-auto max-w-full min-w-0',
					SIZE_CLASSES[size],
					mobileTouchTarget && MOBILE_TOUCH_RESTORE_CLASSES[size],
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
			</button>
		{/snippet}
				<div class="relative mb-1 border-b border-border px-1 pb-1.5 pt-0.5">
					<Search
						aria-hidden="true"
						class="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
					/>
					<input
						bind:this={searchInputEl}
						type="search"
						role="combobox"
						aria-expanded="true"
						aria-controls={listboxId}
						aria-autocomplete="list"
						aria-activedescendant={activeOptionId}
						bind:value={searchQuery}
						placeholder={searchPlaceholder}
						aria-label={searchPlaceholder}
						class="h-9 w-full rounded-lg border border-input-border bg-canvas pr-9 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
					/>
					{#if searchQuery}
						<button
							type="button"
							aria-label="Clear search"
							onclick={() => {
								searchQuery = '';
								searchInputEl?.focus({ preventScroll: true });
							}}
							class="absolute top-1/2 right-1.5 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" aria-hidden="true" />
						</button>
					{/if}
				</div>

				<div class="relative">
					<div
						bind:this={listboxEl}
						id={listboxId}
						role="listbox"
						aria-label={ariaLabel ?? placeholder}
						class="miru-overlay-scroll max-h-60 overflow-y-auto overscroll-contain"
					>
						{#if filteredOptions.length === 0}
							<p role="status" aria-live="polite" class="px-2.5 py-4 text-center text-xs text-fg-muted">
								No matching options.
							</p>
						{:else}
							{#each filteredOptions as option, idx (option.value)}
								{@const selected = option.value === value}
								<button
									id={optionId(idx)}
									type="button"
									role="option"
									aria-selected={selected}
									disabled={option.disabled}
									onmouseenter={() => (activeIndex = idx)}
									onclick={() => selectSearchableOption(option)}
									class={cn(
										'flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg text-left text-fg-primary outline-none transition-colors disabled:cursor-not-allowed disabled:opacity-50',
										ITEM_SIZE_CLASSES[size],
										mobileTouchTarget && 'min-h-11 sm:min-h-0',
										mono && 'font-mono',
										idx === activeIndex && 'bg-elevated',
										selected && 'font-medium text-accent-hi'
									)}
								>
									<span class="truncate">{option.label}</span>
									{#if selected}
										<Check aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-accent-hi" />
									{/if}
								</button>
							{/each}
						{/if}
					</div>
					<OverlayScrollbar target={listboxEl} alwaysVisible />
				</div>
	</Popover>
{:else}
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
		aria-describedby={ariaDescribedby}
		class={cn(
			'group inline-flex cursor-pointer items-center justify-between gap-2 rounded-lg border border-input-border text-left text-fg-primary transition-[border-color,background-color] duration-150 hover:border-border-strong focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
			fullWidth ? 'flex w-full' : 'inline-flex w-auto max-w-full min-w-0',
			SIZE_CLASSES[size],
			mobileTouchTarget && MOBILE_TOUCH_RESTORE_CLASSES[size],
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
			forceMount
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
			{#snippet child({ wrapperProps, props, open: isOpen })}
				{#if isOpen}
					<div {...wrapperProps}>
						<div {...props} data-miru-transition="js" in:popoverIn out:popoverOut>
							<div class="relative">
								<BitsSelect.Viewport
									bind:ref={viewportEl}
									class="miru-overlay-scroll max-h-60 overflow-y-auto overscroll-contain"
								>
									{#each options as option (option.value)}
										<BitsSelect.Item
											value={toInternal(option.value)}
											label={option.label}
											disabled={option.disabled}
											class={cn(
												'flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg text-fg-primary outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 data-[highlighted]:bg-elevated data-[selected]:font-medium data-[selected]:text-accent-hi',
												ITEM_SIZE_CLASSES[size],
												mobileTouchTarget && 'min-h-11 sm:min-h-0',
												mono && 'font-mono'
											)}
										>
											{#snippet children({ selected })}
												<span class="truncate">{option.label}</span>
												{#if selected}
													<Check aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-accent-hi" />
												{/if}
											{/snippet}
										</BitsSelect.Item>
									{/each}
								</BitsSelect.Viewport>
								<OverlayScrollbar target={viewportEl} alwaysVisible />
							</div>
						</div>
					</div>
				{/if}
			{/snippet}
		</BitsSelect.Content>
	</BitsSelect.Portal>
</BitsSelect.Root>
{/if}
