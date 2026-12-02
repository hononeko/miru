<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import { page } from '$app/state';
	import { goto } from '$app/navigation';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountResponse,
		AnalyticsMetricPreference,
		LinkedUserProfileDto,
		PlayerPlatformStatDto,
		StatsRange,
		UserDetailResponse,
		UserStatsResponse,
		UserSummaryDto,
		WrappedStatsResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import RangeTabs from '$components/ui/RangeTabs.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import CreateAccountSheet from '$components/miru/CreateAccountSheet.svelte';
	import DailyActivityPanel from '$components/miru/DailyActivityPanel.svelte';
	import LinkMediaUserSheet from '$components/miru/LinkMediaUserSheet.svelte';
	import ManageAccountSheet from '$components/miru/ManageAccountSheet.svelte';
	import PlayRow from '$components/miru/PlayRow.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import UserNameEditor from '$components/miru/UserNameEditor.svelte';
	import WrappedSection from '$components/miru/WrappedSection.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Link2 from '@lucide/svelte/icons/link-2';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { latestRequest } from '$lib/latestRequest';
	import { readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import {
		cn,
		formatActiveStreamBadge,
		formatCount,
		formatDurationSec,
		formatStatPercent,
		getZonedDateTimeParts,
		statBarScale
	} from '$lib/utils';
	import { formatRewatchedMeta, rewatchBadgeCount } from '$lib/wrappedRanking';
	import { resolveEffectiveTimeZone } from '$lib/wrappedHighlights';
	import { getDefaultWrappedYear, getWrappedYearOptions } from '$lib/wrappedSeason';

	interface UserProfileSnapshot {
		detail: UserDetailResponse;
		stats: UserStatsResponse;
	}

	const profileCacheKey = (
		id: string,
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null,
		tz: string | null
	) => `user:${id}:${selectedRange}:${selectedMetric}:${serverId ?? 'all'}:${tz ?? 'utc'}`;

	const wrappedCacheKey = (
		id: string,
		year: number,
		selectedMetric: AnalyticsMetricPreference,
		tz: string | null
	) => `user:wrapped:${id}:${year}:${selectedMetric}:${tz ?? 'utc'}`;

	let lastDefaultRange = preferencesStore.prefs.defaultStatsRange;
	let range = $state<StatsRange>(lastDefaultRange);
	let selectedServerId = $state<string | null>(null);
	let detail = $state<UserDetailResponse | null>(null);
	let stats = $state<UserStatsResponse | null>(null);
	let loading = $state(true);
	let refreshing = $state(false);
	let error = $state<string | null>(null);

	const defaultWrappedYear = $derived(
		getDefaultWrappedYear(new Date(), preferencesStore.prefs.timeZone)
	);
	let lastDefaultWrappedYear = untrack(() => defaultWrappedYear);
	let wrappedYear = $state<number>(lastDefaultWrappedYear);
	let wrapped = $state<WrappedStatsResponse | null>(null);
	let loadingWrapped = $state(false);
	let refreshingWrapped = $state(false);
	let wrappedError = $state<string | null>(null);

	let loadedRouteUserId: string | null = null;
	let loadedServerId: string | null = null;
	let loadedWrappedUserId: string | null = null;

	let accounts = $state<AccountResponse[]>([]);
	let emailLinkingEnabled = $state(false);
	let unmergedMediaUsers = $state<UserSummaryDto[]>([]);
	let actionNotice = $state<string | null>(null);
	let manageOpen = $state(false);
	let manageAccount = $state<AccountResponse | null>(null);
	let managePreselectMediaUserId = $state<string | null>(null);
	let createOpen = $state(false);
	let linkSheetOpen = $state(false);

	const accountsEnabled = $derived(authStore.isAdmin && authStore.authMode !== 'none');

	const startProfileRequest = latestRequest();
	const startWrappedRequest = latestRequest();
	const startAccountsRequest = latestRequest();
	let refreshTimer: ReturnType<typeof setTimeout> | null = null;
	let wrappedRefreshTimer: ReturnType<typeof setTimeout> | null = null;

	function clearRefreshTimer() {
		if (refreshTimer !== null) {
			clearTimeout(refreshTimer);
			refreshTimer = null;
		}
	}

	function clearWrappedRefreshTimer() {
		if (wrappedRefreshTimer !== null) {
			clearTimeout(wrappedRefreshTimer);
			wrappedRefreshTimer = null;
		}
	}

	onDestroy(() => {
		clearRefreshTimer();
		clearWrappedRefreshTimer();
	});

	$effect(() => {
		const nextDefault = preferencesStore.prefs.defaultStatsRange;
		if (nextDefault !== lastDefaultRange) {
			lastDefaultRange = nextDefault;
			range = nextDefault;
		}
	});

	$effect(() => {
		const nextDefaultYear = defaultWrappedYear;
		if (nextDefaultYear !== lastDefaultWrappedYear) {
			const prevDefault = lastDefaultWrappedYear;
			lastDefaultWrappedYear = nextDefaultYear;
			if (wrappedYear === prevDefault) {
				wrappedYear = nextDefaultYear;
			}
		}
	});

	const userId = $derived(page.params.id ?? '');
	const linkedProfiles = $derived.by<LinkedUserProfileDto[]>(() => {
		if (!detail) return [];
		if (detail.user.linkedProfiles && detail.user.linkedProfiles.length > 0) {
			return detail.user.linkedProfiles;
		}
		return [
			{
				userId: detail.user.id,
				serverId: detail.user.serverId,
				serverName: detail.user.serverName,
				serverType: detail.user.serverType,
				externalUserId: detail.user.externalUserId,
				username: detail.user.username,
				displayName: detail.user.displayName,
				isAdmin: detail.user.isAdmin,
				avatarUrl: detail.user.avatarUrl,
				lastSeenAtMs: detail.user.lastSeenAtMs
			}
		];
	});
	const showServerBadges = $derived(
		serversStore.hasMultipleServers ||
			linkedProfiles.length > 1 ||
			linkedProfiles.some((p) => serversStore.isDisconnected(p.serverId))
	);
	const userServerId = $derived(
		selectedServerId ?? (linkedProfiles.length <= 1 ? detail?.user.serverId?.trim() || null : null)
	);
	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);
	const displayedRange = $derived<StatsRange>(
		stats?.range === '7d' || stats?.range === '30d' || stats?.range === '90d' || stats?.range === 'all'
			? stats.range
			: range
	);

	const userHistoryHref = $derived.by(() => {
		const params = new URLSearchParams();
		if (userId) params.set('userId', userId);
		if (selectedServerId) params.set('serverId', selectedServerId);
		const qs = params.toString();
		return qs ? `/history?${qs}` : '/history';
	});

	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	const availableYears = $derived.by(() => {
		const years = new Set<number>(getWrappedYearOptions(wrappedYear, new Date(), preferencesStore.prefs.timeZone));
		for (const play of detail?.recentPlays ?? []) {
			const y = getZonedDateTimeParts(play.stoppedAtMs, preferencesStore.prefs.timeZone).year;
			if (y >= 1970 && y <= defaultWrappedYear) years.add(y);
		}
		return Array.from(years).sort((a, b) => b - a);
	});

	const isOwnWrappedSubject = $derived.by(() => {
		if (!detail || !authStore.principal) return false;
		const principalAccountId = authStore.principal.accountId;
		if (
			principalAccountId &&
			(detail.user.accountId === principalAccountId || detail.user.id === principalAccountId)
		) {
			return true;
		}
		return (authStore.principal.linkedMediaUserIds ?? []).includes(detail.user.id);
	});

	const wrappedFullPageHref = $derived.by(() => {
		if (!detail) return null;
		const params = new URLSearchParams();
		if (!isOwnWrappedSubject) {
			params.set('userId', detail.user.id);
		}
		params.set('year', String(wrappedYear));
		return `/wrapped?${params.toString()}`;
	});

	const linkedAccount = $derived(
		accountsEnabled && detail?.user.accountId
			? (accounts.find((a) => a.id === detail!.user.accountId) ?? null)
			: null
	);

	async function loadAccountsMeta() {
		if (!accountsEnabled) return;
		const isLatest = startAccountsRequest();
		try {
			const [accRes, unmergedRes] = await Promise.all([
				api.GET('/api/v1/admin/accounts'),
				api.GET('/api/v1/users', { params: { query: { merged: false } } })
			]);
			if (!isLatest()) return;
			if (accRes?.data && Array.isArray(accRes.data.accounts)) {
				accounts = accRes.data.accounts;
				emailLinkingEnabled = accRes.data.emailLinkingEnabled ?? false;
			}
			if (unmergedRes?.data && Array.isArray(unmergedRes.data.users)) {
				unmergedMediaUsers = unmergedRes.data.users;
			}
		} catch {
			// Keep user profile usable even if admin accounts metadata is unavailable
		}
	}

	$effect(() => {
		if (accountsEnabled && userId) {
			untrack(() => {
				void loadAccountsMeta();
			});
		}
	});

	function openManageAccount(acc: AccountResponse, preselectMediaUserId: string | null = null) {
		manageAccount = acc;
		managePreselectMediaUserId = preselectMediaUserId;
		manageOpen = true;
	}

	async function refreshProfileAndAccounts() {
		await Promise.all([
			loadProfile(userId, range, analyticsMetric, selectedServerId, { forceDetail: true }),
			loadAccountsMeta()
		]);
	}

	async function handleAccountUpdated(updated: AccountResponse, notice: string) {
		accounts = accounts.map((a) => (a.id === updated.id ? updated : a));
		if (manageAccount?.id === updated.id) manageAccount = updated;
		actionNotice = notice;
		await refreshProfileAndAccounts();
	}

	async function handleAccountCreated(created: AccountResponse, linkedLabel?: string) {
		actionNotice = linkedLabel
			? `Created account '${created.username}' and linked it to ${linkedLabel}.`
			: `Created account '${created.username}'.`;
		await refreshProfileAndAccounts();
	}

	async function handleAccountDeleted(_deleted: AccountResponse, notice: string) {
		actionNotice = notice;
		await refreshProfileAndAccounts();
	}

	async function loadProfile(
		id: string,
		selectedRange: StatsRange,
		selectedMetric: AnalyticsMetricPreference,
		serverId: string | null,
		options: { forceDetail?: boolean } = {}
	) {
		if (!id) return;
		const isLatest = startProfileRequest();
		clearRefreshTimer();
		if (!authStore.isAdmin) {
			loading = false;
			refreshing = false;
			return;
		}

		const tz = resolveEffectiveTimeZone(preferencesStore.prefs.timeZone);
		const cacheKey = profileCacheKey(id, selectedRange, selectedMetric, serverId, tz);
		const cached = options.forceDetail ? null : readRouteCache<UserProfileSnapshot>(cacheKey);
		const sameProfileAndServer =
			!options.forceDetail &&
			loadedRouteUserId === id &&
			loadedServerId === serverId &&
			detail !== null;

		if (cached) {
			if (!sameProfileAndServer) {
				detail = cached.detail;
			}
			stats = cached.stats;
			loadedRouteUserId = id;
			loadedServerId = serverId;
			loading = false;
		} else if (!detail || loadedRouteUserId !== id) {
			detail = null;
			stats = null;
			loadedRouteUserId = null;
			loadedServerId = null;
			loading = true;
		}

		if (detail !== null && cached === null) {
			refreshTimer = setTimeout(() => {
				if (isLatest()) refreshing = true;
			}, 150);
		}
		error = null;
		const statsQuery = {
			range: selectedRange,
			metric: selectedMetric,
			...(serverId ? { serverId } : {}),
			...(tz ? { tz } : {})
		};
		try {
			if (sameProfileAndServer && detail !== null) {
				const sRes = await api.GET('/api/v1/users/{id}/stats', {
					params: {
						path: { id },
						query: statsQuery
					}
				});
				if (!isLatest()) return;
				const nextStats = unwrap(sRes);
				stats = nextStats;
				writeRouteCache<UserProfileSnapshot>(cacheKey, {
					detail,
					stats: nextStats
				});
			} else {
				const [dRes, sRes] = await Promise.all([
					api.GET('/api/v1/users/{id}', {
						params: {
							path: { id },
							...(serverId ? { query: { serverId } } : {})
						}
					}),
					api.GET('/api/v1/users/{id}/stats', {
						params: {
							path: { id },
							query: statsQuery
						}
					})
				]);
				if (!isLatest()) return;
				const nextDetail = unwrap(dRes);
				const nextStats = unwrap(sRes);
				detail = nextDetail;
				stats = nextStats;
				loadedRouteUserId = id;
				loadedServerId = serverId;
				writeRouteCache<UserProfileSnapshot>(cacheKey, {
					detail: nextDetail,
					stats: nextStats
				});
			}
		} catch (e) {
			if (!isLatest()) return;
			error = e instanceof MiruApiError ? e.detail : 'Failed to load user profile';
		} finally {
			if (isLatest()) {
				clearRefreshTimer();
				loading = false;
				refreshing = false;
			}
		}
	}

	/** Reloads the profile for the server filter after a name was saved; the stats stay as they are. */
	async function refreshDetail() {
		const id = userId;
		const serverId = selectedServerId;
		try {
			const refreshed = unwrap(
				await api.GET('/api/v1/users/{id}', {
					params: {
						path: { id },
						...(serverId ? { query: { serverId } } : {})
					}
				})
			);
			if (id === userId && serverId === selectedServerId) {
				detail = refreshed;
				if (stats) {
					writeRouteCache<UserProfileSnapshot>(
						profileCacheKey(id, displayedRange, analyticsMetric, serverId, effectiveTimeZone),
						{ detail: refreshed, stats }
					);
				}
			}
		} catch {
			// The editor already said whether the name was saved; the profile shown is just a moment older.
		}
	}

	function handleNameSaved(saved: UserDetailResponse) {
		// The saved person is the whole of them; with a server picked, the page shows only that server's part.
		if (selectedServerId) {
			void refreshDetail();
		} else {
			detail = saved;
			if (stats) {
				writeRouteCache<UserProfileSnapshot>(
					profileCacheKey(userId, displayedRange, analyticsMetric, selectedServerId, effectiveTimeZone),
					{ detail: saved, stats }
				);
			}
		}
		if (authStore.principal?.accountId && saved.user.accountId === authStore.principal.accountId) {
			void authStore.refreshPrincipal();
		}
	}

	async function loadWrapped(
		id: string,
		year: number,
		selectedMetric: AnalyticsMetricPreference,
		preferredTimeZone: string | null
	) {
		if (!id || !authStore.isAdmin) return;
		const isLatest = startWrappedRequest();
		clearWrappedRefreshTimer();
		const tz = resolveEffectiveTimeZone(preferredTimeZone);
		const cacheKey = wrappedCacheKey(id, year, selectedMetric, tz);
		const cached = readRouteCache<WrappedStatsResponse>(cacheKey);
		if (cached) {
			wrapped = cached;
			loadedWrappedUserId = id;
			loadingWrapped = false;
		} else if (!wrapped || loadedWrappedUserId !== id) {
			wrapped = null;
			loadedWrappedUserId = null;
			loadingWrapped = true;
		} else {
			loadingWrapped = false;
		}
		if (wrapped !== null && cached === null) {
			wrappedRefreshTimer = setTimeout(() => {
				if (isLatest()) refreshingWrapped = true;
			}, 150);
		}
		wrappedError = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/stats/wrapped/{year}', {
					params: {
						path: { year },
						query: {
							userId: id,
							metric: selectedMetric,
							...(tz ? { tz } : {})
						}
					}
				})
			);
			if (!isLatest()) return;
			wrapped = res;
			loadedWrappedUserId = id;
			writeRouteCache(cacheKey, res);
		} catch (e) {
			if (!isLatest()) return;
			wrapped = null;
			loadedWrappedUserId = null;
			wrappedError = e instanceof MiruApiError ? e.detail : 'Failed to load Year in Review';
		} finally {
			if (isLatest()) {
				clearWrappedRefreshTimer();
				loadingWrapped = false;
				refreshingWrapped = false;
			}
		}
	}

	$effect(() => {
		if (selectedServerId && serversStore.loaded && !serversStore.byId(selectedServerId)) {
			selectedServerId = null;
		}
	});

	$effect(() => {
		if (!authStore.loading && !authStore.isAdmin) {
			void goto('/');
			return;
		}
		const id = userId;
		const r = range;
		const m = analyticsMetric;
		const sid = selectedServerId;
		void effectiveTimeZone;
		untrack(() => {
			void loadProfile(id, r, m, sid);
		});
	});

	$effect(() => {
		if (!authStore.loading && authStore.isAdmin && userId) {
			const id = userId;
			const year = wrappedYear;
			const m = analyticsMetric;
			const preferredTimeZone = preferencesStore.prefs.timeZone ?? null;
			untrack(() => {
				void loadWrapped(id, year, m, preferredTimeZone);
			});
		}
	});

	const activeHeaderStream = $derived(detail?.activeStreams[0] ?? null);
	const activeHeaderBadge = $derived(
		activeHeaderStream ? formatActiveStreamBadge(activeHeaderStream, showServerBadges) : null
	);

	const transcodeSummary = $derived.by(() => {
		if (!stats) return { value: '—', subtitle: 'No plays yet' };
		const total = stats.decisionBreakdown.total;
		const transcode = stats.decisionBreakdown.transcode;
		const hw = stats.decisionBreakdown.hwTranscode;
		const sw = Math.max(0, transcode - hw);
		if (total === 0) {
			return { value: '—', subtitle: 'No plays yet' };
		}
		if (transcode === 0) {
			return { value: 'None', subtitle: `0 of ${formatCount(total, 'play', 'plays')}` };
		}
		let subtitle: string;
		if (hw > 0 && sw > 0) {
			subtitle = `${hw.toLocaleString()} HW · ${sw.toLocaleString()} SW`;
		} else if (hw > 0) {
			subtitle = formatCount(hw, 'HW transcode', 'HW transcodes');
		} else {
			subtitle = formatCount(sw, 'SW transcode', 'SW transcodes');
		}
		return {
			value: formatStatPercent(stats.decisionBreakdown.transcodePercent),
			subtitle
		};
	});

	const topPlayerPlatforms = $derived.by<PlayerPlatformStatDto[]>(() => {
		if (!stats) return [];
		if (Array.isArray(stats.topPlayerPlatforms)) {
			return stats.topPlayerPlatforms;
		}
		return (stats.topPlatforms ?? []).map((p) => ({
			player: p.platform,
			platform: null,
			playCount: p.playCount,
			watchDurationSec: p.watchDurationSec,
			percent: p.percent
		}));
	});

	function formatPlayerPlatformRow(item: {
		player: string;
		platform?: string | null;
	}): { primary: string; secondary: string | null } {
		const rawPlayer = item.player.trim();
		const rawPlatform = item.platform?.trim() || null;
		const playerKnown = rawPlayer.length > 0 && rawPlayer.toLowerCase() !== 'unknown';
		const platformKnown = rawPlatform !== null && rawPlatform.toLowerCase() !== 'unknown';

		if (!playerKnown && platformKnown) {
			return { primary: rawPlatform, secondary: null };
		}
		const primary = rawPlayer || 'Unknown';
		if (!platformKnown || primary.toLowerCase() === rawPlatform.toLowerCase()) {
			return { primary, secondary: null };
		}
		return { primary, secondary: rawPlatform };
	}
</script>

<svelte:head>
	<title>{detail ? `${detail.user.displayName || detail.user.username} · Users · Miru` : 'User Profile · Miru'}</title>
</svelte:head>

<div class="flex flex-col gap-5">
	{#if !authStore.isAdmin}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			Administrator role is required to view user profiles.
		</div>
	{:else if error}
		<div class="flex flex-col gap-3">
			<PageHeader title="User profile" back={{ href: '/users', label: 'Users' }} />
			<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
				{error}
			</div>
		</div>
	{:else if loading && !detail}
		<div class="rounded-xl border border-border bg-surface p-10 text-center text-xs text-fg-muted shadow-xs dark:shadow-none">
			Loading user profile…
		</div>
	{:else if detail && stats}
		<PageHeader back={{ href: '/users', label: 'Users' }}>
			{#snippet leading()}
				<ProxiedImage
					src={detail!.user.avatarUrl}
					alt=""
					fallbackLabel={detail!.user.displayName || detail!.user.username}
					variant="avatar"
					class="h-14 w-14 text-xl"
				/>
			{/snippet}
			{#snippet heading()}
				{#key userId}
					<UserNameEditor
						user={detail!.user}
						profiles={linkedProfiles}
						canEdit={authStore.isAdmin}
						onsaved={handleNameSaved}
					/>
				{/key}
			{/snippet}
			{#snippet badges()}
				{#if linkedAccount?.disabled}
					<StatusBadge tone="danger">Disabled</StatusBadge>
				{:else if linkedAccount?.role === 'ADMIN'}
					<Tag tone="primary">Admin</Tag>
				{:else if linkedAccount}
					<Tag tone="neutral">{linkedAccount.authProvider === 'OIDC' ? 'SSO User' : 'User'}</Tag>
				{/if}
				{#if showServerBadges}
					{#each linkedProfiles as profile (profile.userId)}
						<ServerBadge
							serverId={profile.serverId}
							serverType={profile.serverType}
							serverName={profile.serverName}
						/>
					{/each}
				{/if}
				{#if activeHeaderBadge}
					<StatusBadge
						tone={activeHeaderBadge.tone}
						pulse={activeHeaderBadge.pulse}
					>
						{activeHeaderBadge.label}{#if detail!.activeStreams.length > 1} (+{detail!.activeStreams.length - 1}){/if}
					</StatusBadge>
				{/if}
			{/snippet}
			{#snippet details()}
				<p class="text-xs text-fg-secondary">
					{#if linkedAccount}
						@{linkedAccount.username}{linkedAccount.email ? ` · ${linkedAccount.email}` : ''} ·
					{/if}
					{#if linkedProfiles.length > 1}
						Linked across {formatCount(linkedProfiles.length, 'server', 'servers')} · {#if detail!.user.isStreaming}Active now{:else}Last seen <Timestamp at={detail!.user.lastSeenAtMs} />{/if}
					{:else}
						External ID #{detail!.user.externalUserId} · {#if detail!.user.isStreaming}Active now{:else}Last seen <Timestamp at={detail!.user.lastSeenAtMs} />{/if}
					{/if}
				</p>
			{/snippet}
			{#snippet actions()}
				<div class="flex flex-wrap items-center gap-2">
					{#if accountsEnabled}
						{#if linkedAccount}
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={() => openManageAccount(linkedAccount)}
							>
								<SlidersHorizontal class="h-3.5 w-3.5" />
								Manage
							</Button>
						{:else if authStore.localEnabled || accounts.length > 0}
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={() => (linkSheetOpen = true)}
							>
								<Link2 class="h-3.5 w-3.5" />
								Connect Account
							</Button>
						{/if}
					{/if}
					<RangeTabs value={range} onchange={(r) => (range = r)} />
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
				selectedServerId = serverId;
			}}
		/>

		<div class={cn('flex flex-col gap-5 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
			<!-- KPIs (Plays, Watch Time, Avg Completion, Longest Binge Streak, Direct Play, Transcodes) -->
			<section class="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:gap-4">
				<KpiCard
					label={`Plays (${displayedRange})`}
					value={stats.totalPlays.toLocaleString()}
					subtitle={detail.totalPlays > 0 ? `${formatCount(detail.totalPlays, 'lifetime play', 'lifetime plays')}` : 'No plays yet'}
				/>
				<KpiCard
					label={`Watch Time (${displayedRange})`}
					value={stats.totalPlays > 0 ? formatDurationSec(stats.totalWatchDurationSec) : '—'}
					subtitle={detail.totalPlays > 0 ? `${formatDurationSec(detail.totalWatchDurationSec)} lifetime` : 'No plays yet'}
				/>
				<KpiCard
					label="Avg Completion"
					value={stats.totalPlays > 0 ? formatStatPercent(stats.averageCompletionPercent) : '—'}
					subtitle={stats.totalPlays > 0 ? formatCount(stats.completedPlays, 'completed play', 'completed plays') : 'No plays yet'}
				/>
				<KpiCard
					label="Longest Binge Streak"
					value={stats.totalPlays > 0 ? formatCount(stats.longestBingeStreakDays, 'day', 'days') : '—'}
					subtitle={stats.totalPlays > 0 ? `Peak ${formatCount(stats.maxDailyPlays, 'play', 'plays')} in a day` : 'No plays yet'}
				/>
				<KpiCard
					label="Direct Play"
					value={stats.decisionBreakdown.total > 0 ? formatStatPercent(stats.decisionBreakdown.directPlayPercent) : '—'}
					subtitle={stats.decisionBreakdown.total > 0
						? `${stats.decisionBreakdown.directPlay} Direct Play · ${stats.decisionBreakdown.directStream} Direct Stream`
						: 'No plays yet'}
				/>
				<KpiCard
					label="Transcodes"
					value={transcodeSummary.value}
					subtitle={transcodeSummary.subtitle}
				/>
			</section>

			<!-- Highlights / Year in Review (Wrapped) Section -->
			<WrappedSection
				{wrapped}
				loading={loadingWrapped}
				refreshing={refreshingWrapped && !refreshing}
				error={wrappedError}
				year={wrappedYear}
				years={availableYears}
				onyearchange={(year) => (wrappedYear = year)}
				subjectName={detail.user.displayName || detail.user.username || 'User'}
				{analyticsMetric}
				fullPageHref={wrappedFullPageHref}
			/>

			<!-- Daily Activity + Most Rewatched + Players & OS -->
			<section class="grid grid-cols-1 gap-4 lg:grid-cols-2">
				<DailyActivityPanel
					playsPerDay={stats.playsPerDay}
					range={displayedRange}
					metric={analyticsMetric}
					selectedServerId={userServerId}
					timeZone={stats.timeZone ?? effectiveTimeZone}
					{userId}
					{loading}
					smoothHeight
					class="lg:col-span-2"
				/>

				<div use:smoothResize class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
					<div class="flex flex-col gap-3">
						<div class="flex items-center justify-between gap-2">
							<h2 class="font-heading text-sm font-semibold text-fg-primary">Most Rewatched</h2>
						</div>
						{#if stats.mostRewatched.length === 0}
							<EmptyState compact title="Nothing watched twice in this range" />
						{:else}
							<div class="flex flex-col gap-2">
								{#each stats.mostRewatched.slice(0, 4) as item, idx (item.ratingKey)}
									<button
										type="button"
										onclick={(e) => {
											const sid = item.serverId?.trim() || userServerId || null;
											void mediaDetailsModal.open(item.ratingKey, {
												...(sid ? { serverId: sid } : {}),
												mediaAvailable: item.mediaAvailable,
												title: item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title,
												serverName: sid ? serversStore.byId(sid)?.name : null,
												anchorEl: e.currentTarget
											});
										}}
										class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
												{String(idx + 1).padStart(2, '0')}
											</span>
											<div class="min-w-0">
												<p class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors motion-reduce:transition-none group-hover:text-cyan-hi">
													{item.grandparentTitle ? `${item.grandparentTitle} · ${item.title}` : item.title}
												</p>
												<p class="font-mono text-xs text-fg-muted tabular-nums">
													{formatRewatchedMeta(item)}
												</p>
											</div>
										</div>
										<div class="flex shrink-0 items-center gap-1.5">
											<Tag tone="neutral" mono>{rewatchBadgeCount(item)}x</Tag>
											<ChevronRight
												class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-cyan-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
												aria-hidden="true"
											/>
										</div>
									</button>
								{/each}
							</div>
						{/if}
					</div>
				</div>

				<div use:smoothResize class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
					<div class="flex flex-col gap-3">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">Players &amp; OS</h2>
						{#if topPlayerPlatforms.length === 0}
							<EmptyState compact title="No plays in this range" />
						{:else}
							{#each topPlayerPlatforms.slice(0, 4) as entry, idx}
								{@const label = formatPlayerPlatformRow(entry)}
								<div class="flex flex-col gap-1">
									<div class="flex items-center justify-between gap-2 text-xs">
										<span
											class="min-w-0 truncate"
											title={label.secondary ? `${label.primary} · ${label.secondary}` : label.primary}
										>
											<span class="font-medium text-fg-primary">{label.primary}</span>{#if label.secondary}<span class="text-fg-muted"> · {label.secondary}</span>{/if}
										</span>
										<span class="shrink-0 font-mono text-xs text-fg-secondary tabular-nums">
											{analyticsMetric === 'duration' ? formatDurationSec(entry.watchDurationSec) : entry.playCount} · {formatStatPercent(entry.percent)}
										</span>
									</div>
									<div class="h-1.5 w-full overflow-hidden rounded-full bg-subtle">
										<div
											class={`h-full w-full origin-left rounded-full transition-transform duration-500 ease-[var(--ease-out-quart)] motion-reduce:transition-none ${idx === 0 ? 'bg-chart-1' : 'bg-chart-2'}`}
											style:transform={statBarScale(entry.percent)}
										></div>
									</div>
								</div>
							{/each}
						{/if}
					</div>

					{#if stats.libraryBreakdown.length > 0}
						<div class="flex flex-wrap gap-1.5 border-t border-border pt-3">
							{#each stats.libraryBreakdown as lib}
								<Tag tone="neutral">
									{lib.librarySectionTitle || 'Unknown library'} · {formatStatPercent(lib.percent, 0)}
								</Tag>
							{/each}
						</div>
					{/if}
				</div>
			</section>

			<!-- Recent Plays -->
			<section use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
				<div class="flex items-center justify-between">
					<h2 class="font-heading text-sm font-semibold text-fg-primary">Recent Plays</h2>
					<a
						href={userHistoryHref}
						class="inline-flex min-h-6 items-center rounded-md font-heading text-xs font-semibold text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						View full history →
					</a>
				</div>

				{#if detail.recentPlays.length === 0}
					<EmptyState compact title="No plays yet" />
				{:else}
					<div class="flex flex-col gap-2">
						{#each detail.recentPlays.slice(0, 6) as play (play.id)}
							<PlayRow
								play={{ ...play, serverId: play.serverId ?? detail.user.serverId }}
								showUser={false}
								showServer={serversStore.hasMultipleServers ||
									linkedProfiles.length > 1 ||
									serversStore.isDisconnected(play.serverId)}
								inset
								clickableCard
							/>
						{/each}
					</div>
				{/if}
			</section>
		</div>
	{/if}
</div>

{#if accountsEnabled && detail}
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

	<CreateAccountSheet
		bind:open={createOpen}
		initialLinkedMediaUser={detail.user}
		oncreated={handleAccountCreated}
	/>

	<LinkMediaUserSheet
		bind:open={linkSheetOpen}
		mediaUser={detail.user}
		{accounts}
		onselectaccount={(acc, mu) => openManageAccount(acc, mu.id)}
		oncreateaccount={() => (createOpen = true)}
	/>
{/if}
