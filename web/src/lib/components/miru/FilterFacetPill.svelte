<script lang="ts" generics="T extends string">
	import { tick } from 'svelte';
	import { Popover, Select as BitsSelect } from 'bits-ui';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Search from '@lucide/svelte/icons/search';
	import X from '@lucide/svelte/icons/x';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import type { SelectOption } from '$components/ui/Select.svelte';
	import { cn, shouldAutoFocusInput } from '$lib/utils';

	const SEARCHABLE_THRESHOLD = 8;

	type Props = {
		label: string;
		values: ReadonlyArray<T>;
		options: ReadonlyArray<SelectOption<T>>;
		onchange: (next: T[]) => void;
		onremove: () => void;
		ariaLabel: string;
		removeLabel: string;
		placeholder?: string;
		emptyMessage?: string;
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		mono?: boolean;
		testid?: string;
	};

	let {
		label,
		values,
		options,
		onchange,
		onremove,
		ariaLabel,
		removeLabel,
		placeholder = 'Select…',
		emptyMessage = 'No options available',
		open = $bindable(false),
		onOpenChange,
		mono = false,
		testid
	}: Props = $props();

	let searchQuery = $state('');
	let activeIndex = $state(0);
	let searchInputEl: HTMLInputElement | undefined = $state();
	let triggerEl: HTMLButtonElement | null = $state(null);
	let listboxEl: HTMLDivElement | undefined = $state();
	let popoverContentEl: HTMLDivElement | null = $state(null);
	let suppressClickForValue: string | null = null;

	const hasSelection = $derived(values.length > 0);
	const isSearchable = $derived(options.length > SEARCHABLE_THRESHOLD);
	const selectedSet = $derived(new Set<string>(values));

	const selectedLabels = $derived.by(() => {
		if (values.length === 0) return [] as string[];
		const labelByValue = new Map<string, string>();
		for (const opt of options) {
			labelByValue.set(opt.value, opt.label);
		}
		return values.map((val) => labelByValue.get(val) ?? val);
	});

	const items = $derived(
		options.map((opt) => ({
			value: opt.value,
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

	$effect(() => {
		if (!isSearchable || !open) return;
		const count = filteredOptions.length;
		if (count === 0) {
			activeIndex = -1;
		} else if (activeIndex < 0 || activeIndex >= count) {
			activeIndex = 0;
		}
	});

	function handleOpenChange(nextOpen: boolean) {
		open = nextOpen;
		onOpenChange?.(nextOpen);
		if (isSearchable) {
			if (nextOpen) {
				searchQuery = '';
				activeIndex = 0;
				void tick().then(() => {
					if (shouldAutoFocusInput()) {
						searchInputEl?.focus();
					} else {
						popoverContentEl?.focus();
					}
				});
			} else {
				searchQuery = '';
			}
		}
	}

	function handleValueChange(next: string[]) {
		onchange(next as T[]);
	}

	function toggleSearchableOption(option: SelectOption<T>) {
		if (option.disabled) return;
		const next = selectedSet.has(option.value)
			? values.filter((v) => v !== option.value)
			: [...values, option.value];
		onchange(next);
	}

	function handleOptionPointerUp(e: PointerEvent, option: SelectOption<T>) {
		if (e.button !== 0 || option.disabled) return;
		suppressClickForValue = option.value;
		queueMicrotask(() => {
			if (suppressClickForValue === option.value) {
				suppressClickForValue = null;
			}
		});
		toggleSearchableOption(option);
	}

	function handleOptionClick(option: SelectOption<T>) {
		if (suppressClickForValue === option.value) {
			suppressClickForValue = null;
			return;
		}
		toggleSearchableOption(option);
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
				toggleSearchableOption(candidate);
			}
		}
	}
</script>

<div
	data-testid={testid}
	class={cn(
		'inline-flex h-11 max-w-full items-center rounded-md border text-xs transition-colors sm:h-8',
		hasSelection
			? 'border-accent/35 bg-accent-soft/70'
			: 'border-border-strong bg-surface'
	)}
>
	<span
		class={cn(
			'shrink-0 select-none pl-2.5 pr-2 font-medium',
			hasSelection ? 'text-fg-secondary' : 'text-fg-muted'
		)}
	>
		{label}
	</span>
	<span aria-hidden="true" class={cn('h-4 w-px shrink-0 sm:h-3.5', hasSelection ? 'bg-accent/25' : 'bg-border')}></span>

	{#if isSearchable}
		<Popover.Root {open} onOpenChange={handleOpenChange}>
			<Popover.Trigger>
				{#snippet child({ props })}
					<button
						{...props}
						bind:this={triggerEl}
						type="button"
						aria-label={ariaLabel}
						aria-haspopup="listbox"
						aria-expanded={open}
						title={selectedLabels.length > 1 ? selectedLabels.join(', ') : undefined}
						class={cn(
							'inline-flex h-full min-w-0 max-w-[16rem] cursor-pointer items-center gap-1.5 rounded-[3px] px-2.5 text-left transition-colors focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:px-2',
							hasSelection
								? 'font-semibold text-accent-hi hover:bg-accent/15'
								: 'font-medium text-fg-muted hover:bg-elevated',
							mono && 'font-mono tabular-nums'
						)}
					>
						<span class="truncate">
							{selectedLabels[0] ?? placeholder}
						</span>
						{#if selectedLabels.length > 1}
							<span
								class="inline-flex h-5 shrink-0 items-center rounded bg-accent/20 px-1 font-mono text-xs font-semibold leading-none text-accent-hi tabular-nums"
							>
								+{selectedLabels.length - 1}
							</span>
						{/if}
						<ChevronDown
							aria-hidden="true"
							class={cn(
								'h-3 w-3 shrink-0 transition-transform duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								hasSelection ? 'text-accent-hi/80' : 'text-fg-muted',
								open && 'rotate-180'
							)}
						/>
					</button>
				{/snippet}
			</Popover.Trigger>

			<Popover.Portal>
				<Popover.Content
					bind:ref={popoverContentEl}
					side="bottom"
					align="start"
					sideOffset={6}
					collisionPadding={12}
					avoidCollisions
					aria-label={ariaLabel}
					onOpenAutoFocus={(e) => {
						e.preventDefault();
						if (shouldAutoFocusInput()) {
							searchInputEl?.focus();
						} else {
							popoverContentEl?.focus();
						}
					}}
					onCloseAutoFocus={(e) => {
						e.preventDefault();
						triggerEl?.focus();
					}}
					onkeydown={handleSearchKeydown}
					class="miru-popover z-[60] min-w-[max(var(--bits-popover-anchor-width),14rem)] max-w-[min(22rem,calc(100vw-1.5rem))] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none"
				>
					<div class="relative mb-1 border-b border-border px-1 pt-0.5 pb-1.5">
						<Search
							aria-hidden="true"
							class="pointer-events-none absolute top-1/2 left-3 h-3.5 w-3.5 -translate-y-1/2 text-fg-muted"
						/>
						<input
							bind:this={searchInputEl}
							type="search"
							bind:value={searchQuery}
							placeholder={`Search ${label.toLowerCase()}…`}
							aria-label={`Search ${label.toLowerCase()}`}
							data-testid={testid ? `${testid}-search` : 'facet-option-search'}
							class="h-8 w-full rounded-lg border border-input-border bg-canvas pr-8 pl-8 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-search-cancel-button]:hidden"
						/>
						{#if searchQuery}
							<button
								type="button"
								aria-label={`Clear ${label.toLowerCase()} search`}
								onclick={() => {
									searchQuery = '';
									searchInputEl?.focus();
								}}
								class="absolute top-1/2 right-1.5 inline-flex h-6 w-6 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							>
								<X class="h-3 w-3" aria-hidden="true" />
							</button>
						{/if}
					</div>

					<div
						bind:this={listboxEl}
						role="listbox"
						aria-multiselectable="true"
						aria-label={ariaLabel}
						class="max-h-60 overflow-y-auto"
					>
						{#if options.length === 0}
							<p class="px-2.5 py-2 text-xs text-fg-muted">{emptyMessage}</p>
						{:else if filteredOptions.length === 0}
							<p role="status" aria-live="polite" class="px-2.5 py-3 text-center text-xs text-fg-muted">
								No matching {label.toLowerCase()}
							</p>
						{:else}
							{#each filteredOptions as option, idx (option.value)}
								{@const selected = selectedSet.has(option.value)}
								<button
									type="button"
									role="option"
									aria-selected={selected}
									disabled={option.disabled}
									onmouseenter={() => (activeIndex = idx)}
									onpointerup={(e) => handleOptionPointerUp(e, option)}
									onclick={() => handleOptionClick(option)}
									class={cn(
										'flex w-full cursor-pointer select-none items-center gap-2.5 rounded-lg px-2.5 py-2 text-left text-xs text-fg-primary outline-none transition-colors disabled:cursor-not-allowed disabled:opacity-50',
										idx === activeIndex && 'bg-elevated',
										selected && 'font-medium text-accent-hi',
										mono && 'font-mono tabular-nums'
									)}
								>
									<Checkbox decorative checked={selected} disabled={option.disabled} size="sm" />
									<span class="truncate">{option.label}</span>
								</button>
							{/each}
						{/if}
					</div>
				</Popover.Content>
			</Popover.Portal>
		</Popover.Root>
	{:else}
		<BitsSelect.Root
			type="multiple"
			{open}
			onOpenChange={handleOpenChange}
			value={[...values]}
			onValueChange={handleValueChange}
			{items}
			loop
		>
			<BitsSelect.Trigger
				aria-label={ariaLabel}
				title={selectedLabels.length > 1 ? selectedLabels.join(', ') : undefined}
				class={cn(
					'inline-flex h-full min-w-0 max-w-[16rem] cursor-pointer items-center gap-1.5 rounded-[3px] px-2.5 text-left transition-colors focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:px-2',
					hasSelection
						? 'font-semibold text-accent-hi hover:bg-accent/15'
						: 'font-medium text-fg-muted hover:bg-elevated',
					mono && 'font-mono tabular-nums'
				)}
			>
				<span class="truncate">
					{selectedLabels[0] ?? placeholder}
				</span>
				{#if selectedLabels.length > 1}
					<span
						class="inline-flex h-5 shrink-0 items-center rounded bg-accent/20 px-1 font-mono text-xs font-semibold leading-none text-accent-hi tabular-nums"
					>
						+{selectedLabels.length - 1}
					</span>
				{/if}
				<ChevronDown
					aria-hidden="true"
					class={cn(
						'h-3 w-3 shrink-0 transition-transform duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						hasSelection ? 'text-accent-hi/80' : 'text-fg-muted',
						open && 'rotate-180'
					)}
				/>
			</BitsSelect.Trigger>

			<BitsSelect.Portal>
				<BitsSelect.Content
					side="bottom"
					align="start"
					sideOffset={6}
					collisionPadding={12}
					avoidCollisions
					class="miru-popover z-[60] min-w-[max(var(--bits-select-anchor-width),12.5rem)] max-w-[min(22rem,calc(100vw-1.5rem))] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none"
				>
					<BitsSelect.Viewport class="max-h-60 overflow-y-auto">
						{#if options.length === 0}
							<p class="px-2.5 py-2 text-xs text-fg-muted">{emptyMessage}</p>
						{:else}
							{#each options as option (option.value)}
								<BitsSelect.Item
									value={option.value}
									label={option.label}
									disabled={option.disabled}
									class={cn(
										'flex w-full cursor-pointer select-none items-center gap-2.5 rounded-lg px-2.5 py-2 text-xs text-fg-primary outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 data-[highlighted]:bg-elevated data-[selected]:font-medium data-[selected]:text-accent-hi',
										mono && 'font-mono tabular-nums'
									)}
								>
									{#snippet children({ selected })}
										<Checkbox decorative checked={selected} disabled={option.disabled} size="sm" />
										<span class="truncate">{option.label}</span>
									{/snippet}
								</BitsSelect.Item>
							{/each}
						{/if}
					</BitsSelect.Viewport>
				</BitsSelect.Content>
			</BitsSelect.Portal>
		</BitsSelect.Root>
	{/if}

	<span aria-hidden="true" class={cn('h-4 w-px shrink-0 sm:h-3.5', hasSelection ? 'bg-accent/25' : 'bg-border')}></span>
	<button
		type="button"
		onclick={onremove}
		aria-label={removeLabel}
		class={cn(
			'inline-flex h-full w-11 shrink-0 cursor-pointer items-center justify-center rounded-r-[5px] transition-colors focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring sm:w-7',
			hasSelection
				? 'text-accent-hi/80 hover:bg-accent/20 hover:text-accent-hi'
				: 'text-fg-muted hover:bg-elevated hover:text-fg-primary'
		)}
	>
		<X class="h-3.5 w-3.5 sm:h-3 sm:w-3" aria-hidden="true" />
	</button>
</div>
