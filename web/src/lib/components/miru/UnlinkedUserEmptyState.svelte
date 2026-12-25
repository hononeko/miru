<script lang="ts">
	import { onDestroy } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import Link2 from '@lucide/svelte/icons/link-2';
	import User from '@lucide/svelte/icons/user';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		context: string;
		username?: string | null;
	};

	let { context, username = null }: Props = $props();

	let copied = $state(false);
	let copiedTimer: ReturnType<typeof setTimeout> | null = null;

	const resolvedUsername = $derived((username ?? authStore.principal?.username ?? '').trim());
	const description = $derived(
		resolvedUsername
			? `Ask your server administrator to link your media server profile to @${resolvedUsername} so your ${context} can appear here.`
			: `Ask your server administrator to link your media server profile so your ${context} can appear here.`
	);

	async function handleCopyUsername() {
		if (!resolvedUsername) return;
		const ok = await copyToClipboard(`@${resolvedUsername}`);
		if (!ok) return;
		copied = true;
		if (copiedTimer) clearTimeout(copiedTimer);
		copiedTimer = setTimeout(() => {
			copied = false;
			copiedTimer = null;
		}, 2500);
	}

	onDestroy(() => {
		if (copiedTimer) clearTimeout(copiedTimer);
	});
</script>

<div
	role="status"
	data-testid="empty-state"
	class="flex flex-col items-center justify-center gap-2 rounded-xl border border-dashed border-border-strong bg-surface/60 px-6 py-12 text-center"
>
	<div class="flex h-11 w-11 items-center justify-center rounded-full bg-elevated text-accent-hi">
		<Link2 class="h-5 w-5" aria-hidden="true" />
	</div>
	<p class="font-heading text-sm font-semibold text-balance text-fg-primary">
		No media user linked to your account
	</p>
	<p class="max-w-sm text-xs text-pretty text-fg-secondary">
		{description}
	</p>
	<div class="mt-2 flex flex-wrap items-center justify-center gap-2">
		<a
			href="/profile"
			class={cn(buttonVariants({ variant: 'primary', size: 'sm' }), 'min-h-11 sm:min-h-8')}
		>
			<User class="h-3.5 w-3.5" aria-hidden="true" />
			Go to Profile
		</a>
		{#if resolvedUsername}
			<Button
				type="button"
				variant="outline"
				size="sm"
				class="min-h-11 sm:min-h-8"
				onclick={() => void handleCopyUsername()}
			>
				<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
					<span class="miru-icon-swap-layer" data-active={copied ? 'true' : 'false'}>
						<Check class="h-3.5 w-3.5 text-success" />
					</span>
					<span class="miru-icon-swap-layer" data-active={!copied ? 'true' : 'false'}>
						<Copy class="h-3.5 w-3.5" />
					</span>
				</span>
				<span class={copied ? 'text-success' : ''}>
					{copied ? `Copied @${resolvedUsername}` : `Copy @${resolvedUsername}`}
				</span>
			</Button>
		{/if}
	</div>
</div>
