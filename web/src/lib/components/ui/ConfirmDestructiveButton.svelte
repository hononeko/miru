<script lang="ts">
	import type { Snippet } from 'svelte';
	import { cn } from '$lib/utils';
	import Button from './Button.svelte';
	import ConfirmPopover from './ConfirmPopover.svelte';

	/**
	 * A destructive action confirmation anchored to its trigger (popover on desktop,
	 * dimmed bottom sheet on `< md` mobile).
	 * Tier 1 (reversible config): default two-step Cancel / Confirm (`holdToConfirm={false}`).
	 * Tier 2 (irreversible entity deletion): opt-in `holdToConfirm` with click-twice accessible fallback
	 * and automatic reduced-motion fallback to the classic Cancel / Confirm buttons.
	 */
	type Props = {
		/** Unique per page; ties the overlay to its title and description for screen readers */
		id: string;
		title: string;
		/** Optional monospace identifier (e.g. filename or key prefix) for fast target verification */
		target?: string | null;
		targetMeta?: string | null;
		description: string;
		confirmLabel: string;
		busyLabel: string;
		/** Runs the action. Resolves to the reason when it did not work, which keeps the confirmation open. */
		onconfirm: () => Promise<string | null>;
		/** Accessible name of the trigger when its visible label is not specific enough */
		triggerLabel?: string;
		/** Keep the resting trigger visually neutral (outline) and shift to danger on hover, focus, or when open. */
		quiet?: boolean;
		/** Opt-in hold-to-confirm for irreversible Tier-2 destructive actions (default false) */
		holdToConfirm?: boolean;
		holdLabel?: string;
		holdDurationMs?: number;
		disabled?: boolean;
		class?: string;
		children: Snippet;
	};

	let {
		id,
		title,
		target = null,
		targetMeta = null,
		description,
		confirmLabel,
		busyLabel,
		onconfirm,
		triggerLabel,
		quiet = false,
		holdToConfirm = false,
		holdLabel,
		holdDurationMs,
		disabled = false,
		class: className = '',
		children
	}: Props = $props();

	const titleId = $derived(`confirm-${id}`);

	let triggerEl = $state<HTMLButtonElement | null>(null);
	let open = $state(false);
	let busy = $state(false);
	let error = $state<string | null>(null);

	function handleOpenChange(next: boolean) {
		if (busy || (next && disabled)) return;
		open = next;
		error = null;
	}

	async function confirm() {
		// A second press can land before the button is locked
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
		if (error === null) open = false;
	}
</script>

<ConfirmPopover
	bind:open={() => open, handleOpenChange}
	onOpenChange={handleOpenChange}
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
	onconfirm={confirm}
	returnFocusTo={triggerEl}
>
	{#snippet trigger({ props })}
		<Button
			{...props}
			bind:ref={triggerEl}
			variant={quiet ? 'outline' : 'destructive'}
			size="sm"
			disabled={disabled || busy}
			class={cn(
				'min-h-11 min-w-11 md:min-h-0 md:min-w-0',
				quiet &&
					'text-fg-secondary hover:border-danger/45 hover:bg-danger-soft hover:text-danger focus-visible:border-danger/45 focus-visible:bg-danger-soft focus-visible:text-danger data-[state=open]:border-danger/45 data-[state=open]:bg-danger-soft data-[state=open]:text-danger',
				className
			)}
			aria-label={triggerLabel}
		>
			{@render children()}
		</Button>
	{/snippet}
</ConfirmPopover>
