<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import { goto } from '$app/navigation';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Plus from '@lucide/svelte/icons/plus';
	import Search from '@lucide/svelte/icons/search';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Users from '@lucide/svelte/icons/users';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountResponse,
		LinkedUserProfileDto,
		UserSummaryDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import CreateAccountSheet from '$components/miru/CreateAccountSheet.svelte';
	import CreateUnclaimedProfileSheet from '$components/miru/CreateUnclaimedProfileSheet.svelte';
	import LinkMediaUserSheet from '$components/miru/LinkMediaUserSheet.svelte';
	import ManageAccountSheet from '$components/miru/ManageAccountSheet.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import { accountLabel, isUnclaimedAccount } from '$lib/accounts';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { cn, formatCount, formatDurationSec } from '$lib/utils';

	type AccessFilter = 'all' | 'accounts' | 'media-only' | 'unlinked';

	interface AccountsCacheSnapshot {
		accounts: AccountResponse[];
		emailLinkingEnabled: boolean;
		unmergedMediaUsers: UserSummaryDto[];
	}

	const usersCacheKey = (serverId: string | null) => `users:${serverId ?? 'all'}`;
	const ACCOUNTS_CACHE_KEY = 'users:accounts-meta';

	const initialUsers = readRouteCache<UserSummaryDto[]>(usersCacheKey(null));
	const initialAccountsMeta = readRouteCache<AccountsCacheSnapshot>(ACCOUNTS_CACHE_KEY);

	let users = $state<UserSummaryDto[]>(initialUsers ?? []);
	let accounts = $state<AccountResponse[]>(initialAccountsMeta?.accounts ?? []);
	let emailLinkingEnabled = $state(initialAccountsMeta?.emailLinkingEnabled ?? false);
	let unmergedMediaUsers = $state<UserSummaryDto[]>(initialAccountsMeta?.unmergedMediaUsers ?? []);
	let selectedServerId = $state<string | null>(null);
	let loadedServerId = $state<string | null>(null);
	let accessFilter = $state<AccessFilter>('all');
	let loading = $state(initialUsers === null);
	let hasLoaded = $state(initialUsers !== null);
	let refreshing = $state(false);
	let error = $state<string | null>(null);
	let actionNotice = $state<string | null>(null);
	let query = $state('');

	// Account management sheets
	let createOpen = $state(false);
	let createInitialMediaUser = $state<UserSummaryDto | null>(null);
	let createUnclaimedOpen = $state(false);
	let createUnclaimedInitialMediaUser = $state<UserSummaryDto | null>(null);
	let manageOpen = $state(false);
	let manageAccount = $state<AccountResponse | null>(null);
	let managePreselectMediaUserId = $state<string | null>(null);
	let linkSheetOpen = $state(false);
	let linkMediaUser = $state<UserSummaryDto | null>(null);

	const accountsEnabled = $derived(authStore.authMode !== 'none');
	const realAccountsCount = $derived(accounts.filter((a) => !isUnclaimedAccount(a)).length);
	const hasUnlinkedMediaUsers = $derived.by(() => {
		const claimed = new Set<string>();
		for (const acc of accounts) {
			for (const id of acc.linkedMediaUserIds) claimed.add(id);
		}
		return unmergedMediaUsers.some((mu) => !claimed.has(mu.id));
	});

	const startUsersRequest = latestRequest();
	const startAccountsRequest = latestRequest();
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	onDestroy(clearRefreshTimer);

	async function loadAccountsMeta() {
		if (!authStore.isAdmin) return;
		const isLatest = startAccountsRequest();
		try {
			const [accRes, unmergedRes] = await Promise.all([
				api.GET('/api/v1/admin/accounts'),
				api.GET('/api/v1/users', { params: { query: { merged: false } } })
			]);
			if (!isLatest()) return;
			if (Array.isArray(accRes?.data?.accounts)) {
				accounts = accRes.data.accounts;
				emailLinkingEnabled = accRes.data.emailLinkingEnabled ?? false;
			}
			if (Array.isArray(unmergedRes?.data?.users)) {
				unmergedMediaUsers = unmergedRes.data.users;
			}
			if (Array.isArray(accRes?.data?.accounts) || Array.isArray(unmergedRes?.data?.users)) {
				writeRouteCache<AccountsCacheSnapshot>(ACCOUNTS_CACHE_KEY, {
					accounts,
					emailLinkingEnabled,
					unmergedMediaUsers
				});
			}
		} catch {
			// Keep media viewer list usable even if accounts metadata fails to refresh
		}
	}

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

	async function refreshAll() {
		await Promise.all([loadUsers(selectedServerId), loadAccountsMeta()]);
	}

	onMount(() => {
		if (!authStore.loading && !authStore.isAdmin) {
			void goto('/');
			return;
		}
		void loadUsers(selectedServerId);
		void loadAccountsMeta();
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

	const accountsById = $derived.by(() => {
		const map = new Map<string, AccountResponse>();
		for (const acc of accounts) map.set(acc.id, acc);
		return map;
	});

	const linkedAccountIds = $derived.by(() => {
		const ids = new Set<string>();
		for (const u of users) {
			if (u.accountId) ids.add(u.accountId);
		}
		return ids;
	});

	/** Accounts (including any 0-link unclaimed profile) that have no linked media user represented in the directory. */
	const unlinkedAccounts = $derived.by(() =>
		accounts.filter(
			(acc) => acc.linkedMediaUserIds.length === 0 || (!selectedServerId && !linkedAccountIds.has(acc.id))
		)
	);

	/** Account-only cards only appear when not scoped to a single media server (unless viewing Unlinked). */
	const visibleUnlinkedAccounts = $derived.by(() => {
		if (selectedServerId && accessFilter !== 'unlinked') return [];
		return unlinkedAccounts;
	});

	const accessFilterOptions = $derived.by<ReadonlyArray<SegmentOption<AccessFilter>>>(() => {
		const opts: SegmentOption<AccessFilter>[] = [
			{ value: 'all', label: 'All' },
			{ value: 'accounts', label: 'Accounts' },
			{ value: 'media-only', label: 'Media Only' }
		];
		if (unlinkedAccounts.length > 0) {
			opts.push({ value: 'unlinked', label: `Unlinked (${unlinkedAccounts.length})` });
		}
		return opts;
	});

	$effect(() => {
		if (accessFilter === 'unlinked' && unlinkedAccounts.length === 0) {
			accessFilter = 'all';
		}
	});

	type UnifiedEntry =
		| { kind: 'viewer'; key: string; user: UserSummaryDto; account: AccountResponse | null }
		| { kind: 'account'; key: string; account: AccountResponse };

	const filteredEntries = $derived.by<UnifiedEntry[]>(() => {
		const q = query.trim().toLowerCase();
		const entries: UnifiedEntry[] = [];

		if (accessFilter !== 'unlinked') {
			for (const u of users) {
				const account = u.accountId ? (accountsById.get(u.accountId) ?? null) : null;
				const isRealAccount = account !== null && !isUnclaimedAccount(account);
				if (accessFilter === 'accounts' && !isRealAccount) continue;
				if (accessFilter === 'media-only' && isRealAccount) continue;

				if (q) {
					const matchesUser =
						u.username.toLowerCase().includes(q) ||
						(u.displayName ?? '').toLowerCase().includes(q) ||
						getLinkedProfiles(u).some(
							(p) =>
								p.username.toLowerCase().includes(q) ||
								(p.displayName ?? '').toLowerCase().includes(q)
						);
					const matchesAccount =
						account !== null &&
						((!isUnclaimedAccount(account) && account.username.toLowerCase().includes(q)) ||
							(account.displayName ?? '').toLowerCase().includes(q) ||
							(account.email ?? '').toLowerCase().includes(q));
					if (!matchesUser && !matchesAccount) continue;
				}

				entries.push({ kind: 'viewer', key: `viewer:${u.id}`, user: u, account });
			}
		}

		if (accessFilter !== 'media-only') {
			for (const acc of visibleUnlinkedAccounts) {
				if (accessFilter === 'accounts' && isUnclaimedAccount(acc)) continue;
				if (q) {
					const matches =
						(!isUnclaimedAccount(acc) && acc.username.toLowerCase().includes(q)) ||
						(acc.displayName ?? '').toLowerCase().includes(q) ||
						(acc.email ?? '').toLowerCase().includes(q);
					if (!matches) continue;
				}
				entries.push({ kind: 'account', key: `account:${acc.id}`, account: acc });
			}
		}

		return entries;
	});

	const streamingCount = $derived(users.filter((u) => u.isStreaming).length);
	const totalPlays = $derived(users.reduce((sum, u) => sum + u.totalPlays, 0));
	const totalPeopleCount = $derived(users.length + (selectedServerId ? 0 : unlinkedAccounts.length));

	const activeProviderLabel = $derived(
		authStore.authMode === 'oidc'
			? authStore.oidcDisplayName || 'OIDC'
			: authStore.oidcEnabled
				? `Local + ${authStore.oidcDisplayName || 'OIDC'}`
				: 'Local'
	);

	function openCreateAccount(mediaUser: UserSummaryDto | null = null) {
		createInitialMediaUser = mediaUser;
		createOpen = true;
	}

	function openCreateUnclaimedProfile(mediaUser: UserSummaryDto | null = null) {
		createUnclaimedInitialMediaUser = mediaUser;
		createUnclaimedOpen = true;
	}

	function openManageAccount(acc: AccountResponse, preselectMediaUserId: string | null = null) {
		manageAccount = acc;
		managePreselectMediaUserId = preselectMediaUserId;
		manageOpen = true;
	}

	function openLinkMediaUser(user: UserSummaryDto) {
		linkMediaUser = user;
		linkSheetOpen = true;
	}

	async function handleAccountCreated(created: AccountResponse, linkedLabel?: string) {
		actionNotice = linkedLabel
			? `Created account '${created.username}' and linked it to ${linkedLabel}.`
			: `Created account '${created.username}'.`;
		await refreshAll();
	}

	async function handleUnclaimedCreated(created: AccountResponse) {
		actionNotice = `Created unclaimed profile '${accountLabel(created)}'.`;
		await refreshAll();
	}

	async function handleAccountUpdated(updated: AccountResponse, notice: string) {
		accounts = accounts.map((a) => (a.id === updated.id ? updated : a));
		if (manageAccount?.id === updated.id) {
			manageAccount = updated;
		}
		actionNotice = notice;
		await refreshAll();
	}

	async function handleAccountDeleted(_deleted: AccountResponse, notice: string) {
		actionNotice = notice;
		await refreshAll();
	}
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
				? accountsEnabled
					? `${formatCount(totalPeopleCount, 'person', 'people')} · ${formatCount(realAccountsCount, 'Miru account', 'Miru accounts')} · ${streamingCount} streaming now · ${formatCount(totalPlays, 'lifetime play', 'lifetime plays')}`
					: `${formatCount(users.length, 'media user', 'media users')} · ${streamingCount} streaming now · ${formatCount(totalPlays, 'lifetime play', 'lifetime plays')}`
				: 'People, Miru accounts, roles, and lifetime watch totals'}
		>
			{#snippet actions()}
				<div class="flex flex-wrap items-center gap-2">
					{#if accountsEnabled}
						<Tag tone="neutral">Auth: {activeProviderLabel}</Tag>
					{/if}
					{#if hasUnlinkedMediaUsers}
						<Button
							variant={authStore.localEnabled ? 'outline' : 'primary'}
							size="sm"
							onclick={() => openCreateUnclaimedProfile(null)}
						>
							<Users class="h-3.5 w-3.5" />
							Create Unclaimed Profile
						</Button>
					{/if}
					{#if accountsEnabled && authStore.localEnabled}
						<Button variant="primary" size="sm" onclick={() => openCreateAccount(null)}>
							<Plus class="h-3.5 w-3.5" />
							Create Account
						</Button>
					{/if}
				</div>
			{/snippet}
		</PageHeader>

		{#if actionNotice}
			<div
				role="status"
				class="animate-fade-in flex items-center justify-between gap-3 rounded-xl border border-success/40 bg-success-soft px-4 py-2.5 text-xs text-success"
			>
				<span>{actionNotice}</span>
				<button
					type="button"
					onclick={() => (actionNotice = null)}
					aria-label="Dismiss notice"
					class="inline-flex h-7 w-7 shrink-0 cursor-pointer items-center justify-center rounded-md text-success/80 transition-colors motion-reduce:transition-none hover:bg-success/15 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
				>
					<X class="h-3.5 w-3.5" />
				</button>
			</div>
		{/if}

		<ServerFilterBar
			{selectedServerId}
			onchange={(serverId) => {
				if (serverId === selectedServerId) return;
				selectedServerId = serverId;
				void loadUsers(serverId);
			}}
		/>

		<div class="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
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
						class="absolute right-1 top-1/2 inline-flex h-7 w-7 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors motion-reduce:transition-none hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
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

			{#if accountsEnabled && (accounts.length > 0 || users.length > 0)}
				<SegmentedControl
					options={accessFilterOptions}
					value={accessFilter}
					onchange={(next) => (accessFilter = next)}
					label="Filter by account status"
				/>
			{/if}
		</div>

		{#if error}
			<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
				{error}
			</div>
		{:else if loading && !hasLoaded}
			<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted shadow-xs dark:shadow-none">
				Loading users…
			</div>
		{:else if filteredEntries.length === 0}
			<div class={cn('transition-opacity duration-150', refreshing && 'opacity-65')}>
				{#if query.trim()}
					<EmptyState
						title={`No users match “${query.trim()}”`}
						action={{ label: 'Clear search', onclick: () => (query = '') }}
					/>
				{:else if accessFilter !== 'all'}
					<EmptyState
						title="No users in this view"
						description="Try switching back to All to see every person and Miru account."
						action={{ label: 'Show all', onclick: () => (accessFilter = 'all') }}
					/>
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
						title="No users yet"
						description="Users appear once Miru syncs them from a connected media server or an account is created."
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
				{#each filteredEntries as entry (entry.key)}
					{#if entry.kind === 'viewer'}
						{@const user = entry.user}
						{@const account = entry.account}
						{@const unclaimed = isUnclaimedAccount(account)}
						{@const profiles = getLinkedProfiles(user)}
						{@const displayName = user.displayName || user.username}
						{@const showServerBadges =
							serversStore.hasMultipleServers ||
							profiles.length > 1 ||
							profiles.some((p) => serversStore.isDisconnected(p.serverId))}
						<article
							data-testid="user-card"
							class={cn(
								'group relative miru-card-hover flex flex-col gap-3 rounded-xl border bg-surface p-4 shadow-xs transition-[border-color,box-shadow,transform] has-[a:focus-visible]:ring-2 has-[a:focus-visible]:ring-focus-ring hover:border-cyan hover:shadow-sm dark:shadow-none dark:hover:shadow-none',
								user.isStreaming ? 'border-border-strong' : 'border-border'
							)}
						>
							<div class="flex items-start justify-between gap-3">
								<div class="flex min-w-0 flex-1 items-center gap-3">
									<ProxiedImage
										src={user.avatarUrl}
										alt={displayName}
										fallbackLabel={displayName}
										variant="avatar"
										class="h-10 w-10 shrink-0 text-sm"
									/>
									<div class="min-w-0 flex-1">
										<h2 class="truncate font-heading text-sm font-semibold text-fg-primary group-hover:text-cyan-hi sm:text-base">
											<a
												href={`/users/${encodeURIComponent(user.id)}`}
												class="after:absolute after:inset-0 after:rounded-xl focus-visible:outline-none"
											>
												{displayName}
											</a>
										</h2>
										<p class="truncate text-xs text-fg-muted">
											{#if account && !unclaimed}@{account.username}{:else if unclaimed && profiles.length > 1}{profiles.length} linked servers{:else}@{user.username}{/if} · {#if user.isStreaming}Active now{:else}<Timestamp at={user.lastSeenAtMs} />{/if}
										</p>
									</div>
								</div>

								{#if (accountsEnabled && account && !unclaimed && account.disabled) || user.isStreaming}
									<div class="flex shrink-0 flex-wrap items-center justify-end gap-1.5">
										{#if accountsEnabled && account && !unclaimed && account.disabled}
											<StatusBadge tone="danger">Disabled</StatusBadge>
										{/if}
										{#if user.isStreaming}
											<StatusBadge tone="success" pulse>Live · {user.activeStreamCount}</StatusBadge>
										{/if}
									</div>
								{/if}
							</div>

							{#if unclaimed || (accountsEnabled && account && !account.disabled) || showServerBadges}
								<div class="flex flex-wrap items-center gap-1.5">
									{#if unclaimed}
										<Tag tone="neutral">Unclaimed</Tag>
									{:else if accountsEnabled && account && !account.disabled}
										{#if account.role === 'ADMIN'}
											<Tag tone="primary">Admin</Tag>
										{:else}
											<Tag tone="neutral">{account.authProvider === 'OIDC' ? 'SSO User' : 'User'}</Tag>
										{/if}
									{/if}
									{#if showServerBadges}
										{#each profiles as profile (profile.userId)}
											<ServerBadge
												serverId={profile.serverId}
												serverType={profile.serverType}
												serverName={profile.serverName}
											/>
										{/each}
									{/if}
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

								<div class="relative z-10 flex shrink-0 items-center gap-1.5">
									{#if account && (accountsEnabled || unclaimed)}
										<Button
											type="button"
											variant="outline"
											size="sm"
											aria-label={`Manage ${displayName}`}
											onclick={() => openManageAccount(account)}
										>
											<SlidersHorizontal class="h-3.5 w-3.5" />
											Manage
										</Button>
									{:else if !account && (authStore.localEnabled || accounts.length > 0 || unmergedMediaUsers.length > 0)}
										<Button
											type="button"
											variant="ghost"
											size="sm"
											aria-label={`Connect account for ${displayName}`}
											onclick={() => openLinkMediaUser(user)}
										>
											<Link2 class="h-3.5 w-3.5" />
											Connect
										</Button>
									{:else}
										<span class="pointer-events-none inline-flex shrink-0 items-center gap-0.5 font-heading text-xs font-semibold text-cyan-hi">
											View
											<span
												aria-hidden="true"
												class="inline-block transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
											>
												→
											</span>
										</span>
									{/if}
								</div>
							</div>
						</article>
					{:else}
						{@const account = entry.account}
						{@const unclaimed = isUnclaimedAccount(account)}
						{@const displayName = accountLabel(account)}
						<article
							data-testid="account-only-card"
							class="flex flex-col gap-3 rounded-xl border border-dashed border-border-strong bg-surface p-4 shadow-xs dark:shadow-none"
						>
							<div class="flex items-start justify-between gap-3">
								<div class="flex min-w-0 flex-1 items-center gap-3">
									<ProxiedImage
										src={account.avatarUrl}
										alt={displayName}
										fallbackLabel={displayName}
										variant="avatar"
										class="h-10 w-10 shrink-0 text-sm"
									/>
									<div class="min-w-0 flex-1">
										<h2 class="truncate font-heading text-sm font-semibold text-fg-primary sm:text-base">
											{displayName}
										</h2>
										<p class="truncate text-xs text-fg-muted">
											{#if unclaimed}
												No Miru sign-in
											{:else}
												@{account.username}{account.email ? ` · ${account.email}` : ''}
											{/if}
										</p>
									</div>
								</div>

								<div class="flex shrink-0 flex-wrap items-center justify-end gap-1.5">
									{#if unclaimed}
										<Tag tone="neutral">Unclaimed</Tag>
									{:else}
										{#if account.disabled}
											<StatusBadge tone="danger">Disabled</StatusBadge>
										{/if}
										{#if account.role === 'ADMIN'}
											<Tag tone="primary">Admin</Tag>
										{:else}
											<Tag tone="neutral">{account.authProvider === 'OIDC' ? 'SSO User' : 'User'}</Tag>
										{/if}
									{/if}
								</div>
							</div>

							<div class="flex flex-wrap items-center gap-1.5">
								{#if !unclaimed}
									<Tag tone={account.authProvider === 'OIDC' ? 'cyan' : 'neutral'}>
										{account.authProvider}
									</Tag>
								{/if}
								<Tag tone="neutral">
									{account.role === 'ADMIN' ? 'No media profile linked' : 'Needs media server link'}
								</Tag>
							</div>

							<div class="mt-auto flex items-center justify-between gap-3 border-t border-border pt-2.5">
								<p class="truncate text-xs text-fg-muted">
									Created <Timestamp at={account.createdAtMs} />
								</p>
								<Button
									type="button"
									variant="outline"
									size="sm"
									aria-label={`Manage ${displayName}`}
									onclick={() => openManageAccount(account)}
								>
									<SlidersHorizontal class="h-3.5 w-3.5" />
									Manage
								</Button>
							</div>
						</article>
					{/if}
				{/each}
			</div>
		{/if}
	{/if}
</div>

{#if authStore.isAdmin}
	{#if accountsEnabled && authStore.localEnabled}
		<CreateAccountSheet
			bind:open={createOpen}
			initialLinkedMediaUser={createInitialMediaUser}
			oncreated={handleAccountCreated}
		/>
	{/if}

	<CreateUnclaimedProfileSheet
		bind:open={createUnclaimedOpen}
		{accounts}
		mediaUsers={unmergedMediaUsers}
		initialLinkedMediaUser={createUnclaimedInitialMediaUser}
		oncreated={handleUnclaimedCreated}
	/>

	<ManageAccountSheet
		bind:open={manageOpen}
		account={manageAccount}
		{accounts}
		mediaUsers={unmergedMediaUsers}
		{emailLinkingEnabled}
		preselectMediaUserId={managePreselectMediaUserId}
		onupdated={handleAccountUpdated}
		ondeleted={handleAccountDeleted}
	/>

	<LinkMediaUserSheet
		bind:open={linkSheetOpen}
		mediaUser={linkMediaUser}
		{accounts}
		onselectaccount={(acc, mu) => openManageAccount(acc, mu.id)}
		oncreateaccount={(mu) => openCreateAccount(mu)}
		oncreateunclaimed={(mu) => openCreateUnclaimedProfile(mu)}
	/>
{/if}
