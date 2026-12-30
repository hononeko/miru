<script lang="ts" module>
	export type SheetCloseReason = 'escape' | 'outside' | 'swipe' | 'close-button' | 'programmatic';
	export type SheetDesktopLayout = 'drawer' | 'center';
	export type SheetSize = 'sm' | 'md' | 'lg';
</script>

<script lang="ts">
	import { untrack, type Snippet } from 'svelte';
	import { Dialog } from 'bits-ui';
	import X from '@lucide/svelte/icons/x';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn, shouldAutoFocusInput } from '$lib/utils';

	const SIZE_CLASSES: Record<SheetSize, string> = {
		sm: 'md:w-[min(480px,calc(100vw-2rem))]',
		md: 'md:w-[min(540px,calc(100vw-2rem))]',
		lg: 'md:w-[min(620px,calc(100vw-2rem))]'
	};

	type Props = {
		open: boolean;
		onOpenChange?: (open: boolean) => void;
		/** Fired after enter/exit animations complete and closed content has unmounted. */
		onOpenChangeComplete?: (open: boolean) => void;
		/**
		 * Optional dirty-guard hook invoked before dismissal (`escape`, `outside`, `swipe`, `close-button`).
		 * Return `false` to block closing (e.g. to reveal an inline discard confirmation banner).
		 */
		onBeforeClose?: (reason: SheetCloseReason) => boolean;
		/** Optional custom callback when dismissed via mobile swipe gesture. */
		onSwipeDismiss?: () => void;
		/** When true, prevents dismissal via Escape, backdrop press, swipe, or header close button. */
		busy?: boolean;
		/** When true, bypasses Escape/outside interception so a nested overlay handles the interaction. */
		ignoreOutsideAndEscape?: boolean;
		/** When true, renders `children` directly inside `Dialog.Content` without default Sheet header/body/footer chrome. */
		bare?: boolean;
		/** Desktop layout: right-edge slide-over `'drawer'` (default) or centered `'center'` sheet. */
		desktopLayout?: SheetDesktopLayout;
		/** Preset width on desktop when `desktopLayout="center"`. */
		size?: SheetSize;
		/** Enable mobile swipe-to-dismiss gesture (default true). */
		draggable?: boolean;
		/** Smoothly animate vertical height changes on the dialog container (default false). */
		smoothHeight?: boolean;
		/** Smoothly animate vertical height changes on the body container (default false). */
		smoothBodyResize?: boolean;
		/** Wrap `children` in a single scrollable container with `OverlayScrollbar` (default true). */
		scrollableBody?: boolean;
		/** Optional CSS selector inside the dialog to auto-focus on desktop (fine-pointer) devices when opened. */
		autoFocusSelector?: string;
		title?: string;
		description?: string;
		ariaLabelledby?: string;
		ariaDescribedby?: string;
		tabindex?: number;
		titleClass?: string;
		descriptionClass?: string;
		overlayClass?: string;
		contentClass?: string;
		headerClass?: string;
		bodyClass?: string;
		footerClass?: string;
		/** Optional leading element rendered to the left of the title/description (e.g. avatar). */
		headerLeading?: Snippet;
		/** Optional metadata row rendered directly beneath title/description inside the header. */
		headerMeta?: Snippet;
		/** Optional controls rendered in the header next to the close button (e.g. Prev/Next stepping). */
		headerActions?: Snippet;
		/** Optional full-width section rendered at the bottom of the fixed header (e.g. tabs or stepper). */
		headerExtra?: Snippet;
		/** Optional fixed banners rendered between the header and body (discard guard, errors, notices). */
		banner?: Snippet;
		/** Optional fixed strip rendered directly above the footer (e.g. inline test delivery outcome). */
		beforeFooter?: Snippet;
		/** Optional fixed footer rendered at the bottom of the sheet. */
		footer?: Snippet;
		/** Show the header close (`X`) button; defaults to true when no footer is provided, false otherwise. */
		showCloseButton?: boolean;
		/** Optional form submit handler wrapping header, banner, body, and footer in a single `<form>`. */
		onsubmit?: (e: SubmitEvent) => void;
		novalidate?: boolean;
		onkeydown?: (e: KeyboardEvent) => void;
		onOpenAutoFocus?: (e: Event) => void;
		onCloseAutoFocus?: (e: Event) => void;
		/** Bindable ref to the `Dialog.Content` root element. */
		contentRef?: HTMLDivElement | null;
		/** Bindable ref to the `Dialog.Overlay` backdrop element. */
		overlayRef?: HTMLDivElement | null;
		/** Bindable ref to the scrollable body container (`[data-sheet-body]`). */
		bodyScrollRef?: HTMLDivElement | undefined;
		children?: Snippet;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		onOpenChangeComplete,
		onBeforeClose,
		onSwipeDismiss,
		busy = false,
		ignoreOutsideAndEscape = false,
		bare = false,
		desktopLayout = 'drawer',
		size,
		draggable = true,
		smoothHeight = false,
		smoothBodyResize = false,
		scrollableBody = true,
		autoFocusSelector,
		title = '',
		description,
		ariaLabelledby,
		ariaDescribedby,
		tabindex,
		titleClass,
		descriptionClass,
		overlayClass,
		contentClass,
		headerClass,
		bodyClass,
		footerClass,
		headerLeading,
		headerMeta,
		headerActions,
		headerExtra,
		banner,
		beforeFooter,
		footer,
		showCloseButton,
		onsubmit,
		novalidate = false,
		onkeydown,
		onOpenAutoFocus,
		onCloseAutoFocus,
		contentRef = $bindable<HTMLDivElement | null>(null),
		overlayRef = $bindable<HTMLDivElement | null>(null),
		bodyScrollRef = $bindable<HTMLDivElement | undefined>(undefined),
		children
	}: Props = $props();

	const resolvedShowCloseButton = $derived(showCloseButton ?? !footer);

	let renderedTitle = $state(untrack(() => title));
	let renderedDescription = $state(untrack(() => description));
	let canScrollDown = $state(false);

	function updateBodyScrollFade() {
		const el = bodyScrollRef;
		if (!el) {
			canScrollDown = false;
			return;
		}
		canScrollDown = el.scrollHeight - el.clientHeight - el.scrollTop > 4;
	}

	$effect(() => {
		const el = bodyScrollRef;
		if (!open || !scrollableBody || !el) {
			canScrollDown = false;
			return;
		}
		updateBodyScrollFade();
		let observer: ResizeObserver | null = null;
		if (typeof ResizeObserver !== 'undefined') {
			observer = new ResizeObserver(updateBodyScrollFade);
			observer.observe(el);
			for (const child of Array.from(el.children)) {
				observer.observe(child);
			}
		}
		if (typeof requestAnimationFrame === 'function') {
			const id = requestAnimationFrame(updateBodyScrollFade);
			return () => {
				if (typeof cancelAnimationFrame === 'function') cancelAnimationFrame(id);
				observer?.disconnect();
			};
		}
		return () => observer?.disconnect();
	});

	$effect.pre(() => {
		if (open) {
			renderedTitle = title;
			renderedDescription = description;
		}
	});

	function applyOpen(next: boolean) {
		if (onOpenChange) {
			onOpenChange(next);
		} else {
			open = next;
		}
	}

	function requestClose(reason: SheetCloseReason): boolean {
		if (busy) return false;
		if (onBeforeClose && !onBeforeClose(reason)) return false;
		applyOpen(false);
		return true;
	}

	function handleDialogOpenChange(next: boolean) {
		if (next) {
			applyOpen(true);
			return;
		}
		requestClose('programmatic');
	}

	function handleContentKeydown(e: KeyboardEvent) {
		onkeydown?.(e);
		if (e.defaultPrevented) return;
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !busy && onsubmit) {
			const form = contentRef?.querySelector('form');
			if (form) {
				e.preventDefault();
				form.requestSubmit();
			}
		}
	}

	function handleOpenAutoFocus(e: Event) {
		if (onOpenAutoFocus) {
			onOpenAutoFocus(e);
			return;
		}
		if (!autoFocusSelector && desktopLayout !== 'center') return;
		if (!shouldAutoFocusInput()) {
			e.preventDefault();
			contentRef?.focus({ preventScroll: true });
			return;
		}
		if (autoFocusSelector) {
			const target = contentRef?.querySelector<HTMLElement>(autoFocusSelector);
			if (target) {
				e.preventDefault();
				target.focus();
			}
		}
	}

	$effect(() => {
		if (!draggable || !contentRef) return;
		const drag = sheetDrag(contentRef, {
			getOverlay: () => overlayRef,
			onDismiss: () => {
				if (onSwipeDismiss) {
					if (!busy && (!onBeforeClose || onBeforeClose('swipe'))) {
						onSwipeDismiss();
					}
					return;
				}
				requestClose('swipe');
			}
		});
		return () => drag.destroy();
	});

	let resizeHandle: ReturnType<typeof smoothResize> | null = null;

	$effect(() => {
		const el = contentRef;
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
	{#if draggable}
		<div
			data-sheet-drag-handle
			class="flex shrink-0 cursor-grab touch-none justify-center pt-2.5 pb-1 active:cursor-grabbing md:hidden"
		>
			<div class="h-1 w-10 rounded-full bg-border-strong"></div>
		</div>
	{/if}

	<div
		class={cn(
			'shrink-0 border-b border-border px-5',
			desktopLayout === 'center' ? 'pt-4 pb-3.5' : 'pt-3.5 pb-3.5 md:pt-5',
			headerClass
		)}
	>
		<div class="flex items-start justify-between gap-3">
			<div class={cn('min-w-0 flex-1', headerLeading && 'flex items-start gap-3')}>
				{#if headerLeading}
					{@render headerLeading()}
				{/if}
				<div class="min-w-0 flex-1">
					<Dialog.Title level={2}>
						{#snippet child({ props })}
							{@const { role: _role, 'aria-level': _level, ...headingProps } = props}
							<h2
								{...headingProps}
								class={cn('font-heading text-base font-semibold text-fg-primary', titleClass)}
							>
								{renderedTitle}
							</h2>
						{/snippet}
					</Dialog.Title>
					{#if renderedDescription}
						<Dialog.Description class={cn('mt-0.5 text-xs text-fg-secondary', descriptionClass)}>
							{renderedDescription}
						</Dialog.Description>
					{/if}
					{#if headerMeta}
						{@render headerMeta()}
					{/if}
				</div>
			</div>
			{#if headerActions || resolvedShowCloseButton}
				<div class="flex shrink-0 items-center gap-1">
					{#if headerActions}
						{@render headerActions()}
					{/if}
					{#if resolvedShowCloseButton}
						<button
							type="button"
							aria-label="Close panel"
							disabled={busy}
							onclick={() => requestClose('close-button')}
							class="-mt-1 -mr-1.5 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 disabled:pointer-events-none disabled:opacity-45 motion-reduce:active:scale-100 sm:-mt-0.5 sm:-mr-1 sm:h-9 sm:w-9 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-4 w-4" aria-hidden="true" />
						</button>
					{/if}
				</div>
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

	{#if scrollableBody}
		<div
			use:smoothResize={{ duration: 240, enabled: smoothBodyResize }}
			class="relative flex min-h-0 flex-auto flex-col"
		>
			<div
				bind:this={bodyScrollRef}
				onscroll={updateBodyScrollFade}
				data-sheet-body
				data-modal-body={desktopLayout === 'center' ? '' : undefined}
				class={cn(
					'miru-overlay-scroll min-h-0 flex-auto overflow-y-auto overscroll-contain px-5',
					desktopLayout === 'center' ? 'py-4' : 'pt-4 pb-5 safe-pb md:pb-5',
					bodyClass
				)}
			>
				{@render children?.()}
			</div>
			<div
				aria-hidden="true"
				data-sheet-scroll-fade={canScrollDown ? 'true' : 'false'}
				class={cn(
					'pointer-events-none absolute inset-x-0 bottom-0 h-6 bg-gradient-to-t from-surface via-surface/80 to-transparent transition-opacity duration-150 motion-reduce:transition-none',
					canScrollDown ? 'opacity-100' : 'opacity-0'
				)}
			></div>
			<OverlayScrollbar target={bodyScrollRef} />
		</div>
	{:else}
		<div
			use:smoothResize={{ duration: 240, enabled: smoothBodyResize }}
			class="relative flex min-h-0 flex-1 flex-col"
		>
			{@render children?.()}
		</div>
	{/if}

	{#if beforeFooter}
		{@render beforeFooter()}
	{/if}

	{#if footer}
		<div
			class={cn(
				'flex shrink-0 items-center justify-end gap-2 border-t border-border bg-surface px-5 py-3.5 safe-pb md:pb-3.5',
				footerClass
			)}
		>
			{@render footer()}
		</div>
	{/if}
{/snippet}

<Dialog.Root {open} onOpenChange={handleDialogOpenChange} {onOpenChangeComplete}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayRef}
			class={cn(
				'miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out',
				(bare || desktopLayout === 'center') && 'md:data-[state=closed]:animate-fade-out',
				overlayClass
			)}
		/>
		<Dialog.Content
			bind:ref={contentRef}
			{tabindex}
			aria-labelledby={ariaLabelledby}
			aria-describedby={ariaDescribedby}
			onkeydown={handleContentKeydown}
			onOpenAutoFocus={handleOpenAutoFocus}
			{onCloseAutoFocus}
			escapeKeydownBehavior={ignoreOutsideAndEscape || busy ? 'ignore' : 'close'}
			interactOutsideBehavior={ignoreOutsideAndEscape || busy ? 'ignore' : 'close'}
			onEscapeKeydown={(e) => {
				if (ignoreOutsideAndEscape) {
					e.preventDefault();
					return;
				}
				if (busy || onBeforeClose) {
					e.preventDefault();
					requestClose('escape');
				}
			}}
			onInteractOutside={(e) => {
				const target = e.target as Element | null;
				if (target?.closest('[data-testid="miru-toaster"]')) {
					e.preventDefault();
					return;
				}
				if (ignoreOutsideAndEscape) {
					e.preventDefault();
					return;
				}
				if (busy || onBeforeClose) {
					e.preventDefault();
					requestClose('outside');
				}
			}}
			class={bare
				? contentClass
				: cn(
						'fixed inset-x-0 bottom-0 z-50 flex flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface text-fg-primary shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down',
						desktopLayout === 'center'
							? cn(
									'max-h-[92dvh] md:inset-auto md:top-1/2 md:left-1/2 md:max-h-[88dvh] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-dialog-in md:data-[state=closed]:animate-fade-out',
									!footer && 'safe-pb md:pb-0',
									size && SIZE_CLASSES[size]
								)
							: 'max-h-[88dvh] md:inset-y-0 md:right-0 md:left-auto md:max-h-none md:w-full md:max-w-[420px] md:rounded-t-none md:border-t-0 md:border-l md:data-[state=open]:animate-sheet-left md:data-[state=closed]:animate-sheet-right',
						contentClass
					)}
		>
			{#if bare}
				{@render children?.()}
			{:else if onsubmit}
				<form
					{onsubmit}
					{novalidate}
					class={cn(
						'flex min-h-0 flex-col',
						desktopLayout === 'center' ? 'flex-auto' : 'flex-1 md:flex-auto'
					)}
				>
					{@render innerContent()}
				</form>
			{:else}
				{@render innerContent()}
			{/if}
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
