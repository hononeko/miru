<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import Link2 from '@lucide/svelte/icons/link-2';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { LibrarySectionResponse, PlexConnectionStatus } from '$api/types';
	import Tag from '$components/ui/Tag.svelte';
	import Button from '$components/ui/Button.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import UnlinkedUserEmptyState from '$components/miru/UnlinkedUserEmptyState.svelte';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatBytes, formatCount, formatDurationSec } from '$lib/utils';

	const librariesCacheKey = (serverId: string | null) => `libraries:${serverId ?? 'all'}`;
	const initialLibraries = readRouteCache<LibrarySectionResponse[]>(librariesCacheKey(null));

	let libraries = $state<LibrarySectionResponse[]>(initialLibraries ?? []);
	let selectedServerId = $state<string | null>(null);
	let loadedServerId = $state<string | null>(null);
	let loadingList = $state(initialLibraries === null);
	let hasLoaded = $state(initialLibraries !== null);
	let refreshing = $state(false);
	let syncing = $state(false);
	let syncNotice = $state<string | null>(null);
	let error = $state<string | null>(null);
	let plexStatus = $state<PlexConnectionStatus | null>(readRouteCache<PlexConnectionStatus>('live:plexStatus'));

	const startLibrariesRequest = latestRequest();
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	onDestroy(clearRefreshTimer);

	function libraryKey(lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>): string {
		return `${lib.serverId}:${lib.sectionKey}`;
	}

	function libraryHref(lib: Pick<LibrarySectionResponse, 'serverId' | 'sectionKey'>): string {
		const base = `/libraries/${encodeURIComponent(lib.sectionKey)}`;
		const sid = lib.serverId?.trim();
		return sid ? `${base}?serverId=${encodeURIComponent(sid)}` : base;
	}

	$effect(() => {
		if (authStore.isAdmin) {
			void api.GET('/api/v1/admin/plex/status').then((res) => {
				if (res.data) {
					plexStatus = res.data;
					writeRouteCache('live:plexStatus', res.data);
				}
			}).catch(() => {});
		}
	});

	async function loadLibraries(serverFilter: string | null = selectedServerId) {
		const isLatest = startLibrariesRequest();
		clearRefreshTimer();
		if (authStore.isUnlinkedUser) {
			libraries = [];
			error = null;
			loadingList = false;
			refreshing = false;
			hasLoaded = true;
			return;
		}
		const key = librariesCacheKey(serverFilter);
		const cached = readRouteCache<LibrarySectionResponse[]>(key);
		if (cached && serverFilter !== loadedServerId) {
			libraries = cached;
			loadedServerId = serverFilter;
			hasLoaded = true;
			loadingList = false;
		} else if (!hasLoaded) {
			loadingList = true;
		}
		error = null;
		if (hasLoaded) {
			refreshTimer = setTimeout(() => {
				if (isLatest()) refreshing = true;
			}, 150);
		}
		try {
			const res = unwrap(
				await api.GET('/api/v1/libraries', serverFilter ? { params: { query: { serverId: serverFilter } } } : undefined)
			);
			if (!isLatest()) return;
			libraries = res.libraries;
			loadedServerId = serverFilter;
			hasLoaded = true;
			writeRouteCache(key, res.libraries);
		} catch (e) {
			if (!isLatest()) return;
			error = e instanceof MiruApiError ? e.detail : 'Failed to load library sections';
		} finally {
			if (isLatest()) {
				clearRefreshTimer();
				loadingList = false;
				refreshing = false;
			}
		}
	}

	async function triggerSync() {
		if (syncing) return;
		syncing = true;
		syncNotice = null;
		error = null;
		try {
			const summary = unwrap(
				await api.POST('/api/v1/libraries/sync', {
					params: {
						query: {
							deep: true,
							...(selectedServerId ? { serverId: selectedServerId } : {})
						}
					}
				})
			);
			syncNotice = `Synced ${formatCount(summary.syncedSections, 'section', 'sections')} (${formatCount(summary.totalItemsSynced, 'item', 'items')})`;
			await loadLibraries(selectedServerId);
		} catch (e) {
			error = e instanceof MiruApiError ? e.detail : 'Library sync failed';
		} finally {
			syncing = false;
		}
	}

	onMount(() => {
		void loadLibraries(selectedServerId);
	});

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
			void loadLibraries(null);
		}
	});

	const totalBytes = $derived(libraries.reduce((sum, l) => sum + l.totalSizeBytes, 0));
	const latestSync = $derived.by(() => {
		const times = libraries.map((l) => l.lastSyncedAtMs ?? 0).filter((t) => t > 0);
		return times.length > 0 ? Math.max(...times) : null;
	});
</script>

<svelte:head>
	<title>Libraries · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		title="Libraries"
		subtitle={hasLoaded
			? `${formatCount(libraries.length, 'section', 'sections')} · ${formatBytes(totalBytes)} total storage`
			: 'Synced library sections & storage totals'}
	>
		{#snippet actions()}
			{#if latestSync}
				<span class="hidden text-xs text-fg-muted sm:inline">
					Last synced <Timestamp at={latestSync} />
				</span>
			{/if}
			{#if authStore.isAdmin}
				<Button variant="primary" size="md" disabled={syncing} onclick={triggerSync}>
					<RefreshCw class={cn('h-3.5 w-3.5', syncing && 'animate-spin')} />
					{syncing ? 'Syncing…' : 'Sync Libraries'}
				</Button>
			{/if}
		{/snippet}
	</PageHeader>

	<ServerFilterBar
		{selectedServerId}
		onchange={(serverId) => {
			if (serverId === selectedServerId) return;
			selectedServerId = serverId;
			void loadLibraries(serverId);
		}}
	/>

	{#if authStore.isAdmin && plexStatus?.credentialSource === 'NOT_CONFIGURED' && !serversStore.servers.some((s) => s.configured)}
		<div class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-cyan/40 bg-cyan-soft/50 px-4 py-3 text-xs">
			<div class="flex items-center gap-2.5">
				<Server class="h-4 w-4 shrink-0 text-cyan-hi" />
				<div>
					<p class="font-heading font-semibold text-fg-primary">No media server connected</p>
					<p class="text-fg-secondary">Connect Plex via PIN OAuth or Jellyfin via Quick Connect in Admin before syncing library sections.</p>
				</div>
			</div>
			<a
				href="/admin"
				class="btn-sheen inline-flex items-center gap-1.5 rounded-lg bg-primary px-3 py-1.5 font-heading text-xs font-semibold text-primary-fg transition-[background-color,box-shadow,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-primary/90 hover:-translate-y-px hover:shadow-[0_4px_14px_-3px_color-mix(in_srgb,var(--primary)_45%,transparent)] active:translate-y-0 active:scale-[0.98] motion-reduce:hover:translate-y-0 motion-reduce:active:scale-100"
			>
				<Link2 class="h-3.5 w-3.5" />
				Connect in Admin
			</a>
		</div>
	{/if}

	{#if syncNotice}
		<div class="animate-fade-up rounded-xl border border-direct-play/50 bg-direct-play-soft px-4 py-2.5 text-xs text-direct-play">
			{syncNotice}
		</div>
	{/if}

	{#if error}
		<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{/if}

	{#if authStore.isUnlinkedUser}
		<UnlinkedUserEmptyState context="shared libraries" />
	{:else if loadingList && !hasLoaded}
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted">
			Loading library sections…
		</div>
	{:else if !error && libraries.length === 0}
		<div class={cn('transition-opacity duration-150', refreshing && 'opacity-65')}>
			{#if loadedServerId}
				<EmptyState
					title="No library sections on this server"
					description="No synced libraries belong to the selected server."
					action={{
						label: 'Show all servers',
						onclick: () => {
							selectedServerId = null;
							void loadLibraries(null);
						}
					}}
				/>
			{:else if authStore.isAdmin}
				<EmptyState
					title="No library sections yet"
					description="Miru lists a server's libraries after it syncs them."
					action={{ label: syncing ? 'Syncing…' : 'Sync Libraries', onclick: triggerSync, disabled: syncing }}
				/>
			{:else}
				<EmptyState
					title="No libraries shared with your account"
					description="Ask the server's admin to share a library with you. It appears here after Miru's next sync."
				/>
			{/if}
		</div>
	{:else if libraries.length > 0}
		<!-- Section Overview Cards linking to /libraries/[key] -->
		<section
			class={cn(
				'grid grid-cols-1 gap-3 transition-opacity duration-150 sm:grid-cols-2 lg:grid-cols-3 lg:gap-4',
				refreshing && 'opacity-65'
			)}
		>
			{#each libraries as lib (libraryKey(lib))}
				<a
					href={libraryHref(lib)}
					class="group miru-card-hover flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 text-left hover:border-cyan hover:shadow-sm dark:hover:shadow-none"
				>
					<div class="flex items-start justify-between gap-2">
						<h2 class="truncate font-heading text-base font-semibold text-fg-primary group-hover:text-cyan-hi">
							{lib.title}
						</h2>
						<Tag tone="neutral" class="shrink-0">{lib.sectionType.toUpperCase()}</Tag>
					</div>
					{#if serversStore.hasMultipleServers || serversStore.isDisconnected(lib.serverId)}
						<div class="flex flex-wrap items-center gap-1.5">
							<ServerBadge
								serverId={lib.serverId}
								serverType={lib.serverType}
								serverName={lib.serverName}
							/>
						</div>
					{/if}
					<div class="flex items-baseline justify-between gap-2">
						<span class="font-mono text-2xl font-bold text-fg-primary tabular-nums">
							{lib.itemCount.toLocaleString()}
						</span>
						<span class="font-mono text-sm font-semibold text-fg-secondary tabular-nums">
							{formatBytes(lib.totalSizeBytes)}
						</span>
					</div>
					<div class="mt-auto flex items-center justify-between gap-2 border-t border-border pt-2.5 text-xs">
						<p class="truncate text-fg-muted">
							{#if lib.sectionType === 'show'}
								{formatCount(lib.childCount, 'season', 'seasons')} · {formatCount(lib.leafCount, 'episode', 'episodes')}
							{:else if lib.sectionType === 'artist'}
								{formatCount(lib.childCount, 'album', 'albums')} · {formatCount(lib.leafCount, 'track', 'tracks')}
							{:else}
								{formatDurationSec(Math.floor(lib.totalDurationMs / 1000))} total runtime
							{/if}
						</p>
						<span class="inline-flex shrink-0 items-center gap-0.5 font-heading text-xs font-semibold text-cyan-hi">
							View
							<span
								aria-hidden="true"
								class="inline-block transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 motion-reduce:group-hover:translate-x-0"
							>
								→
							</span>
						</span>
					</div>
				</a>
			{/each}
		</section>
	{/if}
</div>
