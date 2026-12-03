<script lang="ts" module>
	export type SelectOption<V extends string = string> = {
		value: V;
		label: string;
		disabled?: boolean;
	};
</script>

<script lang="ts" generics="T extends string">
	import { Select as BitsSelect } from 'bits-ui';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { cn } from '$lib/utils';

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
		/** Preferred opening side on desktop; mobile defaults to opening upward above bottom sheets. */
		side?: 'top' | 'bottom';
		class?: string;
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
		side,
		class: className = ''
	}: Props = $props();

	let open = $state(false);
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	const selectedOption = $derived(options.find((opt) => opt.value === value) ?? null);
	const resolvedSide = $derived(side ?? (isMobile.current ? 'top' : 'bottom'));
	const items = $derived(
		options.map((opt) => ({
			value: opt.value,
			label: opt.label,
			disabled: opt.disabled
		}))
	);

	function handleValueChange(next: string) {
		const typed = next as T;
		value = typed;
		onchange?.(typed);
	}
</script>

<BitsSelect.Root
	type="single"
	bind:open
	value={value}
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
			'group flex h-10 w-full cursor-pointer items-center justify-between gap-2 rounded-lg border border-input-border bg-canvas px-3 py-2 text-left text-sm text-fg-primary transition-[border-color,background-color] duration-150 hover:border-border-strong focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring disabled:cursor-not-allowed disabled:opacity-50',
			className
		)}
	>
		<span class={cn('truncate', !selectedOption && 'text-fg-muted')}>
			{selectedOption?.label ?? placeholder}
		</span>
		<ChevronDown
			aria-hidden="true"
			class={cn(
				'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
				open && 'rotate-180 text-fg-primary'
			)}
		/>
	</BitsSelect.Trigger>

	<BitsSelect.Portal>
		<BitsSelect.Content
			side={resolvedSide}
			align="start"
			sideOffset={6}
			collisionPadding={12}
			avoidCollisions
			class="miru-popover z-[60] w-[var(--bits-select-anchor-width)] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none"
		>
			<BitsSelect.Viewport class="max-h-60 overflow-y-auto">
				{#each options as option (option.value)}
					<BitsSelect.Item
						value={option.value}
						label={option.label}
						disabled={option.disabled}
						class="flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-sm text-fg-primary outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 data-[highlighted]:bg-elevated data-[selected]:font-medium data-[selected]:text-cyan-hi"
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
