<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Popover } from 'bits-ui';
	import Button from './Button.svelte';
	import Confirmation from './Confirmation.svelte';

	/**
	 * A destructive action that cannot be undone: the trigger opens a confirmation anchored to it that names the
	 * target, says what happens, and confirms in the destructive style. Actions that can be reversed should not use it.
	 */
	type Props = {
		/** Unique per page; ties the popover to its title and description for screen readers */
		id: string;
		title: string;
		description: string;
		confirmLabel: string;
		busyLabel: string;
		/** Runs the action. Resolves to the reason when it did not work, which keeps the confirmation open. */
		onconfirm: () => Promise<string | null>;
		/** Accessible name of the trigger when its visible label is not specific enough */
		triggerLabel?: string;
		disabled?: boolean;
		class?: string;
		children: Snippet;
	};

	let {
		id,
		title,
		description,
		confirmLabel,
		busyLabel,
		onconfirm,
		triggerLabel,
		disabled = false,
		class: className = '',
		children
	}: Props = $props();

	const titleId = $derived(`confirm-${id}`);

	let open = $state(false);
	let busy = $state(false);
	let error = $state<string | null>(null);

	function handleOpenChange(next: boolean) {
		if (busy || (next && disabled)) return;
		open = next;
		error = null;
	}

	async function confirm() {
		// A second press can land before the button is disabled
		if (busy) return;
		busy = true;
		error = null;
		try {
			error = await onconfirm();
		} finally {
			busy = false;
		}
		if (error === null) open = false;
	}
</script>

<Popover.Root bind:open={() => open, handleOpenChange}>
	<Popover.Trigger>
		{#snippet child({ props })}
			<Button
				{...props}
				variant="destructive"
				size="sm"
				disabled={disabled || busy}
				class={className}
				aria-label={triggerLabel}
			>
				{@render children()}
			</Button>
		{/snippet}
	</Popover.Trigger>
	<Popover.Portal>
		<Popover.Content
			side="top"
			align="end"
			sideOffset={8}
			collisionPadding={12}
			aria-labelledby={titleId}
			aria-describedby={`${titleId}-description`}
			class="miru-popover z-50 w-72 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
		>
			<Popover.Arrow class="text-border-strong" width={10} height={5} />
			<Confirmation
				{titleId}
				{title}
				{description}
				{confirmLabel}
				{busyLabel}
				{busy}
				{error}
				oncancel={() => handleOpenChange(false)}
				onconfirm={confirm}
			/>
		</Popover.Content>
	</Popover.Portal>
</Popover.Root>
