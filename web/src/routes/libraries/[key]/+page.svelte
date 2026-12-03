<script lang="ts">
	import { page } from '$app/state';
	import Lock from '@lucide/svelte/icons/lock';
	import BackLink from '$components/ui/BackLink.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { LibraryStatsResponse, RecentMediaItemResponse } from '$api/types';
	import LibrarySectionDetail from '$components/miru/LibrarySectionDetail.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatBytes, formatCount } from '$lib/utils';

	interface LibrarySectionSnapshot {
		stats: LibraryStatsResponse;
		recentItems: RecentMediaItemResponse[];
	}

	function sameSectionKey(prevKey: string, nextKey: string): boolean {
		// libraries:section:<serverId>:<sectionKey>
		const prevIdx = prevKey.lastIndexOf(':');
		const nextIdx = nextKey.lastIndexOf(':');
		return prevIdx >= 0 && nextIdx >= 0 && prevKey.slice(prevIdx + 1) === nextKey.slice(nextIdx + 1);
	}

	const sectionKey = $derived(page.params.key ?? '');
	const requestedServerId = $derived(page.url.searchParams.get('serverId')?.trim() || null);
	const requestedTab = $derived<'overview' | 'hygiene'>(
		page.url.searchParams.get('tab') === 'hygiene' ? 'hygiene' : 'overview'
	);

	const sectionQuery = createMiruQuery<LibrarySectionSnapshot>(() => {
		const key = sectionKey;
		const sid = requestedServerId;
		return {
			key: key ? queryKeys.librarySection(key, sid) : null,
			enabled: !authStore.isUnlinkedUser && Boolean(key),
			keepPreviousData: sameSectionKey,
			clearOnError: true,
			fallbackError: 'Failed to load library section',
			fetcher: async (signal) => {
				const [sRes, rRes] = await Promise.all([
					api.GET('/api/v1/libraries/{id}/stats', {
						params: {
							path: { id: key },
							...(sid ? { query: { serverId: sid } } : {})
						},
						signal
					}),
					api.GET('/api/v1/libraries/{id}/recent', {
						params: {
							path: { id: key },
							query: {
								limit: 12,
								...(sid ? { serverId: sid } : {})
							}
						},
						signal
					})
				]);
				return {
					stats: unwrap(sRes),
					recentItems: unwrap(rRes).items
				};
			}
		};
	});

	const stats = $derived(sectionQuery.data?.stats ?? null);
	const recentItems = $derived(sectionQuery.data?.recentItems ?? []);
	const loading = $derived(sectionQuery.loading);
	const refreshing = $derived(sectionQuery.refreshing);
	const error = $derived(sectionQuery.error);
	const accessDenied = $derived(
		sectionQuery.errorObject instanceof MiruApiError &&
			(sectionQuery.errorObject.status === 403 || sectionQuery.errorObject.status === 404)
	);

	const sectionSubtitle = $derived.by(() => {
		if (!stats) return '';
		const sec = stats.section;
		const parts: string[] = [];
		switch (sec.sectionType.toLowerCase()) {
			case 'movie':
				parts.push(formatCount(sec.itemCount, 'movie', 'movies'));
				break;
			case 'show':
				parts.push(formatCount(sec.itemCount, 'show', 'shows'));
				if (sec.leafCount > 0) parts.push(formatCount(sec.leafCount, 'episode', 'episodes'));
				break;
			case 'artist':
				parts.push(formatCount(sec.itemCount, 'artist', 'artists'));
				if (sec.childCount > 0) parts.push(formatCount(sec.childCount, 'album', 'albums'));
				if (sec.leafCount > 0) parts.push(formatCount(sec.leafCount, 'track', 'tracks'));
				break;
			case 'photo':
				parts.push(formatCount(sec.itemCount, 'photo', 'photos'));
				break;
			default:
				parts.push(formatCount(sec.itemCount, 'item', 'items'));
				break;
		}
		parts.push(formatBytes(sec.totalSizeBytes));
		return parts.join(' · ');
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
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted shadow-xs dark:shadow-none">
			Loading library section…
		</div>
	{:else if accessDenied}
		<div role="alert">
			<EmptyState
				icon={Lock}
				title="Library access unavailable"
				description="This library section does not exist or is no longer shared with your account."
				action={{ label: 'Return to Libraries', href: '/libraries' }}
			/>
		</div>
	{:else if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if stats}
		<div class={cn('flex flex-col gap-5 transition-opacity duration-150', refreshing && 'opacity-65')}>
			<PageHeader
				title={stats.section.title}
				subtitle={sectionSubtitle}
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
		</div>
	{/if}
</div>
