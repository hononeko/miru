<script lang="ts">
	import { onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import Search from '@lucide/svelte/icons/search';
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
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { cn, formatCount, formatDurationSec } from '$lib/utils';

	let users = $state<UserSummaryDto[]>([]);
	let selectedServerId = $state<string | null>(null);
	let loading = $state(true);
	let error = $state<string | null>(null);
	let query = $state('');

	async function loadUsers(serverId: string | null = selectedServerId) {
		if (!authStore.isAdmin) {
			loading = false;
			return;
		}
		loading = true;
		error = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/users', serverId ? { params: { query: { serverId } } } : undefined)
			);
			users = res.users;
		} catch (e) {
			error = e instanceof MiruApiError ? e.detail : 'Failed to load users';
		} finally {
			loading = false;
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
		subtitle={`${formatCount(users.length, 'media user', 'media users')} · ${streamingCount} streaming now · ${formatCount(totalPlays, 'lifetime play', 'lifetime plays')}`}
	/>

	<ServerFilterBar
		{selectedServerId}
		onchange={(serverId) => {
			selectedServerId = serverId;
			void loadUsers(serverId);
		}}
	/>

	<div class="relative w-full sm:max-w-sm">
		<Search class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted" />
		<input
			type="search"
			bind:value={query}
			placeholder="Filter users…"
			aria-label="Filter users"
			class="w-full rounded-lg border border-input-border bg-surface py-2 pl-9 pr-3 text-xs text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
		/>
	</div>

	{#if error}
		<div class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{:else if loading}
		<div class="rounded-xl border border-border bg-surface p-10 text-center font-mono text-xs text-fg-muted">
			Loading media users…
		</div>
	{:else if filteredUsers.length === 0}
		{#if query.trim()}
			<EmptyState title={`No users match “${query.trim()}”`} action={{ label: 'Clear search', onclick: () => (query = '') }} />
		{:else if selectedServerId}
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
	{:else}
		<div class="grid grid-cols-1 gap-4 md:grid-cols-2 xl:grid-cols-3">
			{#each filteredUsers as user (user.id)}
				{@const profiles = getLinkedProfiles(user)}
				{@const showServerBadges =
					serversStore.hasMultipleServers ||
					profiles.length > 1 ||
					profiles.some((p) => serversStore.isDisconnected(p.serverId))}
				<a
					href={`/users/${encodeURIComponent(user.id)}`}
					class={cn(
						'group miru-card-hover flex flex-col gap-4 rounded-xl border bg-surface p-4 hover:border-cyan hover:shadow-sm dark:hover:shadow-none',
						user.isStreaming ? 'border-border-strong' : 'border-border'
					)}
				>
					<div class="flex items-center justify-between gap-3">
						<div class="flex min-w-0 items-center gap-3">
							<ProxiedImage
								src={user.avatarUrl}
								alt={user.displayName || user.username}
								fallbackLabel={user.displayName || user.username}
								variant="avatar"
								class="h-11 w-11 text-base"
							/>
							<div class="min-w-0">
								<h2 class="truncate font-heading text-[15px] font-semibold text-fg-primary group-hover:text-cyan-hi">
									{user.displayName || user.username}
								</h2>
								<p class="truncate text-[11px] text-fg-muted">
									@{user.username} · {#if user.isStreaming}Active now{:else}<Timestamp at={user.lastSeenAtMs} />{/if}
								</p>
							</div>
						</div>

						<div class="flex shrink-0 flex-col items-end gap-1">
							<Tag tone={user.isAdmin ? 'primary' : 'neutral'}>{user.isAdmin ? 'ADMIN' : 'USER'}</Tag>
							{#if user.isStreaming}
								<StatusBadge tone="direct-play" pulse>LIVE · {user.activeStreamCount}</StatusBadge>
							{/if}
							{#if showServerBadges}
								<div class="flex flex-wrap justify-end gap-1">
									{#each profiles as profile (profile.userId)}
										<ServerBadge
											serverId={profile.serverId}
											serverType={profile.serverType}
											serverName={profile.serverName}
										/>
									{/each}
								</div>
							{/if}
						</div>
					</div>

					<div
						class={cn(
							'flex items-center justify-between rounded-lg border px-3 py-2 text-[11px]',
							user.isStreaming
								? 'border-cyan/60 bg-cyan-soft text-cyan-hi font-medium'
								: 'border-border bg-elevated text-fg-secondary'
						)}
					>
						<span>
							{#if user.isStreaming}
								Streaming {formatCount(user.activeStreamCount, 'active session', 'active sessions')}
							{:else}
								Last seen <Timestamp at={user.lastSeenAtMs} />
							{/if}
						</span>
						<span class="inline-flex items-center gap-0.5 font-mono text-[10px]">
							View
							<span
								aria-hidden="true"
								class="inline-block transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 motion-reduce:group-hover:translate-x-0"
							>
								→
							</span>
						</span>
					</div>

					<div class="grid grid-cols-2 gap-3">
						<div>
							<p class="text-[10px] text-fg-muted">Total Plays</p>
							<p class="font-mono text-lg font-bold text-fg-primary tabular-nums">
								{user.totalPlays.toLocaleString()}
							</p>
						</div>
						<div>
							<p class="text-[10px] text-fg-muted">Watch Time</p>
							<p class="font-mono text-lg font-bold text-fg-primary tabular-nums">
								{formatDurationSec(user.totalWatchDurationSec)}
							</p>
						</div>
					</div>
				</a>
			{/each}
		</div>
	{/if}
	{/if}
</div>
