<script lang="ts" module>
	import type { Component } from 'svelte';

	export type DropdownMenuItemConfig = {
		id: string;
		label: string;
		icon?: Component<{ class?: string; 'aria-hidden'?: boolean | 'true' | 'false' }>;
		tone?: 'default' | 'danger';
		disabled?: boolean;
		title?: string;
		separatorBefore?: boolean;
		/** Optional trailing numeric badge (e.g. active selection count). */
		badge?: number | string;
		/** Show a trailing check indicator when active and no badge is displayed. */
		checked?: boolean;
		onselect: () => void;
	};
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import { DropdownMenu as BitsDropdownMenu } from 'bits-ui';
	import Check from '@lucide/svelte/icons/check';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		items: ReadonlyArray<DropdownMenuItemConfig>;
		align?: 'start' | 'center' | 'end';
		side?: 'top' | 'bottom' | 'left' | 'right';
		sideOffset?: number;
		collisionPadding?: number;
		onCloseAutoFocus?: (e: Event) => void;
		contentClass?: string;
		trigger: Snippet<[{ props: Record<string, unknown> }]>;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		items,
		align = 'start',
		side = 'bottom',
		sideOffset = 6,
		collisionPadding = 12,
		onCloseAutoFocus,
		contentClass = '',
		trigger
	}: Props = $props();

	function handleOpenChange(next: boolean) {
		open = next;
		onOpenChange?.(next);
	}
</script>

<BitsDropdownMenu.Root {open} onOpenChange={handleOpenChange}>
	<BitsDropdownMenu.Trigger>
		{#snippet child({ props })}
			{@render trigger({ props })}
		{/snippet}
	</BitsDropdownMenu.Trigger>
	<BitsDropdownMenu.Portal>
		<BitsDropdownMenu.Content
			forceMount
			{align}
			{side}
			{sideOffset}
			{collisionPadding}
			loop
			{onCloseAutoFocus}
			class={cn(
				'miru-popover z-[60] min-w-44 rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none',
				contentClass
			)}
		>
			{#snippet child({ wrapperProps, props, open: isOpen })}
				{#if isOpen}
					<div {...wrapperProps}>
						<div {...props} data-miru-transition="js" in:popoverIn out:popoverOut>
							{#each items as item (item.id)}
								{@const Icon = item.icon}
								{#if item.separatorBefore}
									<BitsDropdownMenu.Separator class="my-1 h-px bg-border" />
								{/if}
								<BitsDropdownMenu.Item
									disabled={item.disabled}
									title={item.title}
									onSelect={() => {
										if (!item.disabled) item.onselect();
									}}
									class={cn(
										'flex w-full cursor-pointer select-none items-center justify-between gap-2 rounded-lg px-2.5 py-2 text-left text-xs font-medium outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50',
										item.tone === 'danger'
											? 'text-danger data-[highlighted]:bg-danger-soft'
											: 'text-fg-primary data-[highlighted]:bg-elevated'
									)}
								>
									<span class="flex items-center gap-2">
										{#if Icon}
											<Icon
												class={cn(
													'h-3.5 w-3.5 shrink-0',
													item.tone !== 'danger' && 'text-fg-muted'
												)}
												aria-hidden="true"
											/>
										{/if}
										<span>{item.label}</span>
									</span>
									{#if item.badge !== undefined}
										<span
											class="inline-flex h-5 min-w-5 items-center justify-center rounded bg-accent-soft px-1 font-mono text-xs font-semibold text-accent-hi tabular-nums"
										>
											{item.badge}
										</span>
									{:else if item.checked}
										<Check class="h-3.5 w-3.5 shrink-0 text-accent-hi" aria-hidden="true" />
									{/if}
								</BitsDropdownMenu.Item>
							{/each}
						</div>
					</div>
				{/if}
			{/snippet}
		</BitsDropdownMenu.Content>
	</BitsDropdownMenu.Portal>
</BitsDropdownMenu.Root>
