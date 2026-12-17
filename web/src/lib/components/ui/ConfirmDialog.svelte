<script lang="ts">
	import { Dialog } from 'bits-ui';
	import Confirmation from './Confirmation.svelte';

	/**
	 * Controlled modal confirmation for destructive actions launched from an overflow menu
	 * or sheet (where an anchored popover trigger unmounts or would clip).
	 */
	type Props = {
		open: boolean;
		onOpenChange: (open: boolean) => void;
		/** Unique per page; ties the dialog to its title and description for screen readers */
		id: string;
		title: string;
		target?: string | null;
		targetMeta?: string | null;
		description: string;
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
	};

	let {
		open = $bindable(false),
		onOpenChange,
		id,
		title,
		target = null,
		targetMeta = null,
		description,
		confirmLabel,
		busyLabel,
		holdToConfirm = false,
		holdLabel,
		holdDurationMs,
		onconfirm,
		returnFocusTo = null
	}: Props = $props();

	const titleId = $derived(`confirm-dialog-${id}`);

	let contentEl = $state<HTMLDivElement | null>(null);
	let busy = $state(false);
	let error = $state<string | null>(null);

	$effect(() => {
		if (!open) {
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
			onOpenChange(false);
		}
	}
</script>

<Dialog.Root bind:open={() => open, handleOpenChange}>
	<Dialog.Portal>
		<Dialog.Overlay
			class="miru-modal-backdrop fixed inset-0 z-50 data-[state=open]:animate-fade-in data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={contentEl}
			aria-labelledby={titleId}
			aria-describedby={description ? `${titleId}-description` : undefined}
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
				if (returnFocusTo?.isConnected) {
					e.preventDefault();
					returnFocusTo.focus();
				}
			}}
			class="fixed top-1/2 left-1/2 z-50 w-[min(26rem,calc(100vw-2rem))] -translate-x-1/2 -translate-y-1/2 rounded-2xl border border-border-strong bg-surface p-3 text-fg-primary shadow-2xl outline-none data-[state=open]:animate-popover-in"
		>
			<Confirmation
				{titleId}
				{title}
				{target}
				{targetMeta}
				{description}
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
