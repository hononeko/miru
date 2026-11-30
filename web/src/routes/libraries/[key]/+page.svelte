<script lang="ts">
	import { page } from '$app/state';
	import Lock from '@lucide/svelte/icons/lock';
	import BackLink from '$components/ui/BackLink.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { LibraryStatsResponse, RecentMediaItemResponse } from '$api/types';
	import LibrarySectionDetail from '$components/miru/LibrarySectionDetail.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { formatBytes, formatCount } from '$lib/utils';

	const sectionKey = $derived(page.params.key ?? '');
	const requestedServerId = $derived(page.url.searchParams.get('serverId')?.trim() || null);
	const requestedTab = $derived<'overview' | 'hygiene'>(
		page.url.searchParams.get('tab') === 'hygiene' ? 'hygiene' : 'overview'
	);

	let stats = $state<LibraryStatsResponse | null>(null);
	let recentItems = $state<RecentMediaItemResponse[]>([]);
	let loading = $state(true);
	let accessDenied = $state(false);
	let error = $state<string | null>(null);

	async function loadSection(key: string, serverId: string | null) {
		if (!key) return;
		if (authStore.isUnlinkedUser) {
			stats = null;
			recentItems = [];
			loading = false;
			accessDenied = false;
			error = null;
			return;
		}
		loading = true;
		accessDenied = false;
		error = null;
		try {
			const [sRes, rRes] = await Promise.all([
				api.GET('/api/v1/libraries/{id}/stats', {
					params: {
						path: { id: key },
						...(serverId ? { query: { serverId } } : {})
					}
				}),
				api.GET('/api/v1/libraries/{id}/recent', {
					params: {
						path: { id: key },
						query: {
							limit: 12,
							...(serverId ? { serverId } : {})
						}
					}
				})
			]);
			stats = unwrap(sRes);
			recentItems = unwrap(rRes).items;
		} catch (e) {
			stats = null;
			recentItems = [];
			if (e instanceof MiruApiError && (e.status === 403 || e.status === 404)) {
				accessDenied = true;
				error = e.detail;
			} else {
				error = e instanceof MiruApiError ? e.detail : 'Failed to load library section';
			}
		} finally {
			loading = false;
		}
	}

	$effect(() => {
		void loadSection(sectionKey, requestedServerId);
	});
</script>

<svelte:head>
	<title>{stats ? `${stats.section.title} · Libraries · Miru` : 'Library · Miru'}</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<!-- Above every state, so the way back is there while loading or when access is denied -->
	<BackLink href="/libraries" label="Libraries" />

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="shared libraries" />
	{:else if loading && !stats}
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted">
			Loading library section…
		</div>
	{:else if accessDenied}
		<div
			role="alert"
			class="flex flex-col items-center justify-center gap-3 rounded-xl border border-dashed border-border-strong bg-surface/60 px-6 py-12 text-center"
		>
			<div class="flex h-12 w-12 items-center justify-center rounded-full bg-elevated text-danger">
				<Lock class="h-5 w-5" />
			</div>
			<div class="flex max-w-md flex-col gap-1">
				<h1 class="font-heading text-base font-semibold text-fg-primary">
					Library access unavailable
				</h1>
				<p class="text-xs text-fg-secondary">
					This library section does not exist or is no longer shared with your account.
				</p>
			</div>
			<a
				href="/libraries"
				class="inline-flex items-center gap-1.5 rounded-lg bg-primary px-3 py-1.5 font-heading text-xs font-semibold text-primary-fg hover:bg-primary/85"
			>
				Return to Libraries
			</a>
		</div>
	{:else if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if stats}
		<PageHeader
			title={stats.section.title}
			subtitle={`${formatCount(stats.section.itemCount, 'item', 'items')} · ${formatBytes(stats.section.totalSizeBytes)}`}
		>
			{#snippet badges()}
				{#if serversStore.hasMultipleServers || serversStore.isDisconnected(stats!.section.serverId)}
					<ServerBadge
						serverId={stats!.section.serverId}
						serverType={stats!.section.serverType}
						serverName={stats!.section.serverName}
					/>
				{/if}
			{/snippet}
		</PageHeader>

		<LibrarySectionDetail {stats} {recentItems} loadingSection={loading} initialTab={requestedTab} />
	{/if}
</div>
