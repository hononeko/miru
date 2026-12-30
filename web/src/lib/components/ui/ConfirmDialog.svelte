<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Dialog } from 'bits-ui';
	import { sheetDrag } from '$lib/actions/sheetDrag';
	import Confirmation from './Confirmation.svelte';

	/**
	 * Controlled modal confirmation for destructive or caution-worthy actions launched from
	 * an overflow menu, card action, or sheet (where an anchored popover trigger unmounts or would clip).
	 */
	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		/** Unique per page; ties the dialog to its title and description for screen readers */
		id: string;
		title: string;
		/** Visual tone: `destructive` uses danger CTA; `warning` uses calm primary CTA for reversible-with-side-effects actions */
		tone?: 'destructive' | 'warning';
		target?: string | null;
		targetMeta?: string | null;
		/** Optional custom non-monospace target display slot */
		targetContent?: Snippet;
		description?: string;
		/** Optional structured body slot (e.g., scannable bulleted impact list) */
		details?: Snippet;
		confirmLabel: string;
		busyLabel: string;
		/** Opt-in hold-to-confirm for irreversible Tier-2 destructive actions (default false) */
		holdToConfirm?: boolean;
		holdLabel?: string;
		holdDurationMs?: number;
		/** Runs the action. Resolves to the reason when it did not work, which keeps the dialog open. */
		onconfirm: () => Promise<string | null>;
		/** Optional trigger element to return focus to when the confirmation is cancelled */
		returnFocusTo?: HTMLElement | null;
		/** When true, skips returning focus to `returnFocusTo` after a successful confirmation (e.g. when a newly revealed banner takes focus) */
		skipReturnFocusOnConfirm?: boolean;
		/** Optional callback invoked during `onCloseAutoFocus` when `skipReturnFocusOnConfirm` prevented default focus restoration */
		onConfirmCloseAutoFocus?: () => void;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		id,
		title,
		tone = 'destructive',
		target = null,
		targetMeta = null,
		targetContent,
		description,
		details,
		confirmLabel,
		busyLabel,
		holdToConfirm = false,
		holdLabel,
		holdDurationMs,
		onconfirm,
		returnFocusTo = null,
		skipReturnFocusOnConfirm = false,
		onConfirmCloseAutoFocus
	}: Props = $props();

	const titleId = $derived(`confirm-dialog-${id}`);

	let contentEl = $state<HTMLDivElement | null>(null);
	let overlayEl = $state<HTMLDivElement | null>(null);
	let busy = $state(false);
	let confirmed = false;
	let error = $state<string | null>(null);

	$effect(() => {
		if (!contentEl) return;
		const drag = sheetDrag(contentEl, {
			getOverlay: () => overlayEl,
			onDismiss: () => {
				if (!busy) handleOpenChange(false);
			}
		});
		return () => drag.destroy();
	});

	$effect(() => {
		if (open) {
			confirmed = false;
		} else {
			error = null;
		}
	});

	function handleOpenChange(next: boolean) {
		if (busy) return;
		error = null;
		onOpenChange(next);
	}

	async function confirm() {
		if (busy) return;
		busy = true;
		error = null;
		try {
			error = await onconfirm();
		} catch (err) {
			error = err instanceof Error && err.message ? err.message : 'Action failed. Please try again.';
		} finally {
			busy = false;
		}
		if (error === null) {
			confirmed = true;
			onOpenChange(false);
		}
	}
</script>

<Dialog.Root bind:open={() => open, handleOpenChange}>
	<Dialog.Portal>
		<Dialog.Overlay
			bind:ref={overlayEl}
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={contentEl}
			aria-labelledby={titleId}
			aria-describedby={description || details ? `${titleId}-description` : undefined}
			escapeKeydownBehavior={busy ? 'ignore' : 'close'}
			interactOutsideBehavior={busy ? 'ignore' : 'close'}
			onOpenAutoFocus={(e) => {
				const cancelBtn =
					contentEl?.querySelector<HTMLButtonElement>('[data-confirm-cancel]') ??
					contentEl?.querySelector<HTMLButtonElement>('button');
				if (cancelBtn) {
					e.preventDefault();
					cancelBtn.focus();
				}
			}}
			onCloseAutoFocus={(e) => {
				if (confirmed && skipReturnFocusOnConfirm) {
					e.preventDefault();
					onConfirmCloseAutoFocus?.();
					return;
				}
				if (returnFocusTo?.isConnected) {
					e.preventDefault();
					returnFocusTo.focus();
				}
			}}
			class="fixed inset-x-0 bottom-0 z-50 w-full rounded-t-2xl border-t border-border-strong bg-surface px-5 pt-4 pb-5 safe-pb text-fg-primary shadow-2xl outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:w-[min(26rem,calc(100vw-2rem))] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:p-5 md:data-[state=open]:animate-popover-in md:data-[state=closed]:animate-fade-out"
		>
			<div
				data-sheet-drag-handle
				aria-hidden="true"
				class="mx-auto -mt-1.5 mb-2.5 flex cursor-grab touch-none justify-center py-1.5 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-border-strong"></div>
			</div>
			<Confirmation
				{titleId}
				{title}
				heading
				{tone}
				{target}
				{targetMeta}
				{targetContent}
				{description}
				{details}
				{confirmLabel}
				{busyLabel}
				{busy}
				{error}
				{holdToConfirm}
				{holdLabel}
				{holdDurationMs}
				oncancel={() => handleOpenChange(false)}
				onconfirm={confirm}
			/>
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
