<script lang="ts" generics="T extends string">
	import { Select as BitsSelect } from 'bits-ui';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import X from '@lucide/svelte/icons/x';
	import type { SelectOption } from '$components/ui/Select.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		label: string;
		value: T;
		options: ReadonlyArray<SelectOption<T>>;
		onchange: (next: T) => void;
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
		value,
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

	const selectedOption = $derived(options.find((opt) => opt.value === value) ?? null);
	const items = $derived(
		options.map((opt) => ({
			value: opt.value,
			label: opt.label,
			disabled: opt.disabled
		}))
	);

	function handleOpenChange(nextOpen: boolean) {
		open = nextOpen;
		onOpenChange?.(nextOpen);
	}

	function handleValueChange(next: string) {
		onchange(next as T);
	}
</script>

<div
	data-testid={testid}
	class={cn(
		'inline-flex h-8 max-w-full items-center rounded-md border text-xs transition-colors',
		value
			? 'border-cyan/35 bg-cyan-soft/70'
			: 'border-border-strong bg-surface'
	)}
>
	<span
		class={cn(
			'shrink-0 select-none pl-2.5 pr-2 font-medium',
			value ? 'text-fg-secondary' : 'text-fg-muted'
		)}
	>
		{label}
	</span>
	<span aria-hidden="true" class={cn('h-3.5 w-px shrink-0', value ? 'bg-cyan/25' : 'bg-border')}></span>

	<BitsSelect.Root
		type="single"
		{open}
		onOpenChange={handleOpenChange}
		value={value || undefined}
		onValueChange={handleValueChange}
		{items}
		loop
	>
		<BitsSelect.Trigger
			aria-label={ariaLabel}
			class={cn(
				'inline-flex h-full min-w-0 max-w-[14rem] cursor-pointer items-center gap-1.5 rounded-[3px] px-2 text-left transition-colors focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
				value
					? 'font-semibold text-cyan-hi hover:bg-cyan/15'
					: 'font-medium text-fg-muted hover:bg-elevated',
				mono && 'font-mono tabular-nums'
			)}
		>
			<span class="truncate">
				{selectedOption?.label ?? placeholder}
			</span>
			<ChevronDown
				aria-hidden="true"
				class={cn(
					'h-3 w-3 shrink-0 transition-transform duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
					value ? 'text-cyan-hi/80' : 'text-fg-muted',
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
				class="miru-popover z-[60] min-w-[max(var(--bits-select-anchor-width),11.5rem)] max-w-[min(22rem,calc(100vw-1.5rem))] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none"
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
									'flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-xs text-fg-primary outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 data-[highlighted]:bg-elevated data-[selected]:font-medium data-[selected]:text-cyan-hi',
									mono && 'font-mono tabular-nums'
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
					{/if}
				</BitsSelect.Viewport>
			</BitsSelect.Content>
		</BitsSelect.Portal>
	</BitsSelect.Root>

	<span aria-hidden="true" class={cn('h-3.5 w-px shrink-0', value ? 'bg-cyan/25' : 'bg-border')}></span>
	<button
		type="button"
		onclick={onremove}
		aria-label={removeLabel}
		class={cn(
			'inline-flex h-full w-7 shrink-0 cursor-pointer items-center justify-center rounded-r-[5px] transition-colors focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
			value
				? 'text-cyan-hi/80 hover:bg-cyan/20 hover:text-cyan-hi'
				: 'text-fg-muted hover:bg-elevated hover:text-fg-primary'
		)}
	>
		<X class="h-3 w-3" aria-hidden="true" />
	</button>
</div>
