<script lang="ts">
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Send from '@lucide/svelte/icons/send';
	import Button from '$components/ui/Button.svelte';

	type Props = {
		isEdit: boolean;
		createStep: 1 | 2 | 3;
		editEndpointOrAuthDirty: boolean;
		testSending: boolean;
		formSubmitting: boolean;
		onSendTest: () => void;
		onRequestClose: () => void;
		onGoBack: () => void;
		onGoNext: () => void;
	};

	let {
		isEdit,
		createStep,
		editEndpointOrAuthDirty,
		testSending,
		formSubmitting,
		onSendTest,
		onRequestClose,
		onGoBack,
		onGoNext
	}: Props = $props();
</script>

{#if isEdit}
	<Button
		type="button"
		variant="outline"
		size="sm"
		disabled={testSending || formSubmitting}
		onclick={onSendTest}
	>
		<Send class="h-3.5 w-3.5" />
		{testSending
			? 'Sending…'
			: editEndpointOrAuthDirty
				? 'Test Unsaved Draft'
				: 'Send Test'}
	</Button>

	<div class="flex items-center gap-2">
		<Button
			type="button"
			variant="ghost"
			size="sm"
			disabled={formSubmitting}
			onclick={onRequestClose}
		>
			Cancel
		</Button>
		<Button type="submit" variant="primary" size="sm" disabled={formSubmitting}>
			{formSubmitting ? 'Saving…' : 'Save Changes'}
		</Button>
	</div>
{:else if createStep === 1}
	<span class="font-mono text-xs tabular-nums text-fg-muted">Step 1 of 3</span>
	<div class="flex items-center gap-2">
		<Button type="button" variant="ghost" size="sm" onclick={onRequestClose}>
			Cancel
		</Button>
		<Button type="button" variant="primary" size="sm" onclick={onGoNext}>
			Continue
			<ArrowRight class="h-3.5 w-3.5" />
		</Button>
	</div>
{:else if createStep === 2}
	<Button type="button" variant="outline" size="sm" onclick={onGoBack}>
		<ArrowLeft class="h-3.5 w-3.5" />
		Back
	</Button>
	<div class="flex items-center gap-2">
		<Button type="button" variant="ghost" size="sm" onclick={onRequestClose}>
			Cancel
		</Button>
		<Button type="button" variant="primary" size="sm" onclick={onGoNext}>
			Continue
			<ArrowRight class="h-3.5 w-3.5" />
		</Button>
	</div>
{:else}
	<Button type="button" variant="outline" size="sm" onclick={onGoBack}>
		<ArrowLeft class="h-3.5 w-3.5" />
		Back
	</Button>
	<div class="flex flex-wrap items-center gap-2">
		<Button type="button" variant="ghost" size="sm" onclick={onRequestClose}>
			Cancel
		</Button>
		<Button
			type="button"
			variant="outline"
			size="sm"
			disabled={testSending || formSubmitting}
			onclick={onSendTest}
		>
			<Send class="h-3.5 w-3.5" />
			{testSending ? 'Sending…' : 'Send Test'}
		</Button>
		<Button type="submit" variant="primary" size="sm" disabled={formSubmitting}>
			{formSubmitting ? 'Creating…' : 'Create Webhook'}
		</Button>
	</div>
{/if}
