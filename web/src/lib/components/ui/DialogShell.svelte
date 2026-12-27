<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Dialog } from 'bits-ui';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { cn } from '$lib/utils';

	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		onOpenChangeComplete?: (open: boolean) => void;
		/** Enable mobile swipe-to-dismiss gesture attached to `[data-sheet-drag-handle]`. */
		draggable?: boolean;
		onSwipeDismiss?: () => void;
		ariaLabelledby?: string;
		ariaDescribedby?: string;
		tabindex?: number;
		onOpenAutoFocus?: (e: Event) => void;
		onCloseAutoFocus?: (e: Event) => void;
		overlayClass?: string;
		contentClass?: string;
		contentRef?: HTMLDivElement | null;
		overlayRef?: HTMLDivElement | null;
		children?: Snippet;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		onOpenChangeComplete,
		draggable = false,
		onSwipeDismiss,
		ariaLabelledby,
		ariaDescribedby,
		tabindex,
		onOpenAutoFocus,
		onCloseAutoFocus,
		overlayClass,
		contentClass,
		contentRef = $bindable<HTMLDivElement | null>(null),
		overlayRef = $bindable<HTMLDivElement | null>(null),
		children
	}: Props = $props();

	$effect(() => {
		if (!draggable || !contentRef) return;
		const drag = sheetDrag(contentRef, {
			getOverlay: () => overlayRef,
			onDismiss: () => {
				if (onSwipeDismiss) {
					onSwipeDismiss();
				} else {
					onOpenChange(false);
				}
			}
		});
		return () => drag.destroy();
	});
</script>

<Dialog.Root {open} {onOpenChange} {onOpenChangeComplete}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayRef}
			class={cn(
				'miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out',
				overlayClass
			)}
		/>
		<Dialog.Content
			bind:ref={contentRef}
			{tabindex}
			aria-labelledby={ariaLabelledby}
			aria-describedby={ariaDescribedby}
			{onOpenAutoFocus}
			{onCloseAutoFocus}
			onInteractOutside={(e) => {
				const target = e.target as Element | null;
				if (target?.closest('[data-testid="miru-toaster"]')) {
					e.preventDefault();
				}
			}}
			class={contentClass}
		>
			{@render children?.()}
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
