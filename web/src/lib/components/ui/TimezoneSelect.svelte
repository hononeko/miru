<script lang="ts">
	import { tick } from 'svelte';
	import { Combobox as BitsCombobox } from 'bits-ui';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Globe from '@lucide/svelte/icons/globe';
	import X from '@lucide/svelte/icons/x';
	import OverlayScrollbar from './OverlayScrollbar.svelte';
	import {
		buildTimeZoneCatalog,
		filterTimeZoneOptions,
		type TimeZoneOption
	} from '$lib/format/timezones';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { cn, shouldAutoFocusInput } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';

	type TimezoneSelectSize = 'sm' | 'md' | 'lg';
	type TimezoneSelectSurface = 'canvas' | 'surface';

	const AUTO_SENTINEL = '__miru_tz_auto__';

	const SIZE_CLASSES: Record<TimezoneSelectSize, string> = {
		sm: 'h-8 text-xs',
		md: 'h-9 text-sm',
		lg: 'h-10 text-sm'
	};

	const MOBILE_TOUCH_RESTORE_CLASSES: Record<TimezoneSelectSize, string> = {
		sm: 'h-auto min-h-11 text-base sm:h-8 sm:min-h-8 sm:text-xs',
		md: 'h-auto min-h-11 text-base sm:h-9 sm:min-h-9 sm:text-sm',
		lg: 'h-auto min-h-11 text-base sm:h-10 sm:min-h-10 sm:text-sm'
	};

	const ITEM_SIZE_CLASSES: Record<TimezoneSelectSize, string> = {
		sm: 'px-2.5 py-1.5 text-xs',
		md: 'px-2.5 py-2 text-sm',
		lg: 'px-2.5 py-2 text-sm'
	};

	const SURFACE_CLASSES: Record<TimezoneSelectSurface, string> = {
		canvas: 'bg-canvas',
		surface: 'bg-surface'
	};

	type Props = {
		/** Selected IANA timezone identifier, or `''` when `allowAuto` is enabled. */
		value: string;
		onchange?: (value: string) => void;
		id?: string;
		name?: string;
		disabled?: boolean;
		/** Include an `Auto (Browser)` option mapped to `''`. */
		allowAuto?: boolean;
		/** Optional custom label for the `Auto` option when `allowAuto` is true. */
		autoLabel?: string;
		/** Accessible label when not paired with a visible `<label for={id}>`. */
		ariaLabel?: string;
		/** Optional `aria-describedby` ID list for helper or validation text. */
		ariaDescribedby?: string;
		/** Mark the combobox input invalid (`aria-invalid="true"` + danger border). */
		invalid?: boolean;
		placeholder?: string;
		size?: TimezoneSelectSize;
		surface?: TimezoneSelectSurface;
		/** Stretch to fill container width (default true). */
		fullWidth?: boolean;
		/** Prefer opening upward on mobile viewports. */
		openUpOnMobile?: boolean;
		/** Explicit preferred opening side; overrides `openUpOnMobile`. */
		side?: 'top' | 'bottom';
		/** Raise mobile trigger and option height to 44px (`min-h-11`) for touch ergonomics. */
		mobileTouchTarget?: boolean;
		class?: string;
		contentClass?: string;
	};

	let {
		value = $bindable(),
		onchange,
		id,
		name,
		disabled = false,
		allowAuto = false,
		autoLabel,
		ariaLabel,
		ariaDescribedby,
		invalid = false,
		placeholder = 'Search city, region, or UTC offset…',
		size = 'md',
		surface = 'canvas',
		fullWidth = true,
		openUpOnMobile = false,
		side,
		mobileTouchTarget = false,
		class: className = '',
		contentClass = ''
	}: Props = $props();

	let open = $state(false);
	let isFiltering = $state(false);
	let searchQuery = $state('');
	let inputEl = $state<HTMLInputElement | null>(null);
	let viewportEl = $state<HTMLDivElement | null>(null);
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	function toInternal(v: string): string {
		return v === '' ? AUTO_SENTINEL : v;
	}

	function fromInternal(v: string): string {
		return v === AUTO_SENTINEL ? '' : v;
	}

	const catalog = $derived(
		buildTimeZoneCatalog({
			allowAuto,
			autoLabel,
			extraZones: value ? [value] : []
		})
	);

	const internalValue = $derived(toInternal(value));
	const selectedOption = $derived(catalog.byValue.get(value) ?? null);
	const committedLabel = $derived(selectedOption?.label ?? value);
	const inputValue = $derived(isFiltering ? searchQuery : committedLabel);
	const resolvedSide = $derived(side ?? (openUpOnMobile && isMobile.current ? 'top' : 'bottom'));

	const allBitsItems = $derived(
		catalog.flat.map((opt) => ({
			value: toInternal(opt.value),
			label: opt.label
		}))
	);

	const filteredOptions = $derived.by(() =>
		isFiltering ? filterTimeZoneOptions(catalog.flat, searchQuery) : catalog.flat
	);

	const showGrouped = $derived(!isFiltering || searchQuery.trim().length === 0);
	const showClearButton = $derived(open && isFiltering && searchQuery.length > 0 && !disabled);

	function handleValueChange(next: string) {
		if (!next) return;
		const mapped = fromInternal(next);
		value = mapped;
		isFiltering = false;
		searchQuery = '';
		onchange?.(mapped);
	}

	function handleOpenChange(next: boolean) {
		open = next;
		if (!next) {
			isFiltering = false;
			searchQuery = '';
			if (inputEl && inputEl.value !== committedLabel) {
				inputEl.value = committedLabel;
			}
		}
	}

	$effect(() => {
		const target = inputValue;
		if (inputEl && inputEl.value !== target) {
			inputEl.value = target;
		}
	});

	function handleInput(e: Event & { currentTarget: HTMLInputElement }) {
		searchQuery = e.currentTarget.value;
		isFiltering = true;
		if (!open && !disabled) {
			open = true;
		}
	}

	function handleInputClick(e: MouseEvent & { currentTarget: HTMLInputElement }) {
		if (disabled) return;
		if (!open) {
			isFiltering = false;
			searchQuery = '';
			open = true;
			if (shouldAutoFocusInput()) {
				const target = e.currentTarget;
				void tick().then(() => {
					if (document.activeElement === target) {
						target.select();
					}
				});
			}
		}
	}

	function clearFilter() {
		searchQuery = '';
		isFiltering = true;
		if (inputEl) {
			inputEl.value = '';
		}
		if (!open && !disabled) {
			open = true;
		}
		inputEl?.focus({ preventScroll: true });
	}
</script>

{#snippet optionRow(option: TimeZoneOption)}
	<BitsCombobox.Item
		value={toInternal(option.value)}
		label={option.label}
		class={cn(
			'flex w-full cursor-pointer select-none items-center justify-between gap-3 rounded-lg text-left text-fg-primary outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 data-[highlighted]:bg-elevated data-[selected]:font-medium data-[selected]:text-accent-hi',
			ITEM_SIZE_CLASSES[size],
			mobileTouchTarget && 'min-h-11 sm:min-h-0'
		)}
	>
		{#snippet children({ selected })}
			<span class={cn('min-w-0 truncate', !option.isAuto && 'font-mono')}>
				{option.primaryLabel}
			</span>
			<span class="flex shrink-0 items-center gap-1.5">
				{#if option.offset}
					<span
						class={cn(
							'font-mono text-xs tabular-nums',
							selected ? 'text-accent-hi' : 'text-fg-muted'
						)}
					>
						{option.offset}
					</span>
				{/if}
				{#if selected}
					<Check aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-accent-hi" />
				{/if}
			</span>
		{/snippet}
	</BitsCombobox.Item>
{/snippet}

<BitsCombobox.Root
	type="single"
	{open}
	onOpenChange={handleOpenChange}
	value={internalValue}
	onValueChange={handleValueChange}
	{inputValue}
	items={allBitsItems}
	allowDeselect={false}
	{name}
	{disabled}
	loop
>
	<div class={cn('relative flex items-center', fullWidth ? 'w-full' : 'inline-flex w-auto max-w-full min-w-0', className)}>
		<Globe
			aria-hidden="true"
			class="pointer-events-none absolute left-3 h-3.5 w-3.5 shrink-0 text-fg-muted"
		/>
		<BitsCombobox.Input
			bind:ref={inputEl}
			{id}
			{placeholder}
			aria-label={ariaLabel}
			aria-describedby={ariaDescribedby}
			aria-invalid={invalid ? 'true' : undefined}
			autocomplete="off"
			autocorrect="off"
			autocapitalize="none"
			spellcheck={false}
			oninput={handleInput}
			onclick={handleInputClick}
			class={cn(
				'w-full min-w-0 truncate rounded-lg border pl-8.5 text-fg-primary placeholder:font-sans placeholder:text-fg-muted transition-[border-color,background-color] duration-150 hover:border-border-strong focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
				!(!isFiltering && selectedOption?.isAuto) && 'font-mono',
				showClearButton
					? mobileTouchTarget
						? 'pr-22 sm:pr-16'
						: 'pr-16'
					: mobileTouchTarget
						? 'pr-11 sm:pr-9'
						: 'pr-9',
				invalid ? 'border-danger' : 'border-input-border',
				SIZE_CLASSES[size],
				mobileTouchTarget && MOBILE_TOUCH_RESTORE_CLASSES[size],
				SURFACE_CLASSES[surface]
			)}
		/>
		{#if showClearButton}
			<button
				type="button"
				aria-label="Clear search"
				tabindex={-1}
				onpointerdown={(e) => e.preventDefault()}
				onclick={clearFilter}
				class={cn(
					'absolute top-1/2 -translate-y-1/2 inline-flex cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring',
					mobileTouchTarget ? 'right-11 h-11 w-11 sm:right-8 sm:h-7 sm:w-7' : 'right-8 h-7 w-7'
				)}
			>
				<X aria-hidden="true" class="h-3.5 w-3.5" />
			</button>
		{/if}
		<BitsCombobox.Trigger
			aria-label="Toggle timezone list"
			tabindex={-1}
			class={cn(
				'absolute top-1/2 right-0 -translate-y-1/2 inline-flex cursor-pointer items-center justify-center rounded-r-lg text-fg-muted transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
				mobileTouchTarget ? 'h-11 w-11 sm:h-9 sm:w-9' : 'h-9 w-9'
			)}
		>
			<ChevronDown
				aria-hidden="true"
				class={cn(
					'h-4 w-4 shrink-0 transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
					size === 'sm' && 'h-3.5 w-3.5',
					open && 'rotate-180 text-fg-primary'
				)}
			/>
		</BitsCombobox.Trigger>
	</div>

	<BitsCombobox.Portal>
		<BitsCombobox.Content
			forceMount
			side={resolvedSide}
			align="start"
			sideOffset={6}
			collisionPadding={12}
			avoidCollisions
			aria-label={ariaLabel ?? 'Timezones'}
			class={cn(
				'miru-popover z-[60] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none min-w-[max(var(--bits-combobox-anchor-width),16rem)] max-w-[min(26rem,calc(100vw-1.5rem))]',
				contentClass
			)}
		>
			{#snippet child({ wrapperProps, props, open: isOpen })}
				{#if isOpen}
					<div {...wrapperProps}>
						<div {...props} data-miru-transition="js" in:popoverIn out:popoverOut>
							<div class="relative">
								<BitsCombobox.Viewport
									bind:ref={viewportEl}
									class="miru-overlay-scroll max-h-64 overflow-y-auto overscroll-contain pr-2.5"
								>
									{#if showGrouped}
										{#if catalog.suggested.length > 0}
											<BitsCombobox.Group>
												<BitsCombobox.GroupHeading
													class="px-2.5 pt-1.5 pb-1 font-heading text-[11px] font-semibold tracking-wider text-fg-muted uppercase"
												>
													Suggested
												</BitsCombobox.GroupHeading>
												{#each catalog.suggested as option (option.value)}
													{@render optionRow(option)}
												{/each}
											</BitsCombobox.Group>
											<BitsCombobox.Separator class="my-1 h-px bg-border" />
										{/if}
										<BitsCombobox.Group>
											<BitsCombobox.GroupHeading
												class="px-2.5 pt-1 pb-1 font-heading text-[11px] font-semibold tracking-wider text-fg-muted uppercase"
											>
												All timezones
											</BitsCombobox.GroupHeading>
											{#each catalog.all as option (option.value)}
												{@render optionRow(option)}
											{/each}
										</BitsCombobox.Group>
									{:else if filteredOptions.length === 0}
										<p role="status" aria-live="polite" class="px-2.5 py-4 text-center text-xs text-fg-muted">
											No matching timezones for “{searchQuery.trim()}”.
										</p>
									{:else}
										{#each filteredOptions as option (option.value)}
											{@render optionRow(option)}
										{/each}
									{/if}
								</BitsCombobox.Viewport>
								<OverlayScrollbar target={viewportEl} alwaysVisible />
							</div>
						</div>
					</div>
				{/if}
			{/snippet}
		</BitsCombobox.Content>
	</BitsCombobox.Portal>
</BitsCombobox.Root>
