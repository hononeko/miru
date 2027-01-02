<script lang="ts">
	import { onDestroy } from 'svelte';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import Link2 from '@lucide/svelte/icons/link-2';
	import User from '@lucide/svelte/icons/user';
	import { api, unwrap } from '$api/client';
	import type { SelfLinkOptionsResponse } from '$api/types';
	import SelfLinkMediaServerModal from '$components/miru/SelfLinkMediaServerModal.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { canUseSelfServiceLinking } from '$lib/selfLinking';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';

	type Props = {
		context: string;
		username?: string | null;
	};

	let { context, username = null }: Props = $props();

	let copied = $state(false);
	let copiedTimer: ReturnType<typeof setTimeout> | null = null;
	let selfLinkModalOpen = $state(false);

	const selfLinkOptionsQuery = createMiruQuery<SelfLinkOptionsResponse>(() => ({
		key: queryKeys.selfLinkOptions(),
		enabled: canUseSelfServiceLinking(authStore),
		allowUnlinked: true,
		cache: false,
		fetcher: (signal) =>
			api.GET('/api/v1/auth/me/media-links/options', { signal }).then(unwrap)
	}));

	const selfLinkServers = $derived(
		!selfLinkOptionsQuery.data?.selfLinkLocked &&
			Array.isArray(selfLinkOptionsQuery.data?.servers)
			? selfLinkOptionsQuery.data.servers
			: []
	);
	const canSelfLink = $derived(selfLinkServers.length > 0);

	const resolvedUsername = $derived((username ?? authStore.principal?.username ?? '').trim());
	const description = $derived.by(() => {
		if (canSelfLink) {
			return `Verify and link a media server profile so your ${context} can appear here. An administrator can still help with other servers or Plex Managed Home profiles.`;
		}
		return resolvedUsername
			? `Ask your server administrator to link your media server profile to @${resolvedUsername} so your ${context} can appear here.`
			: `Ask your server administrator to link your media server profile so your ${context} can appear here.`;
	});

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
		{#if canSelfLink}
			<Button
				type="button"
				variant="primary"
				size="sm"
				class="min-h-11 sm:min-h-8"
				onclick={() => (selfLinkModalOpen = true)}
			>
				<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
				Link a media server
			</Button>
		{/if}
		<a
			href="/profile"
			class={cn(
				buttonVariants({ variant: canSelfLink ? 'outline' : 'primary', size: 'sm' }),
				'min-h-11 sm:min-h-8'
			)}
		>
			<User class="h-3.5 w-3.5" aria-hidden="true" />
			Go to Profile
		</a>
		{#if resolvedUsername}
			<Button
				type="button"
				variant={canSelfLink ? 'ghost' : 'outline'}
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

{#if canUseSelfServiceLinking(authStore)}
	<SelfLinkMediaServerModal bind:open={selfLinkModalOpen} options={selfLinkServers} />
{/if}
