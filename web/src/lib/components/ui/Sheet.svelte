<script lang="ts">
	import { untrack, type Snippet } from 'svelte';
	import { Dialog } from 'bits-ui';
	import X from '@lucide/svelte/icons/x';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import { sheetDrag } from '$lib/actions/sheetDrag';

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		/** Fired after enter/exit animations complete and closed content has unmounted. */
		onOpenChangeComplete?: (open: boolean) => void;
		title: string;
		description?: string;
		/** Optional controls rendered in the header next to the close button (e.g. Prev/Next stepping). */
		headerActions?: Snippet;
		/** Show the header close (`X`) button (default true; pass false when the sheet already provides a Close or Cancel button). */
		showCloseButton?: boolean;
		children?: Snippet;
	};

	let {
		open = $bindable(),
		onOpenChange,
		onOpenChangeComplete,
		title,
		description,
		headerActions,
		showCloseButton = true,
		children
	}: Props = $props();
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

	$effect(() => {
		if (!contentEl) return;
		const drag = sheetDrag(contentEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => onOpenChange(false)
		});
		return () => drag.destroy();
	});
</script>

<Dialog.Root {open} {onOpenChange} {onOpenChangeComplete}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayEl}
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out"
		/>
		<Dialog.Content
			bind:ref={contentEl}
			class="fixed inset-x-0 bottom-0 z-50 flex max-h-[88dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-y-0 md:right-0 md:left-auto md:max-h-none md:w-full md:max-w-[420px] md:rounded-t-none md:border-t-0 md:border-l md:data-[state=open]:animate-sheet-left md:data-[state=closed]:animate-sheet-right"
		>
			<div
				data-sheet-drag-handle
				class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			<div class="flex shrink-0 items-start justify-between gap-3 border-b border-border px-5 pt-3.5 pb-3.5 md:pt-5">
				<div class="min-w-0">
					<Dialog.Title class="font-heading text-base font-semibold text-fg-primary">
						{renderedTitle}
					</Dialog.Title>
					{#if renderedDescription}
						<Dialog.Description class="mt-0.5 text-xs text-fg-secondary">
							{renderedDescription}
						</Dialog.Description>
					{/if}
				</div>
				{#if headerActions || showCloseButton}
					<div class="flex shrink-0 items-center gap-1">
						{#if headerActions}
							{@render headerActions()}
						{/if}
						{#if showCloseButton}
							<Dialog.Close
								aria-label="Close panel"
								class="-mt-1 -mr-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 sm:-mt-0.5 sm:-mr-1 sm:h-9 sm:w-9"
							>
								<X class="h-4 w-4" aria-hidden="true" />
							</Dialog.Close>
						{/if}
					</div>
				{/if}
			</div>
			<div class="relative flex min-h-0 flex-auto flex-col">
				<div
					bind:this={bodyScrollEl}
					data-sheet-body
					class="miru-overlay-scroll min-h-0 flex-auto overflow-y-auto overscroll-contain px-5 pt-4 pb-5 safe-pb md:pb-5"
				>
					{@render children?.()}
				</div>
				<OverlayScrollbar target={bodyScrollEl} />
			</div>
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
