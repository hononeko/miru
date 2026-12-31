<script lang="ts">
	import type { Snippet } from 'svelte';
	import { onDestroy } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import { createClipboardFeedback } from '$lib/clipboard.svelte';

	type Props = {
		command: string;
		copyLabel?: string;
		description: Snippet;
		useIconSwap?: boolean;
	};

	let { command, copyLabel = 'Copy CLI command', description, useIconSwap = false }: Props = $props();

	const clipboard = createClipboardFeedback<'cmd'>();
	let preEl = $state<HTMLPreElement | null>(null);
	const copied = $derived(clipboard.copiedKey === 'cmd');

	onDestroy(() => {
		clipboard.dispose();
	});

	async function handleCopy() {
		await clipboard.copy(
			'cmd',
			command,
			`${copyLabel} copied to clipboard.`,
			'Could not copy command automatically — select and copy it manually.'
		);
	}
</script>

<div class="flex min-w-0 flex-col gap-1.5">
	<div class="flex flex-wrap items-center justify-between gap-2 sm:gap-4">
		<p class="min-w-0 flex-1 text-fg-secondary text-pretty">
			{@render description()}
		</p>
		<Button
			variant="outline"
			size="sm"
			class="min-h-11 shrink-0 sm:min-h-8"
			onclick={() => void handleCopy()}
		>
			{#if useIconSwap}
				<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
					<span class="miru-icon-swap-layer" data-active={copied ? 'true' : 'false'}>
						<Check class="h-3.5 w-3.5 text-success" />
					</span>
					<span class="miru-icon-swap-layer" data-active={!copied ? 'true' : 'false'}>
						<Copy class="h-3.5 w-3.5" />
					</span>
				</span>
				<span>{copied ? 'Copied' : copyLabel}</span>
			{:else if copied}
				<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
				Copied
			{:else}
				<Copy class="h-3.5 w-3.5" aria-hidden="true" />
				{copyLabel}
			{/if}
		</Button>
	</div>
	<div class="relative rounded-lg bg-canvas">
		<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
		<pre
			bind:this={preEl}
			tabindex="0"
			role="region"
			aria-label={copyLabel}
			class="miru-overlay-scroll max-w-full overflow-x-auto rounded-lg px-3 py-2 font-mono text-xs text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		><code>{command}</code></pre>
		<OverlayScrollbar target={preEl} orientation="horizontal" alwaysVisible />
	</div>
	<span role="status" aria-live="polite" class="sr-only">
		{clipboard.announcement}
	</span>
	{#if clipboard.error}
		<p role="alert" class="text-xs text-danger">{clipboard.error}</p>
	{/if}
</div>
