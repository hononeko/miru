<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Lock from '@lucide/svelte/icons/lock';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import User from '@lucide/svelte/icons/user';
	import { api, unwrap } from '$api/client';
	import type { ConfirmSelfLinkResponse, SelfLinkOptionsResponse } from '$api/types';
	import SelfLinkMediaServerModal from '$components/miru/SelfLinkMediaServerModal.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { canUseSelfServiceLinking } from '$lib/selfLinking';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type Props = {
		context: string;
		username?: string | null;
	};

	let { context, username = null }: Props = $props();

	let copied = $state(false);
	let copyFailed = $state(false);
	let copyAnnouncement = $state('');
	let lastCopyAnnouncement = '';
	let copiedTimer: ReturnType<typeof setTimeout> | null = null;
	let selfLinkModalOpen = $state(false);

	const canQueryOptions = $derived(canUseSelfServiceLinking(authStore));

	const selfLinkOptionsQuery = createMiruQuery<SelfLinkOptionsResponse>(() => ({
		key: queryKeys.selfLinkOptions(),
		enabled: canQueryOptions,
		allowUnlinked: true,
		cache: false,
		fallbackError: 'Couldn’t check self-service linking availability.',
		fetcher: (signal) =>
			api.GET('/api/v1/auth/me/media-links/options', { signal }).then(unwrap)
	}));

	const optionsLoading = $derived(
		canQueryOptions && selfLinkOptionsQuery.loading && !selfLinkOptionsQuery.hasLoaded
	);
	const selfLinkLocked = $derived(Boolean(selfLinkOptionsQuery.data?.selfLinkLocked));
	const selfLinkServers = $derived(
		!selfLinkLocked && Array.isArray(selfLinkOptionsQuery.data?.servers)
			? selfLinkOptionsQuery.data.servers
			: []
	);
	const canSelfLink = $derived(selfLinkServers.length > 0);

	const resolvedUsername = $derived((username ?? authStore.principal?.username ?? '').trim());
	const description = $derived.by(() => {
		if (canSelfLink) {
			return `Verify and link a media server profile so your ${context} can appear here. An administrator can still help with other servers or Plex Managed Home profiles.`;
		}
		if (selfLinkLocked) {
			return resolvedUsername
				? `Self-service account linking is locked for @${resolvedUsername} by an administrator. Ask your server administrator to link your media server profile so your ${context} can appear here.`
				: `Self-service account linking is locked for your account by an administrator. Ask your server administrator to link your media server profile so your ${context} can appear here.`;
		}
		return resolvedUsername
			? `Ask your server administrator to link your media server profile to @${resolvedUsername} so your ${context} can appear here.`
			: `Ask your server administrator to link your media server profile so your ${context} can appear here.`;
	});

	function announceCopy(message: string) {
		const next = message === lastCopyAnnouncement ? `${message}\u00A0` : message;
		lastCopyAnnouncement = message;
		copyAnnouncement = next;
	}

	async function handleCopyUsername() {
		if (!resolvedUsername) return;
		const ok = await copyToClipboard(`@${resolvedUsername}`);
		if (copiedTimer) clearTimeout(copiedTimer);
		if (!ok) {
			copied = false;
			copyFailed = true;
			announceCopy('Copy failed');
			return;
		}
		copyFailed = false;
		copied = true;
		announceCopy(`Copied @${resolvedUsername}`);
		copiedTimer = setTimeout(() => {
			copied = false;
			copiedTimer = null;
		}, 2500);
	}

	function handleSelfLinked(result: ConfirmSelfLinkResponse, serverName: string | null) {
		const resolvedServerName =
			serverName ??
			selfLinkServers.find((s) => s.serverId === result.serverId)?.serverName ??
			serversStore.byId(result.serverId)?.name ??
			'your media server';
		toastsStore.push({
			tone: 'success',
			title: 'Media account linked',
			detail: `Linked ${result.displayName || result.username} on ${resolvedServerName}.`,
			dedupeKey: `self-link:${result.serverId}:${result.mediaUserId}`
		});
	}

	onDestroy(() => {
		if (copiedTimer) clearTimeout(copiedTimer);
	});
</script>

<div
	data-testid="empty-state"
	class="flex flex-col items-center justify-center gap-2 rounded-xl border border-dashed border-border-strong bg-surface/60 px-6 py-12 text-center"
>
	<span role="status" aria-live="polite" class="sr-only">{copyAnnouncement}</span>

	<div class="flex h-11 w-11 items-center justify-center rounded-full bg-elevated text-accent-hi">
		{#if selfLinkLocked}
			<Lock class="h-5 w-5" aria-hidden="true" />
		{:else}
			<Link2 class="h-5 w-5" aria-hidden="true" />
		{/if}
	</div>
	<p class="font-heading text-sm font-semibold text-balance text-fg-primary">
		No media user linked to your account
	</p>

	{#if optionsLoading}
		<div role="status" aria-busy="true" class="mt-1 flex w-full max-w-sm flex-col items-center gap-2">
			<span class="sr-only">Checking available media servers…</span>
			<Skeleton tone="muted" class="h-3.5 w-64 max-w-full" />
			<Skeleton tone="muted" class="h-3.5 w-48 max-w-full" />
			<Skeleton rounded="lg" class="mt-2 h-9 w-40" />
		</div>
	{:else}
		<p class="max-w-sm text-xs text-pretty text-fg-secondary">
			{description}
		</p>

		{#if selfLinkOptionsQuery.error && !selfLinkOptionsQuery.data}
			<div
				role="alert"
				class="mt-1 flex flex-wrap items-center justify-center gap-2 rounded-lg border border-danger/40 bg-danger-soft px-3 py-2 text-xs text-danger"
			>
				<AlertTriangle class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span class="text-pretty">{selfLinkOptionsQuery.error}</span>
				<Button
					type="button"
					variant="outline"
					size="sm"
					class="min-h-11 sm:min-h-7"
					onclick={() => void selfLinkOptionsQuery.refetch()}
				>
					<RefreshCw class="h-3 w-3" aria-hidden="true" />
					Retry
				</Button>
			</div>
		{/if}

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
			{:else}
				<a
					href="/profile"
					class={cn(buttonVariants({ variant: 'primary', size: 'sm' }), 'min-h-11 sm:min-h-8')}
				>
					<User class="h-3.5 w-3.5" aria-hidden="true" />
					Go to Profile
				</a>
			{/if}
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

		{#if copyFailed && resolvedUsername}
			<p class="mt-1 text-xs text-fg-muted text-pretty">
				Couldn’t copy automatically — share <strong class="font-medium text-fg-primary">@{resolvedUsername}</strong> with your administrator.
			</p>
		{/if}
	{/if}
</div>

{#if canQueryOptions}
	<SelfLinkMediaServerModal
		bind:open={selfLinkModalOpen}
		options={selfLinkServers}
		onlinked={handleSelfLinked}
	/>
{/if}
