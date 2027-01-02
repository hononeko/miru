<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import { page } from '$app/state';
	import { goto } from '$app/navigation';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountResponse,
		ActiveStreamDto,
		AnalyticsMetricPreference,
		LinkedUserProfileDto,
		MediaRequestSummaryResponse,
		PlayerPlatformStatDto,
		StatsRange,
		UpdateUserTrackingResponse,
		UserDetailResponse,
		UserStatsResponse,
		UserSummaryDto,
		WrappedStatsResponse
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import RangeTabs from '$components/ui/RangeTabs.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import DailyActivityPanel from '$components/miru/DailyActivityPanel.svelte';
	import PlayRow from '$components/miru/PlayRow.svelte';
	import KpiCard from '$components/miru/KpiCard.svelte';
	import UserNameEditor from '$components/miru/UserNameEditor.svelte';
	import WrappedSection from '$components/miru/WrappedSection.svelte';
	import ModeCrossfade from '$components/ui/ModeCrossfade.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowDown from '@lucide/svelte/icons/arrow-down';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Link2 from '@lucide/svelte/icons/link-2';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import X from '@lucide/svelte/icons/x';
	import {
		accountLabel,
		formatExternalUserId,
		isNoAuthAccount,
		setPendingUsersNotice
	} from '$lib/accounts';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { prefersReducedMotion } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import {
		buildAccountCreatedNotice,
		createUserManagementSheetLoaders,
		fetchAccountsMetaSnapshot,
		patchAccountInMetaCache,
		upsertAccountInMetaCache,
		type AccountsCacheSnapshot,
		type ActionNotice,
		type ManageTab
	} from '$lib/userAccounts.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { formatDurationSec, getZonedDateTimeParts } from '$lib/format/datetime';
	import { formatCount, formatStatPercent, statBarScale } from '$lib/format/numbers';
	import { formatActiveStreamBadge } from '$lib/format/streams';
	import {
		formatTrackingToggleNotice,
		getTrackingIgnoreSummary,
		isAnonymousExternalUserId,
		sortByServerOrder
	} from '$lib/trackingIgnore';
	import { cn } from '$lib/utils';
	import { formatRewatchedMeta, rewatchBadgeCount } from '$lib/wrappedRanking';
	import { resolveEffectiveTimeZone } from '$lib/wrappedHighlights';
	import {
		getDefaultWrappedYear,
		getWrappedYearOptions,
		isCompletedWrappedYear,
		isWrappedSeason
	} from '$lib/wrappedSeason';

	function sameUserKeySegment(prevKey: string, nextKey: string): boolean {
		const prevParts = prevKey.split(':');
		const nextParts = nextKey.split(':');
		return prevParts[0] === nextParts[0] && prevParts[1] === nextParts[1] && prevParts[2] === nextParts[2];
	}

	const defaultRange = $derived(preferencesStore.prefs.defaultStatsRange);
	let coldRangeOverride = $state<StatsRange | null>(null);
	let localRangeOverride = $derived<StatsRange>(defaultRange);
	const range = $derived<StatsRange>(coldRangeOverride ?? localRangeOverride);

	function selectRange(next: StatsRange) {
		if (!preferencesStore.loaded) {
			coldRangeOverride = next;
		} else {
			coldRangeOverride = null;
			localRangeOverride = next;
		}
	}
	let selectedServerId = $state<string | null>(null);

	const defaultWrappedYear = $derived(
		getDefaultWrappedYear(new Date(), preferencesStore.prefs.timeZone)
	);
	let wrappedYearOverride = $state<number | null>(null);
	const wrappedYear = $derived<number>(wrappedYearOverride ?? defaultWrappedYear);

	const {
		createAccountSheet,
		createUnclaimedProfileSheet,
		manageAccountSheet,
		linkMediaUserSheet,
		ignoreTrackingConfirmDialog
	} = createUserManagementSheetLoaders();
	let actionNotice = $state<ActionNotice | null>(null);
	let manageOpen = $state(false);
	let manageMounted = $state(false);
	let manageAccount = $state<AccountResponse | null>(null);
	let managePreselectMediaUserId = $state<string | null>(null);
	let manageInitialTab = $state<ManageTab>('profile');
	let createOpen = $state(false);
	let createMounted = $state(false);
	let createUnclaimedOpen = $state(false);
	let createUnclaimedMounted = $state(false);
	let linkSheetOpen = $state(false);
	let linkSheetMounted = $state(false);
	let redirectedAfterDelete = $state(false);
	let trackingConfirmOpen = $state(false);
	let trackingConfirmMounted = $state(false);
	let trackingConfirmProfile = $state<LinkedUserProfileDto | null>(null);
	let trackingConfirmTriggerEl = $state<HTMLButtonElement | null>(null);
	let trackingBusyUserId = $state<string | null>(null);

	$effect(() => {
		if (manageMounted || manageOpen) {
			void manageAccountSheet.load();
		}
	});

	$effect(() => {
		if (authStore.localEnabled && (createMounted || createOpen)) {
			void createAccountSheet.load();
		}
	});

	$effect(() => {
		if (createUnclaimedMounted || createUnclaimedOpen) {
			void createUnclaimedProfileSheet.load();
		}
	});

	$effect(() => {
		if (linkSheetMounted || linkSheetOpen) {
			void linkMediaUserSheet.load();
		}
	});

	$effect(() => {
		if (trackingConfirmMounted || trackingConfirmOpen) {
			void ignoreTrackingConfirmDialog.load();
		}
	});

	const accountsEnabled = $derived(authStore.isAdmin);

	$effect(() => {
		if (!authStore.loading && !authStore.isAdmin) {
			void goto('/');
		}
	});

	$effect(() => {
		if (
			selectedServerId &&
			serversStore.loaded &&
			(!serversStore.byId(selectedServerId) || !serversStore.supportsUserIdentity(selectedServerId))
		) {
			selectedServerId = null;
		}
	});

	const userId = $derived(page.params.id ?? '');
	let lastRouteUserId = untrack(() => userId);

	$effect(() => {
		const nextId = userId;
		if (nextId !== lastRouteUserId) {
			lastRouteUserId = nextId;
			coldRangeOverride = null;
			localRangeOverride = untrack(() => defaultRange);
			wrappedYearOverride = null;
			actionNotice = null;
			selectedServerId = null;
			manageOpen = false;
			manageAccount = null;
			managePreselectMediaUserId = null;
			manageInitialTab = 'profile';
			createOpen = false;
			createUnclaimedOpen = false;
			linkSheetOpen = false;
			redirectedAfterDelete = false;
			trackingConfirmOpen = false;
			trackingConfirmProfile = null;
			trackingConfirmTriggerEl = null;
			trackingBusyUserId = null;
		}
	});

	const analyticsMetric = $derived<AnalyticsMetricPreference>(
		preferencesStore.prefs.analyticsMetric
	);
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	const detailQuery = createMiruQuery<UserDetailResponse>(() => {
		const id = userId;
		const sid = selectedServerId;
		return {
			key: id ? queryKeys.userDetail(id, sid) : null,
			enabled: !redirectedAfterDelete && !authStore.loading && authStore.isAdmin && Boolean(id),
			keepPreviousData: sameUserKeySegment,
			fallbackError: 'Failed to load user profile',
			fetcher: (signal) =>
				api
					.GET('/api/v1/users/{id}', {
						params: {
							path: { id },
							...(sid ? { query: { serverId: sid } } : {})
						},
						signal
					})
					.then(unwrap)
		};
	});

	const statsQuery = createMiruQuery<UserStatsResponse>(() => {
		const id = userId;
		const r = range;
		const m = analyticsMetric;
		const sid = selectedServerId;
		const tz = effectiveTimeZone;
		return {
			key: id ? queryKeys.userStats(id, r, m, sid, tz) : null,
			enabled:
				!redirectedAfterDelete &&
				!authStore.loading &&
				!preferencesStore.awaitingInitialLoad &&
				authStore.isAdmin &&
				Boolean(id),
			keepPreviousData: sameUserKeySegment,
			fallbackError: 'Failed to load user statistics',
			fetcher: (signal) =>
				api
					.GET('/api/v1/users/{id}/stats', {
						params: {
							path: { id },
							query: {
								range: r,
								metric: m,
								...(sid ? { serverId: sid } : {}),
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const wrappedQuery = createMiruQuery<WrappedStatsResponse>(() => {
		const id = userId;
		const year = wrappedYear;
		const m = analyticsMetric;
		const tz = effectiveTimeZone;
		const completed = isCompletedWrappedYear(year, new Date(), preferencesStore.prefs.timeZone);
		return {
			key: id ? queryKeys.userWrapped(id, year, m, tz) : null,
			enabled:
				!redirectedAfterDelete &&
				!authStore.loading &&
				!preferencesStore.awaitingInitialLoad &&
				authStore.isAdmin &&
				Boolean(id),
			staleTimeMs: completed ? ROUTE_CACHE_TTL_MS : 0,
			keepPreviousData: sameUserKeySegment,
			clearOnError: true,
			fallbackError: 'Failed to load Year in Review',
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/wrapped/{year}', {
						params: {
							path: { year },
							query: {
								userId: id,
								metric: m,
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const accountsMetaQuery = createMiruQuery<AccountsCacheSnapshot>(() => ({
		key: queryKeys.usersAccountsMeta(),
		enabled: !redirectedAfterDelete && accountsEnabled && Boolean(userId),
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fallbackError: 'Failed to load account metadata',
		fetcher: fetchAccountsMetaSnapshot
	}));

	const detail = $derived(detailQuery.data);
	const recentPlaysWithServer = $derived(
		detail
			? detail.recentPlays.slice(0, 6).map((play) => ({
					...play,
					serverId: play.serverId ?? detail.user.serverId
				}))
			: []
	);
	const stats = $derived(statsQuery.data);
	const detailLoading = $derived(detailQuery.loading);
	const statsLoading = $derived(statsQuery.loading || preferencesStore.awaitingInitialLoad);
	const refreshing = $derived(detailQuery.refreshing || statsQuery.refreshing);
	const detailError = $derived(detailQuery.error);
	const statsError = $derived(statsQuery.error);

	const wrapped = $derived(wrappedQuery.data);
	const loadingWrapped = $derived(wrappedQuery.loading || preferencesStore.awaitingInitialLoad);
	const refreshingWrapped = $derived(wrappedQuery.refreshing);
	const wrappedError = $derived(wrappedQuery.error);

	const accounts = $derived(accountsMetaQuery.data?.accounts ?? []);
	const emailLinkingEnabled = $derived(accountsMetaQuery.data?.emailLinkingEnabled ?? false);
	const unmergedMediaUsers = $derived(accountsMetaQuery.data?.unmergedMediaUsers ?? []);
	const accountsMetaReady = $derived(accountsMetaQuery.hasLoaded && !accountsMetaQuery.error);
	const accountsMetaError = $derived(accountsMetaQuery.error);
	const filteredServerName = $derived(
		selectedServerId
			? (serversStore.disambiguatedNamesById.get(selectedServerId) ??
					serversStore.byId(selectedServerId)?.name ??
					null)
			: null
	);

	const linkedProfiles = $derived.by<LinkedUserProfileDto[]>(() => {
		if (!detail) return [];
		if (detail.user.linkedProfiles && detail.user.linkedProfiles.length > 0) {
			return sortByServerOrder(
				detail.user.linkedProfiles,
				serversStore.servers.map((s) => s.id)
			);
		}
		// Never synthesize a media-user profile from a Miru accountId (e.g. when a server filter
		// excludes all linked profiles for a multi-server account); PUT /users/{id}/tracking requires users.id.
		if (detail.user.accountId) {
			return [];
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
				lastSeenAtMs: detail.user.lastSeenAtMs,
				trackingIgnored: detail.user.trackingIgnored ?? false
			}
		];
	});
	const toggleableProfiles = $derived(
		linkedProfiles.filter((p) => !isAnonymousExternalUserId(p.externalUserId))
	);
	const trackingSummary = $derived(getTrackingIgnoreSummary(toggleableProfiles));
	const ignoredServerNames = $derived.by(() =>
		toggleableProfiles
			.filter((p) => Boolean(p.trackingIgnored))
			.map((p) => p.serverName || p.serverId)
	);
	let serverTrackingSectionEl = $state<HTMLElement | null>(null);
	let serverTrackingHighlighted = $state(false);
	let highlightTimer: ReturnType<typeof setTimeout> | null = null;

	onDestroy(() => {
		if (highlightTimer !== null) {
			clearTimeout(highlightTimer);
			highlightTimer = null;
		}
	});

	function scrollToServerTracking() {
		const el = serverTrackingSectionEl;
		if (!el) return;
		el.scrollIntoView({
			behavior: prefersReducedMotion() ? 'auto' : 'smooth',
			block: 'center'
		});
		el.focus({ preventScroll: true });
		if (highlightTimer !== null) clearTimeout(highlightTimer);
		serverTrackingHighlighted = true;
		highlightTimer = setTimeout(() => {
			serverTrackingHighlighted = false;
			highlightTimer = null;
		}, 1400);
	}
	const showServerBadges = $derived(
		serversStore.hasMultipleServers ||
			linkedProfiles.length > 1 ||
			linkedProfiles.some((p) => serversStore.isDisconnected(p.serverId))
	);
	const userServerId = $derived(
		selectedServerId ?? (linkedProfiles.length <= 1 ? detail?.user.serverId?.trim() || null : null)
	);
	const displayedRange = $derived<StatsRange>(
		stats?.range === '7d' || stats?.range === '30d' || stats?.range === '90d' || stats?.range === 'all'
			? stats.range
			: range
	);
	const emptyRangeCopy = $derived(
		displayedRange === 'all' ? 'No plays yet' : `No plays in ${displayedRange}`
	);

	const userHistoryHref = $derived.by(() => {
		const params = new URLSearchParams();
		if (userId) params.set('userId', userId);
		if (selectedServerId) params.set('serverId', selectedServerId);
		const qs = params.toString();
		return qs ? `/history?${qs}` : '/history';
	});

	const canQueryRequestSources = $derived(
		authStore.isAdmin &&
			capabilitiesStore.mediaRequestsEnabled &&
			(capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer)
	);

	const requestsSummaryQuery = createMiruQuery<MediaRequestSummaryResponse | null>(() => ({
		key: canQueryRequestSources ? queryKeys.adminRequestsSummary() : null,
		enabled: canQueryRequestSources,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/requests/summary', { signal })
				.then((res) => res.data ?? null)
				.catch(() => null)
	}));

	const requestsEnabled = $derived(
		canQueryRequestSources && requestsSummaryQuery.data?.hasSources === true
	);

	const userRequestsHref = $derived.by(() => {
		if (!requestsEnabled || !detail) return null;
		const targetId = detail.user.accountId?.trim() || detail.user.id?.trim() || userId.trim();
		if (!targetId) return null;
		const displayName = (detail.user.displayName || detail.user.username || '').trim();
		const nameParam = displayName ? `&requesterName=${encodeURIComponent(displayName)}` : '';
		return `/requests?view=all&requesterId=${encodeURIComponent(targetId)}${nameParam}`;
	});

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

	const wrappedSeason = $derived(isWrappedSeason(new Date(), preferencesStore.prefs.timeZone));
	const wrappedFullPageHref = $derived.by(() => {
		if (!detail || !wrappedSeason) return null;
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

	function openManageAccount(
		acc: AccountResponse,
		preselectMediaUserId: string | null = null,
		initialTab: ManageTab = 'profile'
	) {
		manageAccount = acc;
		managePreselectMediaUserId = preselectMediaUserId;
		manageInitialTab = initialTab;
		manageMounted = true;
		manageOpen = true;
	}

	function openCreateAccount() {
		createMounted = true;
		createOpen = true;
	}

	function openCreateUnclaimedProfile() {
		createUnclaimedMounted = true;
		createUnclaimedOpen = true;
	}

	function openLinkSheet() {
		linkSheetMounted = true;
		linkSheetOpen = true;
	}

	async function handleAccountUpdated(updated: AccountResponse, notice: string) {
		patchAccountInMetaCache(updated);
		if (manageAccount?.id === updated.id) manageAccount = updated;
		actionNotice = { tone: 'success', message: notice };
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
	}

	async function handleAccountCreated(
		created: AccountResponse,
		linkedLabel?: string,
		linkError?: string
	) {
		upsertAccountInMetaCache(created);
		actionNotice = buildAccountCreatedNotice(
			created,
			detail?.user ?? null,
			'this media-server user',
			linkedLabel,
			linkError
		);
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
	}

	async function handleUnclaimedCreated(created: AccountResponse) {
		actionNotice = {
			tone: 'success',
			message: `Created unclaimed profile '${accountLabel(created)}'.`
		};
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
	}

	async function handleAccountDeleted(deleted: AccountResponse, notice: string) {
		const deletedCurrentRoute =
			userId === deleted.id ||
			(detail?.user.id === deleted.id &&
				!(detail.user.linkedProfiles ?? []).some((p) => p.userId === userId));
		if (deletedCurrentRoute) {
			redirectedAfterDelete = true;
			setPendingUsersNotice(notice);
			await invalidateMiruQueries('users:', 'history:users:');
			await goto('/users', { replaceState: true });
			return;
		}
		actionNotice = { tone: 'success', message: notice };
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
	}

	async function handleTrackingChanged(
		result: UpdateUserTrackingResponse,
		notice: string,
		undoAction?: ActionNotice['undoAction']
	) {
		await invalidateMiruQueries('users:', 'user:', 'admin:console', 'admin:guardrails');
		if (result.discardedStreamCount > 0 && !streamsStore.isLive) {
			void streamsStore.refresh().catch(() => {});
		}
		trackingBusyUserId = null;
		actionNotice = {
			tone: 'success',
			message: notice,
			...(undoAction ? { undoAction } : {})
		};
	}

	async function toggleProfileTracking(
		profile: LinkedUserProfileDto,
		trackingIgnored: boolean
	): Promise<string | null> {
		trackingBusyUserId = profile.userId;
		try {
			const res = unwrap(
				await api.PUT('/api/v1/users/{id}/tracking', {
					params: { path: { id: profile.userId } },
					body: { trackingIgnored }
				})
			);
			const notice = formatTrackingToggleNotice({
				label: profile.displayName || profile.username,
				serverName: profile.serverName,
				trackingIgnored: res.trackingIgnored,
				discardedStreamCount: res.discardedStreamCount
			});
			const undoAction = !res.trackingIgnored
				? {
						label: 'Turn off again',
						onclick: (triggerEl: HTMLButtonElement) =>
							requestToggleProfileTracking(profile, true, triggerEl)
					}
				: undefined;
			await handleTrackingChanged(res, notice, undoAction);
			return null;
		} catch (err) {
			const message = err instanceof MiruApiError ? err.detail : 'Failed to update tracking setting';
			if (!trackingIgnored) {
				actionNotice = { tone: 'warning', message };
			}
			return message;
		} finally {
			trackingBusyUserId = null;
		}
	}

	function requestToggleProfileTracking(
		profile: LinkedUserProfileDto,
		nextIgnored: boolean,
		triggerEl: HTMLButtonElement | null
	) {
		if (trackingBusyUserId !== null) return;
		if (nextIgnored) {
			trackingConfirmProfile = profile;
			trackingConfirmTriggerEl = triggerEl;
			trackingConfirmMounted = true;
			trackingConfirmOpen = true;
			return;
		}
		void toggleProfileTracking(profile, false);
	}

	async function handleConfirmIgnoreProfile(): Promise<string | null> {
		const profile = trackingConfirmProfile;
		if (!profile) return null;
		return toggleProfileTracking(profile, true);
	}

	const trackingConfirmActiveStreams = $derived.by(() => {
		const profile = trackingConfirmProfile;
		if (!profile) return 0;
		return effectiveActiveStreams.filter(
			(s) => s.user.id === profile.userId && s.serverId === profile.serverId
		).length;
	});

	function handleNameSaved(saved: UserDetailResponse) {
		// The saved person is the whole of them; with a server picked, the page shows only that server's part.
		if (selectedServerId) {
			void invalidateMiruQueries('users:', `user:detail:${userId}:`, 'history:users:');
		} else {
			detailQuery.setData(saved);
			void invalidateMiruQueries('users:', 'history:users:');
		}
		if (authStore.principal?.accountId && saved.user.accountId === authStore.principal.accountId) {
			void authStore.refreshPrincipal();
		}
	}

	const effectiveActiveStreams = $derived.by<ActiveStreamDto[]>(() => {
		if (!detail) return [];
		if (streamsStore.isLive) {
			const ids = new Set<string>([detail.user.id]);
			if (userId) ids.add(userId);
			if (detail.user.accountId) ids.add(detail.user.accountId);
			for (const p of linkedProfiles) ids.add(p.userId);
			return streamsStore.streams.filter(
				(s) => ids.has(s.user.id) && (!selectedServerId || s.serverId === selectedServerId)
			);
		}
		return detail.activeStreams;
	});

	const activeHeaderStream = $derived(effectiveActiveStreams[0] ?? null);
	const activeHeaderStreamLive = $derived.by(() => {
		if (!activeHeaderStream || !streamsStore.isLive || serversStore.stale) return false;
		const srv = serversStore.byId(activeHeaderStream.serverId);
		return !srv || srv.reachable;
	});
	const activeHeaderBadge = $derived(
		activeHeaderStream
			? formatActiveStreamBadge(activeHeaderStream, showServerBadges, {
					live: activeHeaderStreamLive
				})
			: null
	);
	const isLiveStreamingNow = $derived(
		effectiveActiveStreams.length > 0 && activeHeaderStreamLive
	);

	const transcodeSummary = $derived.by(() => {
		if (!stats) return { value: '—', subtitle: emptyRangeCopy };
		const total = stats.decisionBreakdown.total;
		const transcode = stats.decisionBreakdown.transcode;
		const hw = stats.decisionBreakdown.hwTranscode;
		const audio = stats.decisionBreakdown.audioTranscode ?? 0;
		const sw = Math.max(0, transcode - hw - audio);
		if (total === 0) {
			return { value: '—', subtitle: emptyRangeCopy };
		}
		if (transcode === 0) {
			return { value: 'None', subtitle: `0 of ${formatCount(total, 'play', 'plays')}` };
		}
		const parts = [
			hw > 0 ? { short: `${hw.toLocaleString()} HW`, solo: formatCount(hw, 'HW transcode', 'HW transcodes') } : null,
			sw > 0 ? { short: `${sw.toLocaleString()} SW`, solo: formatCount(sw, 'SW transcode', 'SW transcodes') } : null,
			audio > 0
				? { short: `${audio.toLocaleString()} Audio`, solo: formatCount(audio, 'Audio transcode', 'Audio transcodes') }
				: null
		].filter((part): part is { short: string; solo: string } => part !== null);
		const subtitle =
			parts.length === 1
				? parts[0].solo
				: parts.length > 1
					? parts.map((part) => part.short).join(' · ')
					: formatCount(transcode, 'transcode', 'transcodes');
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
	{:else if detailError && !detail}
		<div class="flex flex-col gap-3">
			<PageHeader title="User profile" back={{ href: '/users', label: 'Users' }} />
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
			>
				<div class="flex min-w-0 flex-1 items-center gap-2">
					<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
					<span class="min-w-0 text-pretty">{detailError}</span>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() => {
						void detailQuery.refetch();
						void statsQuery.refetch();
						void invalidateMiruQueries('user:daily-media:');
					}}
					class="min-h-11 shrink-0 sm:min-h-8"
				>
					Retry
				</Button>
			</div>
		</div>
	{:else if detailLoading && !detail}
		<div role="status" aria-busy="true" class="flex flex-col gap-5">
			<span class="sr-only">Loading user profile…</span>
			<div class="flex items-center gap-3.5">
				<Skeleton rounded="full" class="h-12 w-12 shrink-0 sm:h-14 sm:w-14" />
				<div class="flex min-w-0 flex-1 flex-col gap-2">
					<Skeleton class="h-6 w-44 max-w-full" />
					<Skeleton tone="muted" class="h-3.5 w-60 max-w-full" />
				</div>
			</div>
			<div class="grid grid-cols-2 gap-3 sm:grid-cols-4">
				{#each [0, 1, 2, 3] as idx (idx)}
					<div class="flex flex-col gap-2 rounded-xl border border-border bg-surface p-4">
						<Skeleton tone="muted" class="h-3.5 w-20" />
						<Skeleton class="h-7 w-24" />
						<Skeleton tone="muted" class="h-3 w-28" />
					</div>
				{/each}
			</div>
			<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
				<Skeleton class="h-4 w-32" />
				<div class="flex h-44 items-end gap-2 rounded-lg bg-elevated/40 px-3 pt-4 pb-2.5">
					{#each [38, 64, 48, 82, 54, 72, 90, 60, 44, 74, 52, 40] as pct, idx (idx)}
						<div class="flex h-full flex-1 flex-col items-center justify-end gap-1.5">
							<Skeleton rounded="sm" class="w-full max-w-10" style={`height: ${pct}%`} />
							<Skeleton tone="muted" class="h-2.5 w-3/4 max-w-6" />
						</div>
					{/each}
				</div>
			</div>
		</div>
	{:else if detail}
		<PageHeader back={{ href: '/users', label: 'Users' }} actionsClass="w-full md:ml-auto md:w-auto md:justify-end">
			{#snippet leading()}
				<ProxiedImage
					src={detail!.user.avatarUrl}
					alt=""
					fallbackLabel={detail!.user.displayName || detail!.user.username}
					variant="avatar"
					width={56}
					height={56}
					eager
					class="h-12 w-12 text-lg sm:h-14 sm:w-14 sm:text-xl"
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
					<Tag tone="neutral">
						{linkedAccount.authProvider === 'UNCLAIMED'
							? 'Unclaimed'
							: linkedAccount.authProvider === 'OIDC'
								? 'SSO User'
								: 'User'}
					</Tag>
				{/if}
				{#if trackingSummary.badgeLabel}
					<StatusBadge tone="warning">
						{#snippet indicator()}
							<EyeOff class="h-3 w-3 shrink-0" aria-hidden="true" />
						{/snippet}
						{trackingSummary.badgeLabel}
					</StatusBadge>
				{/if}
			{/snippet}
			{#snippet meta()}
				<p class="text-xs text-fg-secondary">
					{#if linkedAccount && isNoAuthAccount(linkedAccount)}
						No-auth admin ·
					{:else if linkedAccount && linkedAccount.authProvider !== 'UNCLAIMED'}
						@{linkedAccount.username}{linkedAccount.email ? ` · ${linkedAccount.email}` : ''} ·
					{:else if detail!.user.username}
						@{detail!.user.username} ·
					{/if}
					{#if linkedProfiles.length > 1}
						Linked across {formatCount(linkedProfiles.length, 'server', 'servers')} · {#if isLiveStreamingNow}Active now{:else}Last seen <Timestamp at={detail!.user.lastSeenAtMs} />{/if}
					{:else}
						<span title={`External ID: ${detail!.user.externalUserId}`}>ID <span class="font-mono tabular-nums">#{formatExternalUserId(detail!.user.externalUserId)}</span></span> · {#if isLiveStreamingNow}Active now{:else}Last seen <Timestamp at={detail!.user.lastSeenAtMs} />{/if}
					{/if}
				</p>
			{/snippet}
			{#snippet details()}
				{#if (showServerBadges && linkedProfiles.length > 0) || activeHeaderBadge || userRequestsHref}
					<div class="flex flex-wrap items-center gap-x-2 gap-y-1.5">
						{#if showServerBadges}
							{#each linkedProfiles as profile (profile.userId)}
								<ServerBadge
									serverId={profile.serverId}
									serverType={profile.serverType}
									serverName={profile.serverName}
									trackingOff={linkedProfiles.length > 1 && Boolean(profile.trackingIgnored)}
								/>
							{/each}
						{/if}
						{#if activeHeaderBadge}
							<StatusBadge
								tone={activeHeaderBadge.tone}
								pulse={activeHeaderBadge.pulse}
								title={activeHeaderBadge.stale ? 'Live updates unavailable — status may be stale' : undefined}
								class="max-w-full"
							>
								<span class="truncate">
									{activeHeaderBadge.label}{#if effectiveActiveStreams.length > 1} (+{effectiveActiveStreams.length - 1}){/if}
								</span>
							</StatusBadge>
						{/if}
						{#if userRequestsHref}
							<a
								href={userRequestsHref}
								class="inline-flex min-h-11 items-center rounded-sm font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
							>
								View requests
							</a>
						{/if}
					</div>
				{/if}
			{/snippet}
			{#snippet actions()}
				<ServerFilterBar
					{selectedServerId}
					servers={serversStore.userIdentityServers}
					align="end"
					class="order-2 w-full md:order-1 md:w-auto md:self-center"
					onchange={(serverId) => {
						selectedServerId = serverId;
					}}
				/>
				<div class="order-1 flex w-full flex-wrap items-center justify-between gap-2 md:order-2 md:w-auto md:justify-end">
					{#if toggleableProfiles.length === 1 && !toggleableProfiles[0].trackingIgnored}
						{@const singleProfile = toggleableProfiles[0]}
						{@const isBusy = trackingBusyUserId === singleProfile.userId}
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={trackingBusyUserId !== null}
							aria-busy={isBusy}
							onclick={(e) =>
								requestToggleProfileTracking(
									singleProfile,
									true,
									e.currentTarget as HTMLButtonElement
								)}
							class="min-h-11 sm:min-h-8"
						>
							<EyeOff class="h-3.5 w-3.5" />
							{isBusy ? 'Updating…' : 'Turn off tracking'}
						</Button>
					{/if}
					{#if accountsEnabled && accountsMetaReady}
						{#if linkedAccount}
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={() => openManageAccount(linkedAccount)}
								class="min-h-11 sm:min-h-8"
							>
								<SlidersHorizontal class="h-3.5 w-3.5" />
								Manage
							</Button>
						{:else if !detail!.user.accountId && (authStore.localEnabled || accounts.length > 0 || unmergedMediaUsers.length > 0)}
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={openLinkSheet}
								class="min-h-11 sm:min-h-8"
							>
								<Link2 class="h-3.5 w-3.5" />
								Connect Account
							</Button>
						{/if}
					{/if}
					<RangeTabs value={range} onchange={selectRange} />
				</div>
			{/snippet}
		</PageHeader>

		{#if toggleableProfiles.length === 1 && toggleableProfiles[0].trackingIgnored}
			{@const ignoredProfile = toggleableProfiles[0]}
			{@const isBusy = trackingBusyUserId === ignoredProfile.userId}
			<div
				data-testid="user-detail-tracking-ignored-banner"
				class="flex flex-col items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft/75 px-4 py-2.5 text-xs text-warning sm:flex-row sm:items-center sm:justify-between sm:gap-3"
			>
				<div class="flex min-w-0 flex-1 items-start gap-2 sm:items-center">
					<EyeOff class="mt-0.5 h-4 w-4 shrink-0 sm:mt-0" aria-hidden="true" />
					<span class="min-w-0 text-pretty">
						Live tracking is off for this profile — Live Activity, new history, stats, playback webhooks, and stream guardrails are bypassed. Existing history is kept.
					</span>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={trackingBusyUserId !== null}
					aria-busy={isBusy}
					onclick={(e) =>
						requestToggleProfileTracking(
							ignoredProfile,
							false,
							e.currentTarget as HTMLButtonElement
						)}
					class="min-h-11 shrink-0 sm:min-h-8"
				>
					<Eye class="h-3.5 w-3.5" />
					{isBusy ? 'Updating…' : 'Resume tracking'}
				</Button>
			</div>
		{:else if toggleableProfiles.length > 1 && trackingSummary.anyIgnored}
			<div
				data-testid="user-detail-tracking-ignored-banner"
				class="flex flex-col items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft/75 px-4 py-2.5 text-xs text-warning sm:flex-row sm:items-center sm:justify-between sm:gap-3"
			>
				<div class="flex min-w-0 flex-1 items-start gap-2 sm:items-center">
					<EyeOff class="mt-0.5 h-4 w-4 shrink-0 sm:mt-0" aria-hidden="true" />
					<span class="min-w-0 text-pretty tabular-nums">
						{#if trackingSummary.allIgnored}
							Live tracking is off for all {trackingSummary.totalCount} linked servers — Live Activity, new history, stats, playback webhooks, and stream guardrails are bypassed. Existing history is kept.
						{:else}
							Live tracking is off on {ignoredServerNames.join(', ')} ({trackingSummary.ignoredCount} of {trackingSummary.totalCount} servers) — Live Activity, new history, stats, playback webhooks, and stream guardrails are bypassed there. Existing history is kept.
						{/if}
					</span>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={scrollToServerTracking}
					class="min-h-11 shrink-0 sm:min-h-8"
				>
					Manage tracking
					<ArrowDown class="h-3.5 w-3.5" aria-hidden="true" />
				</Button>
			</div>
		{/if}

		<div aria-live="polite" aria-atomic="true" class={actionNotice ? undefined : 'sr-only'}>
			{#if actionNotice}
				{@const notice = actionNotice}
				<div
					role={notice.tone === 'warning' ? 'alert' : 'status'}
					class={cn(
						'animate-fade-in flex flex-wrap items-center justify-between gap-3 rounded-xl border px-4 py-2.5 text-xs',
						notice.tone === 'warning'
							? 'border-warning/40 bg-warning-soft text-warning'
							: 'border-success/40 bg-success-soft text-success'
					)}
				>
					<div class="flex min-w-0 flex-1 items-center gap-2">
						{#if notice.tone === 'warning'}
							<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
						{/if}
						<span class="min-w-0 text-pretty">{notice.message}</span>
					</div>
					<div class="flex shrink-0 items-center gap-2">
						{#if notice.finishLinking}
							{@const finish = notice.finishLinking}
							<Button
								type="button"
								variant="outline"
								size="sm"
								onclick={() => openManageAccount(finish.account, finish.mediaUserId, 'links')}
								class="min-h-11 sm:min-h-8"
							>
								Finish linking
							</Button>
						{/if}
						{#if notice.undoAction}
							{@const undo = notice.undoAction}
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={trackingBusyUserId !== null}
								onclick={(e) => undo.onclick(e.currentTarget as HTMLButtonElement)}
								class="min-h-11 sm:min-h-8"
							>
								{undo.label}
							</Button>
						{/if}
						<button
							type="button"
							onclick={() => (actionNotice = null)}
							aria-label="Dismiss notice"
							class={cn(
								'-mr-2 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-md transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:mr-0 sm:h-7 sm:w-7',
								notice.tone === 'warning'
									? 'text-warning/80 hover:bg-warning/15 hover:text-warning'
									: 'text-success/80 hover:bg-success/15 hover:text-success'
							)}
						>
							<X class="h-3.5 w-3.5" />
						</button>
					</div>
				</div>
			{/if}
		</div>

		{#if accountsMetaError}
			<div
				role="alert"
				class="animate-fade-in flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft px-4 py-2.5 text-xs text-warning"
			>
				<div class="flex min-w-0 flex-1 items-center gap-2">
					<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
					<span class="min-w-0 text-pretty">
						Could not load account links ({accountsMetaError}). Manage and Connect actions are paused until account metadata loads.
					</span>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() => void accountsMetaQuery.refetch()}
					class="min-h-11 sm:min-h-8"
				>
					Retry
				</Button>
			</div>
		{/if}

		{#if detailError}
			<div
				role="alert"
				class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
			>
				<div class="flex min-w-0 flex-1 items-center gap-2">
					<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
					<span class="min-w-0 text-pretty">{detailError}</span>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() => void detailQuery.refetch()}
					class="min-h-11 shrink-0 sm:min-h-8"
				>
					Retry
				</Button>
			</div>
		{/if}

		<div class={cn('flex flex-col gap-5 transition-opacity duration-150 motion-reduce:transition-none', refreshing && 'opacity-65')}>
			{#if statsError && !stats}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
				>
					<div class="flex min-w-0 flex-1 items-center gap-2">
						<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
						<span class="min-w-0 text-pretty">{statsError}</span>
					</div>
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => {
							void statsQuery.refetch();
							void invalidateMiruQueries('user:daily-media:');
						}}
						class="min-h-11 shrink-0 sm:min-h-8"
					>
						Retry
					</Button>
				</div>
			{:else if statsLoading && !stats}
				<div role="status" aria-busy="true" class="flex flex-col gap-5">
					<span class="sr-only">Loading user statistics…</span>
					<div class="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:gap-4">
						{#each [0, 1, 2, 3, 4, 5] as idx (idx)}
							<div class="flex flex-col gap-2 rounded-xl border border-border bg-surface p-4">
								<Skeleton tone="muted" class="h-3.5 w-20" />
								<Skeleton class="h-7 w-24" />
								<Skeleton tone="muted" class="h-3 w-28" />
							</div>
						{/each}
					</div>
				</div>
			{:else if stats}
				{#if statsError}
					<div
						role="alert"
						class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
					>
						<div class="flex min-w-0 flex-1 items-center gap-2">
							<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
							<span class="min-w-0 text-pretty">{statsError}</span>
						</div>
						<Button
							type="button"
							variant="outline"
							size="sm"
							onclick={() => {
								void statsQuery.refetch();
								void invalidateMiruQueries('user:daily-media:');
							}}
							class="min-h-11 shrink-0 sm:min-h-8"
						>
							Retry
						</Button>
					</div>
				{/if}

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
						subtitle={stats.totalPlays > 0 ? formatCount(stats.completedPlays, 'completed play', 'completed plays') : emptyRangeCopy}
					/>
					<KpiCard
						label="Longest Binge Streak"
						value={stats.totalPlays > 0 ? formatCount(stats.longestBingeStreakDays, 'day', 'days') : '—'}
						subtitle={stats.totalPlays > 0 ? `Peak ${formatCount(stats.maxDailyPlays, 'play', 'plays')} in a day` : emptyRangeCopy}
					/>
					<KpiCard
						label="Direct Play"
						value={stats.decisionBreakdown.total > 0 ? formatStatPercent(stats.decisionBreakdown.directPlayPercent) : '—'}
						subtitle={stats.decisionBreakdown.total > 0
							? `${stats.decisionBreakdown.directPlay} Direct Play · ${stats.decisionBreakdown.directStream} Direct Stream`
							: emptyRangeCopy}
					/>
					<KpiCard
						label="Transcodes"
						value={transcodeSummary.value}
						subtitle={transcodeSummary.subtitle}
					/>
				</section>

				<!-- Daily Activity + Most Rewatched + Players & OS -->
				<section class="grid grid-cols-1 gap-4 lg:grid-cols-2">
					<DailyActivityPanel
						playsPerDay={stats.playsPerDay}
						range={displayedRange}
						metric={analyticsMetric}
						granularity={stats.granularity ?? 'day'}
						{selectedServerId}
						timeZone={stats.timeZone ?? effectiveTimeZone}
						{userId}
						loading={statsLoading}
						smoothHeight
						headingLevel="h2"
						class="lg:col-span-2"
					/>

					<div use:smoothResize class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
						<div class="flex flex-col gap-3">
							<div class="flex items-center justify-between gap-2">
								<h2 class="font-heading text-sm font-semibold text-fg-primary">
									Most Rewatched ({displayedRange})
								</h2>
							</div>
							<ModeCrossfade mode={stats.mostRewatched.length === 0 ? 'empty' : 'rows'}>
								{#if stats.mostRewatched.length === 0}
											<EmptyState compact title="Nothing watched twice in this range" />
										{:else}
											<div class="flex flex-col gap-2">
												{#each stats.mostRewatched.slice(0, 4) as item, idx (`${item.serverId ?? ''}:${item.ratingKey}:${idx}`)}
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
														class="group flex w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg bg-elevated px-3 py-2 text-left transition-[background-color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] hover:bg-subtle/70 active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
													>
														<div class="flex min-w-0 items-center gap-2.5">
															<span class="font-mono text-xs font-bold text-fg-secondary tabular-nums">
																{String(idx + 1).padStart(2, '0')}
															</span>
															<div class="min-w-0">
																<p class="truncate font-heading text-xs font-semibold text-fg-primary transition-colors motion-reduce:transition-none group-hover:text-accent-hi">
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
																class="h-4 w-4 shrink-0 text-fg-muted transition-[color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-accent-hi motion-reduce:transition-none motion-reduce:group-hover:translate-x-0"
																aria-hidden="true"
															/>
														</div>
													</button>
												{/each}
											</div>
										{/if}
							</ModeCrossfade>
						</div>
					</div>

					<div use:smoothResize class="flex flex-col justify-between gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
						<div class="flex flex-col gap-3">
							<h2 class="font-heading text-sm font-semibold text-fg-primary">Players &amp; OS</h2>
							<ModeCrossfade mode={topPlayerPlatforms.length === 0 ? 'empty' : 'rows'} innerClass="flex flex-col gap-3">
								{#if topPlayerPlatforms.length === 0}
											<EmptyState compact title="No plays in this range" />
										{:else}
											{#each topPlayerPlatforms.slice(0, 4) as entry, idx (idx)}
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
															class={`h-full w-full origin-left rounded-full transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none ${idx === 0 ? 'bg-chart-1' : 'bg-chart-2'}`}
															style:transform={statBarScale(entry.percent)}
														></div>
													</div>
												</div>
											{/each}
										{/if}
							</ModeCrossfade>
						</div>

						{#if stats.libraryBreakdown.length > 0}
							<div class="flex flex-col gap-2 border-t border-border pt-3">
								<h3 class="font-heading text-xs font-semibold text-fg-secondary">Libraries</h3>
								<div class="flex flex-wrap gap-1.5">
									{#each stats.libraryBreakdown as lib (`${lib.librarySectionTitle ?? ''}:${lib.playCount}`)}
										<Tag tone="neutral">
											{lib.librarySectionTitle || 'Unknown library'} · {formatStatPercent(lib.percent, 0)}
										</Tag>
									{/each}
								</div>
							</div>
						{/if}
					</div>
				</section>
			{/if}

			<!-- Recent Plays -->
			<section use:smoothResize class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
				<div class="flex flex-wrap items-center justify-between gap-2">
					<div class="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
						<h2 class="font-heading text-sm font-semibold text-fg-primary">Recent Plays</h2>
						<span class="text-xs text-fg-muted">Latest across all time</span>
					</div>
					<a
						href={userHistoryHref}
						class="inline-flex min-h-11 items-center rounded-md font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-6"
					>
						View full history →
					</a>
				</div>

				{#if recentPlaysWithServer.length === 0}
					<EmptyState compact title="No plays yet" />
				{:else}
					<div class="flex flex-col gap-2">
						{#each recentPlaysWithServer as play (play.id)}
							<PlayRow
								{play}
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

			<!-- Live Tracking by Server (fixed below Recent Plays to avoid layout jumps when toggling) -->
			{#if toggleableProfiles.length > 1}
				<section
					id="live-tracking-by-server"
					bind:this={serverTrackingSectionEl}
					tabindex="-1"
					data-testid="user-detail-tracking-section"
					data-highlighted={serverTrackingHighlighted ? 'true' : undefined}
					class={cn(
						'scroll-my-20 rounded-xl border p-4 shadow-xs outline-none transition-[border-color,background-color] duration-300 ease-[var(--ease-out-quart)] focus-visible:ring-2 focus-visible:ring-focus-ring motion-reduce:transition-none dark:shadow-none',
						serverTrackingHighlighted
							? 'border-warning/75 bg-warning-soft/35'
							: 'border-border bg-surface'
					)}
				>
					<div class="flex flex-wrap items-baseline justify-between gap-2 pb-3">
						<div class="flex items-center gap-2">
							{#if trackingSummary.anyIgnored}
								<EyeOff class="h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
							{:else}
								<Eye class="h-4 w-4 shrink-0 text-fg-secondary" aria-hidden="true" />
							{/if}
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Live Tracking by Server
							</h2>
						</div>
						<span class="text-xs text-fg-muted text-pretty">
							Turning tracking off bypasses Live Activity, history, webhooks, and stream guardrails for that server only.
						</span>
					</div>
					<div class="divide-y divide-border/70 border-t border-border/70">
						{#each toggleableProfiles as profile (profile.userId)}
							{@const isIgnored = Boolean(profile.trackingIgnored)}
							{@const isBusy = trackingBusyUserId === profile.userId}
							<div class="flex flex-wrap items-center justify-between gap-2 py-2.5 last:pb-0">
								<div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
									<ServerBadge
										serverId={profile.serverId}
										serverType={profile.serverType}
										serverName={profile.serverName}
										omitRedundantType
									/>
									<span class="truncate text-xs font-medium text-fg-primary">
										{profile.displayName || profile.username}
									</span>
									<span class="truncate text-xs text-fg-muted">@{profile.username}</span>
									{#if isIgnored}
										<StatusBadge tone="warning">
											{#snippet indicator()}
												<EyeOff class="h-3 w-3 shrink-0" aria-hidden="true" />
											{/snippet}
											Tracking off
										</StatusBadge>
									{/if}
								</div>
								<Button
									type="button"
									variant="outline"
									size="sm"
									disabled={trackingBusyUserId !== null}
									aria-busy={isBusy}
									aria-label={isIgnored
										? `Resume tracking for ${profile.displayName || profile.username} on ${profile.serverName || profile.serverId}`
										: `Turn off tracking for ${profile.displayName || profile.username} on ${profile.serverName || profile.serverId}`}
									onclick={(e) =>
										requestToggleProfileTracking(
											profile,
											!isIgnored,
											e.currentTarget as HTMLButtonElement
										)}
									class="min-h-11 shrink-0 sm:min-h-7"
								>
									{#if isIgnored}
										<Eye class="h-3.5 w-3.5" />
										{isBusy ? 'Updating…' : 'Resume'}
									{:else}
										<EyeOff class="h-3.5 w-3.5" />
										{isBusy ? 'Updating…' : 'Turn off'}
									{/if}
								</Button>
							</div>
						{/each}
					</div>
				</section>
			{/if}

			<!-- Highlights / Year in Review (Wrapped) Section (below operational telemetry) -->
			<WrappedSection
				{wrapped}
				loading={loadingWrapped}
				refreshing={refreshingWrapped && !refreshing}
				error={wrappedError}
				onretry={() => void wrappedQuery.refetch()}
				year={wrappedYear}
				years={availableYears}
				onyearchange={(year) => (wrappedYearOverride = year === defaultWrappedYear ? null : year)}
				subjectName={detail.user.displayName || detail.user.username || 'User'}
				{analyticsMetric}
				fullPageHref={wrappedFullPageHref}
				serverFilterActive={selectedServerId !== null}
				{filteredServerName}
			/>
		</div>
	{/if}
</div>

{#if accountsEnabled && detail}
	{#if manageMounted || manageOpen}
		{#if manageAccountSheet.Component}
			{@const ManageAccountSheet = manageAccountSheet.Component}
			<ManageAccountSheet
				bind:open={manageOpen}
				account={manageAccount}
				{accounts}
				mediaUsers={unmergedMediaUsers}
				{emailLinkingEnabled}
				preselectMediaUserId={managePreselectMediaUserId}
				initialTab={manageInitialTab}
				onupdated={handleAccountUpdated}
				ondeleted={handleAccountDeleted}
				ontrackingchanged={handleTrackingChanged}
			/>
		{:else if manageOpen && manageAccountSheet.error}
			<LazyLoadFallback
				variant="floating"
				label="account manager"
				error={manageAccountSheet.error}
				onretry={() => void manageAccountSheet.retry()}
				ondismiss={() => {
					manageOpen = false;
					manageAccountSheet.reset();
				}}
			/>
		{/if}
	{/if}

	{#if authStore.localEnabled && (createMounted || createOpen)}
		{#if createAccountSheet.Component}
			{@const CreateAccountSheet = createAccountSheet.Component}
			<CreateAccountSheet
				bind:open={createOpen}
				initialLinkedMediaUser={detail.user}
				{accounts}
				mediaUsers={unmergedMediaUsers}
				oncreated={handleAccountCreated}
			/>
		{:else if createOpen && createAccountSheet.error}
			<LazyLoadFallback
				variant="floating"
				label="account creation sheet"
				error={createAccountSheet.error}
				onretry={() => void createAccountSheet.retry()}
				ondismiss={() => {
					createOpen = false;
					createAccountSheet.reset();
				}}
			/>
		{/if}
	{/if}

	{#if createUnclaimedMounted || createUnclaimedOpen}
		{#if createUnclaimedProfileSheet.Component}
			{@const CreateUnclaimedProfileSheet = createUnclaimedProfileSheet.Component}
			<CreateUnclaimedProfileSheet
				bind:open={createUnclaimedOpen}
				{accounts}
				mediaUsers={unmergedMediaUsers}
				initialLinkedMediaUser={detail.user}
				oncreated={handleUnclaimedCreated}
			/>
		{:else if createUnclaimedOpen && createUnclaimedProfileSheet.error}
			<LazyLoadFallback
				variant="floating"
				label="viewer profile sheet"
				error={createUnclaimedProfileSheet.error}
				onretry={() => void createUnclaimedProfileSheet.retry()}
				ondismiss={() => {
					createUnclaimedOpen = false;
					createUnclaimedProfileSheet.reset();
				}}
			/>
		{/if}
	{/if}

	{#if linkSheetMounted || linkSheetOpen}
		{#if linkMediaUserSheet.Component}
			{@const LinkMediaUserSheet = linkMediaUserSheet.Component}
			<LinkMediaUserSheet
				bind:open={linkSheetOpen}
				mediaUser={detail.user}
				{accounts}
				mediaUsers={unmergedMediaUsers}
				onselectaccount={(acc, mu) => openManageAccount(acc, mu.id)}
				oncreateaccount={openCreateAccount}
				oncreateunclaimed={openCreateUnclaimedProfile}
			/>
		{:else if linkSheetOpen && linkMediaUserSheet.error}
			<LazyLoadFallback
				variant="floating"
				label="profile linker"
				error={linkMediaUserSheet.error}
				onretry={() => void linkMediaUserSheet.retry()}
				ondismiss={() => {
					linkSheetOpen = false;
					linkMediaUserSheet.reset();
				}}
			/>
		{/if}
	{/if}

	{#if trackingConfirmMounted || trackingConfirmOpen}
		{#if ignoreTrackingConfirmDialog.Component}
			{@const IgnoreTrackingConfirmDialog = ignoreTrackingConfirmDialog.Component}
			<IgnoreTrackingConfirmDialog
				bind:open={trackingConfirmOpen}
				onOpenChange={(next) => {
					trackingConfirmOpen = next;
				}}
				id={`user-detail-ignore-${trackingConfirmProfile?.userId ?? 'none'}`}
				targetName={trackingConfirmProfile
					? trackingConfirmProfile.displayName || trackingConfirmProfile.username
					: ''}
				serverId={trackingConfirmProfile?.serverId ?? null}
				serverType={trackingConfirmProfile?.serverType ?? null}
				serverName={trackingConfirmProfile?.serverName ?? null}
				activeStreamCount={trackingConfirmActiveStreams}
				onconfirm={handleConfirmIgnoreProfile}
				returnFocusTo={trackingConfirmTriggerEl}
			/>
		{:else if trackingConfirmOpen && ignoreTrackingConfirmDialog.error}
			<LazyLoadFallback
				variant="floating"
				label="tracking confirmation"
				error={ignoreTrackingConfirmDialog.error}
				onretry={() => void ignoreTrackingConfirmDialog.retry()}
				ondismiss={() => {
					trackingConfirmOpen = false;
					ignoreTrackingConfirmDialog.reset();
				}}
			/>
		{/if}
	{/if}
{/if}
