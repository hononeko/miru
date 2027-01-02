<script lang="ts">
	import { onDestroy, type Snippet } from 'svelte';
	import type { Attachment } from 'svelte/attachments';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import { prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';

	interface Props {
		headingId: string;
		panelId: string;
		title: string;
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		refreshing?: boolean;
		testId?: string;
		triggerTestId?: string;
		sourceKey?: string;
		leadingIcon?: Snippet;
		badges?: Snippet;
		subtitle?: Snippet;
		meta?: Snippet;
		alertBanner?: Snippet;
		children: Snippet;
	}

	let {
		headingId,
		panelId,
		title,
		open = $bindable(false),
		onOpenChange,
		refreshing = false,
		testId,
		triggerTestId,
		sourceKey,
		leadingIcon,
		badges,
		subtitle,
		meta,
		alertBanner,
		children
	}: Props = $props();

	const titleId = $derived(`${headingId}-title`);

	// Tracks when the collapse transition has finished so `hidden="until-found"` is applied
	// only once the 180ms height exit completes (and removed synchronously before expanding).
	let settledClosed = $state(!open);
	let collapseEl = $state<HTMLDivElement | null>(null);
	let closeTimer: ReturnType<typeof setTimeout> | null = null;

	function clearCloseTimer() {
		if (closeTimer !== null) {
			clearTimeout(closeTimer);
			closeTimer = null;
		}
	}

	$effect(() => {
		if (open) {
			clearCloseTimer();
			settledClosed = false;
			return;
		}
		if (settledClosed) return;
		if (prefersReducedMotion()) {
			clearCloseTimer();
			settledClosed = true;
			return;
		}
		clearCloseTimer();
		closeTimer = setTimeout(() => {
			closeTimer = null;
			if (!open) settledClosed = true;
		}, 220);
	});

	onDestroy(clearCloseTimer);

	function handleTransitionEnd(e: TransitionEvent) {
		if (e.target !== collapseEl || e.propertyName !== 'grid-template-rows') return;
		if (!open) {
			clearCloseTimer();
			settledClosed = true;
		}
	}

	function setOpen(next: boolean) {
		if (open === next) return;
		open = next;
		onOpenChange?.(next);
	}

	function toggle() {
		setOpen(!open);
	}

	// Keep the exact `hidden="until-found"` attribute via `setAttribute` (avoiding boolean IDL coercion
	// on `el.hidden`) and sync `open` when browser Find-in-Page fires `beforematch`.
	const syncUntilFound: Attachment<HTMLDivElement> = (node) => {
		if (settledClosed) {
			node.setAttribute('hidden', 'until-found');
		} else {
			node.removeAttribute('hidden');
		}
		const onBeforeMatch = () => {
			clearCloseTimer();
			settledClosed = false;
			setOpen(true);
		};
		node.addEventListener('beforematch', onBeforeMatch);
		return () => {
			node.removeEventListener('beforematch', onBeforeMatch);
		};
	};
</script>

<section
	aria-labelledby={titleId}
	data-testid={testId}
	data-source-key={sourceKey}
	data-expanded={open ? 'true' : 'false'}
	class={cn(
		'overflow-hidden rounded-xl border border-border bg-surface shadow-xs transition-[border-color,opacity] duration-150 motion-reduce:transition-none dark:shadow-none',
		open && 'border-border-strong/55',
		refreshing && 'opacity-65'
	)}
>
	<h2 id={headingId} class="m-0">
		<button
			type="button"
			data-testid={triggerTestId}
			aria-expanded={open}
			aria-controls={panelId}
			onclick={toggle}
			class="group flex min-h-14 w-full cursor-pointer items-start gap-2.5 px-4 py-3.5 text-left transition-colors hover:bg-elevated/45 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:px-5"
		>
			<ChevronRight
				aria-hidden="true"
				class={cn(
					'mt-1 h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] group-hover:text-fg-primary motion-reduce:transition-none',
					open && 'rotate-90 text-fg-primary'
				)}
			/>
			<span class="flex min-w-0 flex-1 flex-col gap-1.5 sm:flex-row sm:items-start sm:justify-between sm:gap-4">
				<span class="min-w-0 flex-1">
					<span class="flex flex-wrap items-center gap-2">
						{#if leadingIcon}
							<span class="inline-flex shrink-0 items-center text-fg-secondary" aria-hidden="true">
								{@render leadingIcon()}
							</span>
						{/if}
						<span id={titleId} class="font-heading text-sm font-semibold text-fg-primary">
							{title}
						</span>
						{#if badges}
							{@render badges()}
						{/if}
					</span>
					{#if subtitle}
						<span class="mt-1 block font-sans text-xs font-normal leading-relaxed text-fg-muted text-pretty">
							{@render subtitle()}
						</span>
					{/if}
				</span>
				{#if meta}
					<span class="inline-flex shrink-0 flex-wrap items-center gap-x-2 gap-y-0.5 font-sans text-xs font-normal text-fg-muted sm:pt-1">
						{@render meta()}
					</span>
				{/if}
			</span>
		</button>
	</h2>

	{#if alertBanner}
		<div class="border-t border-border">
			{@render alertBanner()}
		</div>
	{/if}

	<div
		bind:this={collapseEl}
		id={panelId}
		class="miru-collapse"
		data-open={open ? 'true' : 'false'}
		aria-hidden={!open ? 'true' : undefined}
		inert={!open && !settledClosed ? true : undefined}
		ontransitionend={handleTransitionEnd}
	>
		<div class="miru-collapse-inner">
			<div {@attach syncUntilFound}>
				<div class="border-t border-border">
					{@render children()}
				</div>
			</div>
		</div>
	</div>
</section>
