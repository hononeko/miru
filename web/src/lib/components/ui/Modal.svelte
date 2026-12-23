<script lang="ts">
	import { untrack, type Snippet } from 'svelte';
	import { Dialog } from 'bits-ui';
	import X from '@lucide/svelte/icons/x';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn, shouldAutoFocusInput } from '$lib/utils';

	type ModalSize = 'sm' | 'md' | 'lg';

	const SIZE_CLASSES: Record<ModalSize, string> = {
		sm: 'md:w-[min(480px,calc(100vw-2rem))]',
		md: 'md:w-[min(540px,calc(100vw-2rem))]',
		lg: 'md:w-[min(620px,calc(100vw-2rem))]'
	};

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		/** Fired after enter/exit animations complete and closed content has unmounted. */
		onOpenChangeComplete?: (open: boolean) => void;
		title: string;
		description?: string;
		size?: ModalSize;
		/** When true, prevents dismissal via backdrop, Escape, swipe, or close button while a request is in flight. */
		busy?: boolean;
		/** Show the header close (`X`) button; defaults to true only when no footer (with Close/Cancel) is provided. */
		showCloseButton?: boolean;
		/** Optional submit handler; wraps header, banners, body, and footer in a single form so Enter and Cmd/Ctrl+Enter submit cleanly. */
		onsubmit?: (e: SubmitEvent) => void;
		novalidate?: boolean;
		/** Optional CSS selector inside the dialog to auto-focus on desktop (fine-pointer) devices when opened. */
		autoFocusSelector?: string;
		/** Smoothly animate vertical height changes as step/body content expands or contracts. */
		smoothHeight?: boolean;
		headerExtra?: Snippet;
		banner?: Snippet;
		children?: Snippet;
		footer?: Snippet;
	};

	let {
		open = $bindable(),
		onOpenChange,
		onOpenChangeComplete,
		title,
		description,
		size = 'md',
		busy = false,
		showCloseButton,
		onsubmit,
		novalidate = false,
		autoFocusSelector,
		smoothHeight = false,
		headerExtra,
		banner,
		children,
		footer
	}: Props = $props();

	const resolvedShowCloseButton = $derived(showCloseButton ?? !footer);

	let contentEl = $state<HTMLDivElement | null>(null);
	let overlayEl = $state<HTMLDivElement | null>(null);
	let bodyScrollEl = $state<HTMLDivElement | undefined>(undefined);
	let renderedTitle = $state(untrack(() => title));
	let renderedDescription = $state(untrack(() => description));

	$effect.pre(() => {
		if (open) {
			renderedTitle = title;
			renderedDescription = description;
		}
	});

	function requestClose() {
		if (busy) return;
		onOpenChange(false);
	}

	function handleOpenChange(next: boolean) {
		if (!next && busy) return;
		onOpenChange(next);
	}

	function handleDialogKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !busy && onsubmit) {
			const form = contentEl?.querySelector('form');
			if (form) {
				e.preventDefault();
				form.requestSubmit();
			}
		}
	}

	$effect(() => {
		if (!contentEl) return;
		const drag = sheetDrag(contentEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => {
				if (!busy) onOpenChange(false);
			}
		});
		return () => drag.destroy();
	});

	let resizeHandle: ReturnType<typeof smoothResize> | null = null;

	$effect(() => {
		const el = contentEl;
		if (!el) return;
		const handle = smoothResize(el, {
			duration: 240,
			enabled: untrack(() => open && smoothHeight)
		});
		resizeHandle = handle;
		return () => {
			if (resizeHandle === handle) resizeHandle = null;
			handle?.destroy?.();
		};
	});

	$effect(() => {
		resizeHandle?.update?.({
			duration: 240,
			enabled: open && smoothHeight
		});
	});
</script>

{#snippet innerContent()}
	<div
		data-sheet-drag-handle
		class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
	>
		<div class="h-1 w-10 rounded-full bg-border-strong"></div>
	</div>

	<div class="shrink-0 border-b border-border px-5 pt-4 pb-3.5">
		<div class="flex items-start justify-between gap-3">
			<div class="min-w-0 flex-1">
				<Dialog.Title class="font-heading text-base font-semibold text-fg-primary text-balance">
					{renderedTitle}
				</Dialog.Title>
				{#if renderedDescription}
					<Dialog.Description class="mt-0.5 text-xs text-fg-secondary text-pretty">
						{renderedDescription}
					</Dialog.Description>
				{/if}
			</div>
			{#if resolvedShowCloseButton}
				<button
					type="button"
					aria-label="Close panel"
					disabled={busy}
					onclick={requestClose}
					class="-mt-1 -mr-1 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 disabled:pointer-events-none disabled:opacity-45 motion-reduce:active:scale-100 md:h-9 md:w-9 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					<X class="h-4 w-4" />
				</button>
			{/if}
		</div>
		{#if headerExtra}
			<div class="mt-3">
				{@render headerExtra()}
			</div>
		{/if}
	</div>

	{#if banner}
		{@render banner()}
	{/if}

	<div class="relative flex min-h-0 flex-auto flex-col">
		<div
			bind:this={bodyScrollEl}
			data-modal-body
			class="miru-overlay-scroll min-h-0 flex-auto overflow-y-auto overscroll-contain px-5 py-4"
		>
			{@render children?.()}
		</div>
		<OverlayScrollbar target={bodyScrollEl} />
	</div>

	{#if footer}
		<div class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-border bg-surface px-5 py-3.5 safe-pb md:pb-3.5">
			{@render footer()}
		</div>
	{/if}
{/snippet}

<Dialog.Root {open} onOpenChange={handleOpenChange} {onOpenChangeComplete}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayEl}
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={contentEl}
			onkeydown={handleDialogKeydown}
			escapeKeydownBehavior={busy ? 'ignore' : 'close'}
			interactOutsideBehavior={busy ? 'ignore' : 'close'}
			onOpenAutoFocus={(e) => {
				if (!shouldAutoFocusInput()) {
					e.preventDefault();
					contentEl?.focus({ preventScroll: true });
					return;
				}
				if (autoFocusSelector) {
					const target = contentEl?.querySelector<HTMLElement>(autoFocusSelector);
					if (target) {
						e.preventDefault();
						target.focus();
					}
				}
			}}
			class={cn(
				'fixed inset-x-0 bottom-0 z-50 flex max-h-[92dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface text-fg-primary shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:max-h-[88dvh] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-dialog-in md:data-[state=closed]:animate-fade-out',
				!footer && 'safe-pb md:pb-0',
				SIZE_CLASSES[size]
			)}
		>
			{#if onsubmit}
				<form
					{onsubmit}
					{novalidate}
					class="flex min-h-0 flex-auto flex-col"
				>
					{@render innerContent()}
				</form>
			{:else}
				{@render innerContent()}
			{/if}
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
