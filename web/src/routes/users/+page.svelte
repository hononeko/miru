<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import Search from '@lucide/svelte/icons/search';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type { LinkedUserProfileDto, UserSummaryDto } from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn, formatCount, formatDurationSec } from '$lib/utils';

	const usersCacheKey = (serverId: string | null) => `users:${serverId ?? 'all'}`;
	const initialUsers = readRouteCache<UserSummaryDto[]>(usersCacheKey(null));

	let users = $state<UserSummaryDto[]>(initialUsers ?? []);
	let selectedServerId = $state<string | null>(null);
	let loadedServerId = $state<string | null>(null);
	let loading = $state(initialUsers === null);
	let hasLoaded = $state(initialUsers !== null);
	let refreshing = $state(false);
	let error = $state<string | null>(null);
	let query = $state('');

	const startUsersRequest = latestRequest();
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	onDestroy(clearRefreshTimer);

	async function loadUsers(serverId: string | null = selectedServerId) {
		const isLatest = startUsersRequest();
		clearRefreshTimer();
		if (!authStore.isAdmin) {
			loading = false;
			refreshing = false;
			return;
		}
		const key = usersCacheKey(serverId);
		const cached = readRouteCache<UserSummaryDto[]>(key);
		if (cached && serverId !== loadedServerId) {
			users = cached;
			loadedServerId = serverId;
			hasLoaded = true;
			loading = false;
		} else if (!hasLoaded) {
			loading = true;
		}
		error = null;
		if (hasLoaded) {
			refreshTimer = setTimeout(() => {
				if (isLatest()) refreshing = true;
			}, 150);
		}
		try {
			const res = unwrap(
				await api.GET('/api/v1/users', serverId ? { params: { query: { serverId } } } : undefined)
			);
			if (!isLatest()) return;
			users = res.users;
			loadedServerId = serverId;
			hasLoaded = true;
			writeRouteCache(key, res.users);
		} catch (e) {
			if (!isLatest()) return;
			error = e instanceof MiruApiError ? e.detail : 'Failed to load users';
		} finally {
			if (isLatest()) {
				clearRefreshTimer();
				loading = false;
				refreshing = false;
			}
		}
	}

	onMount(() => {
		if (!authStore.loading && !authStore.isAdmin) {
			void goto('/');
			return;
		}
		void loadUsers(selectedServerId);
	});

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
			void loadUsers(null);
		}
	});

	function getLinkedProfiles(user: UserSummaryDto): LinkedUserProfileDto[] {
		if (user.linkedProfiles && user.linkedProfiles.length > 0) {
			return user.linkedProfiles;
		}
		return [
			{
				userId: user.id,
				serverId: user.serverId,
				serverName: user.serverName,
				serverType: user.serverType,
				externalUserId: user.externalUserId,
				username: user.username,
				displayName: user.displayName,
				isAdmin: user.isAdmin,
				avatarUrl: user.avatarUrl,
				lastSeenAtMs: user.lastSeenAtMs
			}
		];
	}

	const filteredUsers = $derived.by(() => {
		const q = query.trim().toLowerCase();
		if (!q) return users;
		return users.filter(
			(u) =>
				u.username.toLowerCase().includes(q) ||
				(u.displayName ?? '').toLowerCase().includes(q) ||
				getLinkedProfiles(u).some(
					(p) =>
						p.username.toLowerCase().includes(q) ||
						(p.displayName ?? '').toLowerCase().includes(q)
				)
		);
	});

	const streamingCount = $derived(users.filter((u) => u.isStreaming).length);
	const totalPlays = $derived(users.reduce((sum, u) => sum + u.totalPlays, 0));
</script>

<svelte:head>
	<title>Users · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	{#if !authStore.isAdmin}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			Administrator role is required to view media users.
		</div>
	{:else}
	<PageHeader
		title="Users"
		subtitle={hasLoaded
			? `${formatCount(users.length, 'media user', 'media users')} · ${streamingCount} streaming now · ${formatCount(totalPlays, 'lifetime play', 'lifetime plays')}`
			: 'Synced media users & lifetime watch totals'}
	/>

	<ServerFilterBar
		{selectedServerId}
		onchange={(serverId) => {
			if (serverId === selectedServerId) return;
			selectedServerId = serverId;
			void loadUsers(serverId);
		}}
	/>

	<div class="relative w-full sm:max-w-sm">
		<Search class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted" />
		<input
			type="search"
			use:searchShortcut
			bind:value={query}
			placeholder="Filter users…"
			aria-label="Filter users"
			aria-keyshortcuts="/"
			title="Press / to focus search"
			class={cn(
				'h-9 w-full rounded-lg border border-input-border bg-surface pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-search-cancel-button]:hidden',
				query ? 'pr-9' : 'pr-3 sm:pr-10'
			)}
		/>
		{#if query}
			<button
				type="button"
				onclick={() => (query = '')}
				aria-label="Clear search"
				title="Clear search"
				class="absolute right-1 top-1/2 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
			>
				<X class="h-3.5 w-3.5" />
			</button>
		{:else}
			<kbd
				aria-hidden="true"
				class="pointer-events-none absolute right-2.5 top-1/2 hidden -translate-y-1/2 items-center justify-center rounded border border-border-strong bg-elevated px-1.5 py-0.5 font-mono text-xs leading-none text-fg-muted sm:inline-flex"
			>
				/
			</kbd>
		{/if}
	</div>

	{#if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if loading && !hasLoaded}
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted shadow-xs dark:shadow-none">
			Loading media users…
		</div>
	{:else if filteredUsers.length === 0}
		<div class={cn('transition-opacity duration-150', refreshing && 'opacity-65')}>
			{#if query.trim()}
				<EmptyState title={`No users match “${query.trim()}”`} action={{ label: 'Clear search', onclick: () => (query = '') }} />
			{:else if loadedServerId}
				<EmptyState
					title="No users on this server"
					description="No synced media users belong to the selected server."
					action={{
						label: 'Show all servers',
						onclick: () => {
							selectedServerId = null;
							void loadUsers(null);
						}
					}}
				/>
			{:else}
				<EmptyState
					title="No media users yet"
					description="Users appear once Miru has synced them from a connected media server."
					action={{ label: 'Go to Admin', href: '/admin' }}
				/>
			{/if}
		</div>
	{:else}
		<div
			use:smoothResize
			class={cn(
				'grid grid-cols-1 gap-3.5 transition-opacity duration-150 md:grid-cols-2 xl:grid-cols-3',
				refreshing && 'opacity-65'
			)}
		>
			{#each filteredUsers as user (user.id)}
				{@const profiles = getLinkedProfiles(user)}
				{@const showServerBadges =
					serversStore.hasMultipleServers ||
					profiles.length > 1 ||
					profiles.some((p) => serversStore.isDisconnected(p.serverId))}
				<a
					href={`/users/${encodeURIComponent(user.id)}`}
					class={cn(
						'group miru-card-hover flex flex-col gap-3 rounded-xl border bg-surface p-4 shadow-xs hover:border-cyan hover:shadow-sm dark:shadow-none dark:hover:shadow-none',
						user.isStreaming ? 'border-border-strong' : 'border-border'
					)}
				>
					<div class="flex items-start justify-between gap-3">
						<div class="flex min-w-0 flex-1 items-center gap-3">
							<ProxiedImage
								src={user.avatarUrl}
								alt={user.displayName || user.username}
								fallbackLabel={user.displayName || user.username}
								variant="avatar"
								class="h-10 w-10 text-sm"
							/>
							<div class="min-w-0 flex-1">
								<h2 class="truncate font-heading text-sm font-semibold text-fg-primary group-hover:text-cyan-hi sm:text-base">
									{user.displayName || user.username}
								</h2>
								<p class="truncate text-xs text-fg-muted">
									@{user.username} · {#if user.isStreaming}Active now{:else}<Timestamp at={user.lastSeenAtMs} />{/if}
								</p>
							</div>
						</div>

						{#if user.isAdmin || user.isStreaming}
							<div class="flex shrink-0 flex-wrap items-center justify-end gap-1.5">
								{#if user.isAdmin}
									<Tag tone="neutral">Admin</Tag>
								{/if}
								{#if user.isStreaming}
									<StatusBadge tone="success" pulse>Live · {user.activeStreamCount}</StatusBadge>
								{/if}
							</div>
						{/if}
					</div>

					{#if showServerBadges}
						<div class="flex flex-wrap items-center gap-1.5">
							{#each profiles as profile (profile.userId)}
								<ServerBadge
									serverId={profile.serverId}
									serverType={profile.serverType}
									serverName={profile.serverName}
								/>
							{/each}
						</div>
					{/if}

					<div class="mt-auto flex items-end justify-between gap-3 border-t border-border pt-2.5">
						<div class="flex items-end gap-5">
							<div>
								<p class="text-xs text-fg-muted">Total Plays</p>
								<p class="font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
									{user.totalPlays.toLocaleString()}
								</p>
							</div>
							<div>
								<p class="text-xs text-fg-muted">Watch Time</p>
								<p class="font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
									{formatDurationSec(user.totalWatchDurationSec)}
								</p>
							</div>
						</div>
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
		</div>
	{/if}
	{/if}
</div>
