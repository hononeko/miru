<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Button from './Button.svelte';

	type Props = {
		titleId: string;
		title: string;
		description?: string;
		descriptionTone?: 'default' | 'warning';
		confirmLabel: string;
		busyLabel: string;
		busy: boolean;
		/** Why confirming it did not work */
		error?: string | null;
		oncancel: () => void;
		onconfirm: () => void;
	};

	let {
		titleId,
		title,
		description,
		descriptionTone = 'default',
		confirmLabel,
		busyLabel,
		busy,
		error = null,
		oncancel,
		onconfirm
	}: Props = $props();
</script>

<div class="flex flex-wrap items-center justify-between gap-x-4 gap-y-2.5">
	<div class="min-w-0">
		<p id={titleId} class="font-heading text-xs font-semibold text-fg-primary [overflow-wrap:anywhere]">{title}</p>
		{#if description}
			{#if descriptionTone === 'warning'}
				<p
					id={`${titleId}-description`}
					class="mt-1 inline-flex items-start gap-1.5 text-xs font-medium text-pretty text-warning"
				>
					<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
					<span>{description}</span>
				</p>
			{:else}
				<p id={`${titleId}-description`} class="mt-0.5 text-xs text-pretty text-fg-secondary">{description}</p>
			{/if}
		{/if}
		{#if error}
			<p role="alert" class="mt-1.5 text-xs text-danger">{error}</p>
		{/if}
	</div>
	<div class="ml-auto flex items-center gap-2">
		<Button variant="ghost" size="sm" disabled={busy} onclick={oncancel}>Cancel</Button>
		<Button variant="destructive" size="sm" disabled={busy} onclick={onconfirm}>
			{busy ? busyLabel : confirmLabel}
		</Button>
	</div>
</div>
