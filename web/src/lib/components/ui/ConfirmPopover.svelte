<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Dialog, Popover } from 'bits-ui';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import Confirmation from './Confirmation.svelte';

	/**
	 * Shared responsive confirmation overlay:
	 * - Desktop (`>= 768px`): anchored `Popover` beside its trigger or `customAnchor`.
	 * - Mobile (`< 768px`): dimmed bottom `Sheet` (`Dialog` + `.miru-modal-backdrop`) in the thumb zone.
	 */
	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		titleId: string;
		title: string;
		target?: string | null;
		targetMeta?: string | null;
		description?: string;
		descriptionTone?: 'default' | 'warning';
		confirmLabel: string;
		busyLabel: string;
		busy: boolean;
		error?: string | null;
		holdToConfirm?: boolean;
		holdLabel?: string;
		holdDurationMs?: number;
		onconfirm: () => void;
		/** Optional anchor element on desktop when no inline `trigger` snippet is rendered */
		customAnchor?: HTMLElement | null;
		/** Element that receives focus when the sheet or custom-anchored popover closes */
		returnFocusTo?: HTMLElement | null;
		side?: 'top' | 'bottom' | 'left' | 'right';
		align?: 'start' | 'center' | 'end';
		/** Optional inline trigger snippet (wrapped in `Popover.Trigger` on desktop, direct trigger on mobile) */
		trigger?: Snippet<[{ props: Record<string, unknown> }]>;
		class?: string;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		titleId,
		title,
		target = null,
		targetMeta = null,
		description,
		descriptionTone = 'default',
		confirmLabel,
		busyLabel,
		busy,
		error = null,
		holdToConfirm = false,
		holdLabel,
		holdDurationMs,
		onconfirm,
		customAnchor = null,
		returnFocusTo = null,
		side = 'top',
		align = 'end',
		trigger,
		class: className = ''
	}: Props = $props();

	const mobileQuery = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	let popoverEl = $state<HTMLDivElement | null>(null);
	let sheetEl = $state<HTMLDivElement | null>(null);
	let overlayEl = $state<HTMLDivElement | null>(null);

	$effect(() => {
		if (!mobileQuery.current || !sheetEl) return;
		const drag = sheetDrag(sheetEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => {
				if (!busy) onOpenChange(false);
			}
		});
		return () => drag.destroy();
	});

	function focusCancel(container: HTMLElement | null, e: Event) {
		const cancelBtn =
			container?.querySelector<HTMLButtonElement>('[data-confirm-cancel]') ??
			container?.querySelector<HTMLButtonElement>('button');
		if (cancelBtn) {
			e.preventDefault();
			cancelBtn.focus();
		}
	}

	function restoreTriggerFocus(e: Event) {
		if (returnFocusTo?.isConnected) {
			e.preventDefault();
			returnFocusTo.focus();
		}
	}

	const mobileTriggerProps = $derived<Record<string, unknown>>({
		onclick: () => onOpenChange(!open),
		'aria-expanded': open,
		'aria-haspopup': 'dialog'
	});
</script>

{#if mobileQuery.current}
	{#if trigger}
		{@render trigger({ props: mobileTriggerProps })}
	{/if}
	<Dialog.Root bind:open={() => open, onOpenChange}>
		<Dialog.Portal>
			<Dialog.Overlay
				bind:ref={overlayEl}
				class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out"
			/>
			<Dialog.Content
				bind:ref={sheetEl}
				data-confirm-sheet="true"
				aria-labelledby={titleId}
				aria-describedby={description ? `${titleId}-description` : undefined}
				escapeKeydownBehavior={busy ? 'ignore' : 'close'}
				interactOutsideBehavior={busy ? 'ignore' : 'close'}
				onOpenAutoFocus={(e) => focusCancel(sheetEl, e)}
				onCloseAutoFocus={restoreTriggerFocus}
				class={cn(
					'fixed inset-x-0 bottom-0 z-50 max-h-[85dvh] overflow-y-auto rounded-t-2xl border-t border-border-strong bg-surface p-4 text-fg-primary shadow-2xl outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down safe-pb',
					className
				)}
			>
				<div
					data-sheet-drag-handle
					aria-hidden="true"
					class="mx-auto -mt-1.5 mb-2.5 flex cursor-grab touch-none justify-center py-1.5 active:cursor-grabbing"
				>
					<div class="h-1 w-10 rounded-full bg-border-strong"></div>
				</div>
				<Confirmation
					{titleId}
					{title}
					{target}
					{targetMeta}
					{description}
					{descriptionTone}
					{confirmLabel}
					{busyLabel}
					{busy}
					{error}
					{holdToConfirm}
					{holdLabel}
					{holdDurationMs}
					oncancel={() => onOpenChange(false)}
					{onconfirm}
				/>
			</Dialog.Content>
		</Dialog.Portal>
	</Dialog.Root>
{:else}
	<Popover.Root bind:open={() => open, onOpenChange}>
		{#if trigger}
			<Popover.Trigger>
				{#snippet child({ props })}
					{@render trigger({ props })}
				{/snippet}
			</Popover.Trigger>
		{/if}
		<Popover.Portal>
			<Popover.Content
				bind:ref={popoverEl}
				customAnchor={trigger ? undefined : customAnchor}
				{side}
				{align}
				sideOffset={8}
				collisionPadding={12}
				escapeKeydownBehavior={busy ? 'ignore' : 'close'}
				interactOutsideBehavior={busy ? 'ignore' : 'close'}
				aria-labelledby={titleId}
				aria-describedby={description ? `${titleId}-description` : undefined}
				onOpenAutoFocus={(e) => focusCancel(popoverEl, e)}
				onCloseAutoFocus={trigger ? undefined : restoreTriggerFocus}
				class={cn(
					'miru-popover z-50 w-72 max-w-[calc(100vw-1.5rem)] rounded-2xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none',
					className
				)}
			>
				<Popover.Arrow class="text-surface" width={10} height={5} />
				<Confirmation
					{titleId}
					{title}
					{target}
					{targetMeta}
					{description}
					{descriptionTone}
					{confirmLabel}
					{busyLabel}
					{busy}
					{error}
					{holdToConfirm}
					{holdLabel}
					{holdDurationMs}
					oncancel={() => onOpenChange(false)}
					{onconfirm}
				/>
			</Popover.Content>
		</Popover.Portal>
	</Popover.Root>
{/if}
