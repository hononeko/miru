<script lang="ts">
	import type { Snippet } from 'svelte';
	import { onDestroy } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import Button from '$components/ui/Button.svelte';
	import { copyToClipboard } from '$lib/clipboard';

	type Props = {
		command: string;
		copyLabel?: string;
		description: Snippet;
		useIconSwap?: boolean;
	};

	let { command, copyLabel = 'Copy CLI command', description, useIconSwap = false }: Props = $props();

	let copied = $state(false);
	let timer: ReturnType<typeof setTimeout> | null = null;

	onDestroy(() => {
		if (timer) {
			clearTimeout(timer);
			timer = null;
		}
	});

	async function handleCopy() {
		if (await copyToClipboard(command)) {
			copied = true;
			if (timer) clearTimeout(timer);
			timer = setTimeout(() => {
				copied = false;
				timer = null;
			}, 2000);
		}
	}
</script>

<div class="flex min-w-0 flex-col gap-1.5">
	<div class="flex flex-wrap items-center justify-between gap-2">
		<p class="min-w-0 text-fg-secondary text-pretty">
			{@render description()}
		</p>
		<Button variant="outline" size="sm" class="shrink-0" onclick={handleCopy}>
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
				<Check class="h-3.5 w-3.5 text-success" />
				Copied
			{:else}
				<Copy class="h-3.5 w-3.5" />
				{copyLabel}
			{/if}
		</Button>
	</div>
	<pre class="max-w-full overflow-x-auto rounded-lg bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{command}</code></pre>
</div>
