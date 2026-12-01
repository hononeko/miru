<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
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
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatBytes, formatCount } from '$lib/utils';

	interface LibrarySectionSnapshot {
		stats: LibraryStatsResponse;
		recentItems: RecentMediaItemResponse[];
	}

	const sectionCacheKey = (key: string, serverId: string | null) =>
		`library:${serverId ?? 'default'}:${key}`;

	const sectionKey = $derived(page.params.key ?? '');
	const requestedServerId = $derived(page.url.searchParams.get('serverId')?.trim() || null);
	const requestedTab = $derived<'overview' | 'hygiene'>(
		page.url.searchParams.get('tab') === 'hygiene' ? 'hygiene' : 'overview'
	);

	let stats = $state<LibraryStatsResponse | null>(null);
	let recentItems = $state<RecentMediaItemResponse[]>([]);
	let loading = $state(true);
	let refreshing = $state(false);
	let accessDenied = $state(false);
	let error = $state<string | null>(null);

	const startSectionRequest = latestRequest();
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	onDestroy(clearRefreshTimer);

	async function loadSection(key: string, serverId: string | null) {
		if (!key) return;
		const isLatest = startSectionRequest();
		clearRefreshTimer();
		if (authStore.isUnlinkedUser) {
			stats = null;
			recentItems = [];
			loading = false;
			refreshing = false;
			accessDenied = false;
			error = null;
			return;
		}
		const cacheKey = sectionCacheKey(key, serverId);
		const cached = readRouteCache<LibrarySectionSnapshot>(cacheKey);
		if (cached) {
			stats = cached.stats;
			recentItems = cached.recentItems;
			loading = false;
		} else {
			loading = stats === null || stats.section.sectionKey !== key;
		}
		if (stats !== null && stats.section.sectionKey === key) {
			refreshTimer = setTimeout(() => {
				if (isLatest()) refreshing = true;
			}, 150);
		}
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
			if (!isLatest()) return;
			const nextStats = unwrap(sRes);
			const nextRecent = unwrap(rRes).items;
			stats = nextStats;
			recentItems = nextRecent;
			writeRouteCache<LibrarySectionSnapshot>(cacheKey, {
				stats: nextStats,
				recentItems: nextRecent
			});
		} catch (e) {
			if (!isLatest()) return;
			stats = null;
			recentItems = [];
			if (e instanceof MiruApiError && (e.status === 403 || e.status === 404)) {
				accessDenied = true;
				error = e.detail;
			} else {
				error = e instanceof MiruApiError ? e.detail : 'Failed to load library section';
			}
		} finally {
			if (isLatest()) {
				clearRefreshTimer();
				loading = false;
				refreshing = false;
			}
		}
	}

	$effect(() => {
		const key = sectionKey;
		const sid = requestedServerId;
		void authStore.isUnlinkedUser;
		untrack(() => {
			void loadSection(key, sid);
		});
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
		</div>
	{/if}
</div>
