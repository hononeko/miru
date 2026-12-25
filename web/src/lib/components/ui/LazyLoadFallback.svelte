<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import X from '@lucide/svelte/icons/x';
	import Button from '$components/ui/Button.svelte';
	import { reloadPage } from '$lib/lazyComponent.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		label?: string;
		error: string;
		onretry: () => void;
		ondismiss?: () => void;
		variant?: 'panel' | 'inline' | 'floating';
		class?: string;
	};

	let {
		label,
		error,
		onretry,
		ondismiss,
		variant = 'panel',
		class: className = ''
	}: Props = $props();

	const heading = $derived(label ? `Couldn't load ${label}` : "Couldn't load view");
</script>

{#if variant === 'floating'}
	<div
		role="alert"
		data-testid="lazy-load-fallback"
		class={cn(
			'fixed right-4 bottom-20 left-4 z-50 mx-auto flex max-w-md flex-col gap-3 rounded-xl border border-danger/45 bg-surface p-4 shadow-xl md:right-6 md:bottom-6 md:left-auto md:mx-0',
			className
		)}
	>
		<div class="flex items-start justify-between gap-2.5">
			<div class="flex min-w-0 items-start gap-2.5">
				<span class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-danger-soft text-danger">
					<AlertTriangle aria-hidden="true" class="h-4 w-4" />
				</span>
				<div class="min-w-0">
					<p class="font-heading text-sm font-semibold text-fg-primary">{heading}</p>
					<p class="mt-0.5 text-xs text-fg-secondary text-pretty">{error}</p>
				</div>
			</div>
			{#if ondismiss}
				<button
					type="button"
					onclick={ondismiss}
					aria-label="Dismiss error"
					class="-mt-1 -mr-1 inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<X aria-hidden="true" class="h-4 w-4" />
				</button>
			{/if}
		</div>
		<div class="flex flex-wrap items-center justify-end gap-2">
			<Button type="button" variant="outline" size="sm" onclick={onretry}>
				<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
				Retry
			</Button>
			<Button type="button" variant="primary" size="sm" onclick={() => reloadPage()}>
				Reload page
			</Button>
		</div>
	</div>
{:else if variant === 'inline'}
	<div
		role="alert"
		data-testid="lazy-load-fallback"
		class={cn(
			'flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/40 bg-danger-soft/45 px-4 py-3 text-xs',
			className
		)}
	>
		<div class="flex min-w-0 flex-1 items-start gap-2.5">
			<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0 text-danger" />
			<div class="min-w-0">
				<p class="font-heading font-semibold text-fg-primary">{heading}</p>
				<p class="mt-0.5 text-fg-secondary text-pretty">{error}</p>
			</div>
		</div>
		<div class="flex shrink-0 flex-wrap items-center gap-2">
			<Button type="button" variant="outline" size="sm" onclick={onretry}>
				<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
				Retry
			</Button>
			<Button type="button" variant="primary" size="sm" onclick={() => reloadPage()}>
				Reload page
			</Button>
			{#if ondismiss}
				<button
					type="button"
					onclick={ondismiss}
					aria-label="Dismiss error"
					class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<X aria-hidden="true" class="h-4 w-4" />
				</button>
			{/if}
		</div>
	</div>
{:else}
	<section
		role="alert"
		data-testid="lazy-load-fallback"
		class={cn(
			'flex flex-col items-start gap-4 rounded-xl border border-danger/40 bg-danger-soft/45 p-5 sm:p-6',
			className
		)}
	>
		<div class="flex items-start gap-3.5">
			<span class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-danger-soft text-danger">
				<AlertTriangle aria-hidden="true" class="h-4.5 w-4.5" />
			</span>
			<div class="flex min-w-0 flex-col gap-1">
				<h2 class="font-heading text-base font-semibold text-fg-primary">{heading}</h2>
				<p class="max-w-xl text-sm text-fg-secondary text-pretty">{error}</p>
			</div>
		</div>
		<div class="flex flex-wrap items-center gap-2">
			<Button type="button" variant="outline" size="sm" onclick={onretry}>
				<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
				Retry
			</Button>
			<Button type="button" variant="primary" size="sm" onclick={() => reloadPage()}>
				Reload page
			</Button>
		</div>
	</section>
{/if}
