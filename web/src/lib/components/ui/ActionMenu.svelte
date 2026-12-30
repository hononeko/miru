<script lang="ts" module>
	import type { Component } from 'svelte';

	export type ActionMenuItem = {
		id: string;
		label: string;
		icon?: Component<{ class?: string }>;
		tone?: 'default' | 'danger';
		disabled?: boolean;
		/** Explanation / tooltip when disabled or for extra context */
		title?: string;
		separatorBefore?: boolean;
		/** Set true when selecting this item immediately opens a dialog or sheet so closing the menu does not steal focus back to the trigger */
		opensDialog?: boolean;
		onselect: () => void;
	};
</script>

<script lang="ts">
	import { DropdownMenu } from 'bits-ui';
	import Ellipsis from '@lucide/svelte/icons/ellipsis';
	import { buttonVariants } from './Button.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		/** Accessible name for the overflow trigger button (e.g. "More actions for bob") */
		label: string;
		items: ReadonlyArray<ActionMenuItem>;
		align?: 'start' | 'center' | 'end';
		/** Bindable reference to the trigger button so a confirmation dialog can return focus on cancel */
		triggerRef?: HTMLButtonElement | null;
		class?: string;
	};

	let {
		label,
		items,
		align = 'end',
		triggerRef = $bindable<HTMLButtonElement | null | undefined>(),
		class: className = ''
	}: Props = $props();

	let skipCloseFocus = false;

	function handleSelect(item: ActionMenuItem) {
		if (item.disabled) return;
		if (item.opensDialog) {
			skipCloseFocus = true;
		}
		item.onselect();
	}
</script>

<DropdownMenu.Root>
	<DropdownMenu.Trigger>
		{#snippet child({ props })}
			<button
				{...props}
				bind:this={triggerRef}
				type="button"
				aria-label={label}
				class={cn(
					buttonVariants({ variant: 'outline', size: 'sm' }),
					'h-8 w-8 shrink-0 px-0',
					className
				)}
			>
				<Ellipsis class="h-4 w-4" aria-hidden="true" />
			</button>
		{/snippet}
	</DropdownMenu.Trigger>
	<DropdownMenu.Portal>
		<DropdownMenu.Content
			{align}
			sideOffset={6}
			collisionPadding={12}
			loop={true}
			onCloseAutoFocus={(e) => {
				if (skipCloseFocus) {
					e.preventDefault();
					skipCloseFocus = false;
				}
			}}
			class="miru-popover z-40 min-w-44 rounded-xl border border-border-strong bg-surface p-1 text-fg-primary shadow-xl outline-none"
		>
			{#each items as item (item.id)}
				{@const Icon = item.icon}
				{#if item.separatorBefore}
					<DropdownMenu.Separator class="my-1 h-px bg-border" />
				{/if}
				<DropdownMenu.Item
					disabled={item.disabled}
					title={item.title}
					onSelect={() => handleSelect(item)}
					class={cn(
						'flex min-h-11 w-full cursor-pointer select-none items-center gap-2 rounded-lg px-2.5 py-2.5 text-left font-heading text-xs font-medium outline-none transition-colors data-[disabled]:cursor-not-allowed data-[disabled]:opacity-50 sm:min-h-0 sm:py-2',
						item.tone === 'danger'
							? 'text-danger data-[highlighted]:bg-danger-soft'
							: 'text-fg-primary data-[highlighted]:bg-elevated'
					)}
				>
					{#if Icon}
						<Icon class="h-3.5 w-3.5 shrink-0" />
					{/if}
					<span>{item.label}</span>
				</DropdownMenu.Item>
			{/each}
		</DropdownMenu.Content>
	</DropdownMenu.Portal>
</DropdownMenu.Root>
