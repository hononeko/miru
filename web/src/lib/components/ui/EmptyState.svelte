<script lang="ts">
	import type { Component, Snippet } from 'svelte';
	import Button, { buttonVariants } from './Button.svelte';
	import { cn } from '$lib/utils';

	/**
	 * What a page, section or list shows when it has nothing to show: what is missing, why if that helps, and the next
	 * step when there is one (DESIGN.md: Empty states). A panel for a page or section; compact inside a card.
	 */
	type Props = {
		title: string;
		description?: string;
		icon?: Component<{ class?: string }>;
		/** The next step, as a button or a link */
		action?: {
			label: string;
			onclick?: () => void;
			href?: string;
			disabled?: boolean;
			variant?: 'primary' | 'outline';
		};
		/** A line inside a card rather than a panel of its own */
		compact?: boolean;
		class?: string;
		children?: Snippet;
	};

	let {
		title,
		description,
		icon: Icon,
		action,
		compact = false,
		class: className = '',
		children
	}: Props = $props();
</script>

{#snippet actionControl()}
	{#if action}
		{@const actionVariant = action.variant ?? 'outline'}
		{#if action.href}
			<a
				href={action.href}
				class={cn(buttonVariants({ variant: actionVariant, size: 'sm' }), 'min-h-11 sm:min-h-8')}
			>
				{action.label}
			</a>
		{:else}
			<Button
				variant={actionVariant}
				size="sm"
				disabled={action.disabled}
				onclick={action.onclick}
				class="min-h-11 sm:min-h-8"
			>
				{action.label}
			</Button>
		{/if}
	{/if}
{/snippet}

{#if compact}
	<div
		data-testid="empty-state"
		class={cn('flex flex-col items-center justify-center gap-2 px-4 py-6 text-center', className)}
	>
		{#if Icon}
			<div aria-hidden="true" class="flex h-9 w-9 items-center justify-center rounded-full bg-elevated text-accent-hi">
				<Icon class="h-4 w-4" />
			</div>
		{/if}
		<p class="font-heading text-xs font-semibold text-balance text-fg-primary">{title}</p>
		{#if description}
			<p class="max-w-sm text-xs text-pretty text-fg-secondary">{description}</p>
		{/if}
		{#if children}
			{@render children()}
		{/if}
		{@render actionControl()}
	</div>
{:else}
	<div
		data-testid="empty-state"
		class={cn(
			'flex flex-col items-center justify-center gap-2 rounded-xl border border-dashed border-border-strong bg-surface/60 px-6 py-12 text-center',
			className
		)}
	>
		{#if Icon}
			<div class="flex h-11 w-11 items-center justify-center rounded-full bg-elevated text-accent-hi">
				<Icon class="h-5 w-5" />
			</div>
		{/if}
		<p class="font-heading text-sm font-semibold text-balance text-fg-primary">{title}</p>
		{#if description}
			<p class="max-w-sm text-xs text-pretty text-fg-secondary">{description}</p>
		{/if}
		{#if children}
			{@render children()}
		{/if}
		{#if action}
			<div class="mt-1">{@render actionControl()}</div>
		{/if}
	</div>
{/if}
