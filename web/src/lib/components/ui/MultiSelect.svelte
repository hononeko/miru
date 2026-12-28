<script lang="ts" generics="T extends string">
	import type { Snippet } from 'svelte';
	import { Select as BitsSelect } from 'bits-ui';
	import Checkbox from './Checkbox.svelte';
	import OverlayScrollbar from './OverlayScrollbar.svelte';
	import type { SelectOption } from './Select.svelte';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		options: ReadonlyArray<SelectOption<T>>;
		values: ReadonlyArray<T>;
		onchange: (next: T[]) => void;
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		emptyMessage?: string;
		mono?: boolean;
		side?: 'top' | 'bottom';
		align?: 'start' | 'center' | 'end';
		sideOffset?: number;
		contentClass?: string;
		trigger: Snippet<[{ props: Record<string, unknown> }]>;
	};

	let {
		options,
		values,
		onchange,
		open = $bindable(false),
		onOpenChange,
		emptyMessage = 'No options available',
		mono = false,
		side = 'bottom',
		align = 'start',
		sideOffset = 6,
		contentClass = '',
		trigger
	}: Props = $props();

	let viewportEl = $state<HTMLDivElement | null>(null);

	const items = $derived(
		options.map((opt) => ({
			value: opt.value,
			label: opt.label,
			disabled: opt.disabled
		}))
	);

	function handleOpenChange(next: boolean) {
		open = next;
		onOpenChange?.(next);
	}

	function handleValueChange(next: string[]) {
		onchange(next as T[]);
	}
</script>

<BitsSelect.Root
	type="multiple"
	{open}
	onOpenChange={handleOpenChange}
	value={[...values]}
	onValueChange={handleValueChange}
	{items}
	loop
>
	<BitsSelect.Trigger>
		{#snippet child({ props })}
			{@render trigger({ props })}
		{/snippet}
	</BitsSelect.Trigger>

	<BitsSelect.Portal>
		<BitsSelect.Content
			forceMount
			{side}
			{align}
			{sideOffset}
			collisionPadding={12}
			avoidCollisions
			class={cn(
				'miru-popover z-[60] min-w-[max(var(--bits-select-anchor-width),12.5rem)] max-w-[min(22rem,calc(100vw-1.5rem))] overflow-hidden rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none',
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
								<OverlayScrollbar target={viewportEl} alwaysVisible />
							</div>
						</div>
					</div>
				{/if}
			{/snippet}
		</BitsSelect.Content>
	</BitsSelect.Portal>
</BitsSelect.Root>
