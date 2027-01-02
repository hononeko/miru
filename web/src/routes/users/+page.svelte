<script lang="ts">
	import { onMount, untrack } from 'svelte';
	import { flip } from 'svelte/animate';
	import { goto, replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowUpDown from '@lucide/svelte/icons/arrow-up-down';
	import Check from '@lucide/svelte/icons/check';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Info from '@lucide/svelte/icons/info';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Plus from '@lucide/svelte/icons/plus';
	import Search from '@lucide/svelte/icons/search';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Users from '@lucide/svelte/icons/users';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountResponse,
		ActiveStreamDto,
		LinkedUserProfileDto,
		UpdateUserTrackingResponse,
		UserSummaryDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ServerFilterBar from '$components/miru/ServerFilterBar.svelte';
	import {
		accountLabel,
		consumePendingUsersNotice,
		formatAuthProviderLabel,
		isNoAuthAccount,
		isUnclaimedAccount
	} from '$lib/accounts';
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
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { searchShortcut } from '$lib/actions/searchShortcut';
	import { smoothResize } from '$lib/actions/smoothResize';
	import {
		miruFlip,
		modalBanner,
		prefersReducedMotion,
		streamCardIn,
		streamCardOut
	} from '$lib/motion';
	import { formatDurationSec } from '$lib/format/datetime';
	import { formatCount } from '$lib/format/numbers';
	import { summarizeUserStreamsBadge } from '$lib/format/streams';
	import {
		formatTrackingToggleNotice,
		getTrackingIgnoreSummary,
		isAnonymousExternalUserId,
		sortByServerOrder
	} from '$lib/trackingIgnore';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';

	type AccessFilter = 'all' | 'accounts' | 'media-only' | 'unlinked';
	type TrackingFilter = 'all' | 'ignored';
	type UserSortKey = 'plays' | 'recent' | 'duration' | 'name';

	const SORT_OPTIONS: ReadonlyArray<SelectOption<UserSortKey>> = [
		{ value: 'plays', label: 'Most plays' },
		{ value: 'recent', label: 'Recently seen' },
		{ value: 'duration', label: 'Watch time' },
		{ value: 'name', label: 'Name' }
	];

	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);
	let mobileFiltersOpen = $state(false);

	function parseAccessParam(raw: string | null): AccessFilter {
		if (raw === 'accounts' || raw === 'media-only' || raw === 'unlinked') return raw;
		return 'all';
	}

	function parseTrackingParam(raw: string | null): TrackingFilter {
		return raw === 'ignored' ? 'ignored' : 'all';
	}

	function parseSortParam(raw: string | null): UserSortKey {
		if (raw === 'recent' || raw === 'duration' || raw === 'name') return raw;
		return 'plays';
	}

	const initialUrlParams = untrack(() => {
		const sp = page.url?.searchParams;
		const access = parseAccessParam(sp?.get('access') ?? null);
		const tracking = parseTrackingParam(sp?.get('tracking') ?? null);
		const rawServer = sp?.get('serverId')?.trim() || null;
		return {
			serverId: access === 'unlinked' ? null : rawServer,
			access,
			tracking,
			sort: parseSortParam(sp?.get('sort') ?? null),
			query: sp?.get('q') ?? ''
		};
	});

	let selectedServerId = $state<string | null>(initialUrlParams.serverId);
	let accessFilter = $state<AccessFilter>(initialUrlParams.access);
	let trackingFilter = $state<TrackingFilter>(initialUrlParams.tracking);
	let sortBy = $state<UserSortKey>(initialUrlParams.sort);
	let actionNotice = $state<ActionNotice | null>(null);
	let query = $state(initialUrlParams.query);

	// Direct per-user tracking ignore dialog state (for unlinked media-user cards)
	let trackingConfirmOpen = $state(false);
	let trackingConfirmMounted = $state(false);
	let trackingConfirmUser = $state<UserSummaryDto | null>(null);
	let trackingConfirmTriggerEl = $state<HTMLButtonElement | null>(null);
	let trackingBusyUserId = $state<string | null>(null);

	function buildUsersUrlPath(state: {
		serverId: string | null;
		access: AccessFilter;
		tracking: TrackingFilter;
		sort: UserSortKey;
		query: string;
	}): string {
		const params = new URLSearchParams();
		const trimmedQ = state.query.trim();
		if (trimmedQ) params.set('q', trimmedQ);
		if (state.access !== 'all') params.set('access', state.access);
		if (state.tracking === 'ignored') params.set('tracking', 'ignored');
		if (state.serverId && state.access !== 'unlinked') params.set('serverId', state.serverId);
		if (state.sort !== 'plays') params.set('sort', state.sort);
		const qs = params.toString();
		const pathname = page.url?.pathname || '/users';
		return qs ? `${pathname}?${qs}` : pathname;
	}

	let lastSyncedPath = buildUsersUrlPath(initialUrlParams);

	function syncUsersUrl(
		next: {
			serverId: string | null;
			access: AccessFilter;
			tracking: TrackingFilter;
			sort: UserSortKey;
			query: string;
		} = {
			serverId: selectedServerId,
			access: accessFilter,
			tracking: trackingFilter,
			sort: sortBy,
			query
		}
	) {
		if (typeof window === 'undefined' || typeof replaceState !== 'function') return;
		const targetPath = buildUsersUrlPath(next);
		if (targetPath === lastSyncedPath) return;
		lastSyncedPath = targetPath;
		try {
			void Promise.resolve(replaceState(targetPath, page.state ?? {})).catch(() => {});
		} catch {
			// Router may be inactive in isolated unit tests
		}
	}

	// Account management sheets (all lazily loaded)
	const {
		createAccountSheet,
		createUnclaimedProfileSheet,
		manageAccountSheet,
		linkMediaUserSheet,
		ignoreTrackingConfirmDialog
	} = createUserManagementSheetLoaders();
	let createOpen = $state(false);
	let createMounted = $state(false);
	let createInitialMediaUser = $state<UserSummaryDto | null>(null);
	let createUnclaimedOpen = $state(false);
	let createUnclaimedMounted = $state(false);
	let createUnclaimedInitialMediaUser = $state<UserSummaryDto | null>(null);
	let manageOpen = $state(false);
	let manageMounted = $state(false);
	let manageAccount = $state<AccountResponse | null>(null);
	let managePreselectMediaUserId = $state<string | null>(null);
	let manageInitialTab = $state<ManageTab>('profile');
	let linkSheetOpen = $state(false);
	let linkSheetMounted = $state(false);
	let linkMediaUser = $state<UserSummaryDto | null>(null);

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
		if (manageMounted || manageOpen) {
			void manageAccountSheet.load();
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

	const usersQuery = createMiruQuery<UserSummaryDto[]>(() => {
		const sid = selectedServerId;
		return {
			key: queryKeys.users(sid),
			enabled: authStore.isAdmin,
			fallbackError: 'Failed to load users',
			fetcher: (signal) =>
				api
					.GET('/api/v1/users', {
						...(sid ? { params: { query: { serverId: sid } } } : {}),
						signal
					})
					.then(unwrap)
					.then((res) => res.users)
		};
	});

	const accountsMetaQuery = createMiruQuery<AccountsCacheSnapshot>(() => ({
		key: queryKeys.usersAccountsMeta(),
		enabled: authStore.isAdmin,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fallbackError: 'Failed to load account metadata',
		fetcher: fetchAccountsMetaSnapshot
	}));

	const users = $derived(usersQuery.data ?? []);
	const accounts = $derived(accountsMetaQuery.data?.accounts ?? []);
	const emailLinkingEnabled = $derived(accountsMetaQuery.data?.emailLinkingEnabled ?? false);
	const unmergedMediaUsers = $derived(accountsMetaQuery.data?.unmergedMediaUsers ?? []);
	const accountsMetaReady = $derived(accountsMetaQuery.hasLoaded && !accountsMetaQuery.error);
	const accountsMetaError = $derived(accountsMetaQuery.error);
	const loading = $derived(usersQuery.loading);
	const hasLoaded = $derived(usersQuery.hasLoaded);
	const refreshing = $derived(usersQuery.refreshing);
	const error = $derived(usersQuery.error);
	const loadedServerId = $derived.by(() => {
		const dk = usersQuery.dataKey;
		if (!dk || !dk.startsWith('users:')) return null;
		const seg = dk.slice('users:'.length);
		return seg === 'all' ? null : seg;
	});

	const realAccountsCount = $derived(accounts.filter((a) => !isUnclaimedAccount(a)).length);
	const hasUnlinkedMediaUsers = $derived.by(() => {
		if (!accountsMetaReady) return false;
		const claimed = new Set<string>();
		for (const acc of accounts) {
			for (const id of acc.linkedMediaUserIds) claimed.add(id);
		}
		return unmergedMediaUsers.some((mu) => !claimed.has(mu.id));
	});

	onMount(() => {
		if (!authStore.loading && !authStore.isAdmin) {
			void goto('/');
			return;
		}
		const pending = consumePendingUsersNotice();
		if (pending) {
			actionNotice = { tone: 'success', message: pending };
		}
	});

	$effect(() => {
		if (
			selectedServerId &&
			serversStore.loaded &&
			(!serversStore.byId(selectedServerId) || !serversStore.supportsUserIdentity(selectedServerId))
		) {
			selectedServerId = null;
			syncUsersUrl();
		}
	});

	const serverOrderIds = $derived(serversStore.servers.map((s) => s.id));

	function buildLinkedProfiles(
		user: UserSummaryDto,
		orderIds: ReadonlyArray<string>
	): LinkedUserProfileDto[] {
		if (user.linkedProfiles && user.linkedProfiles.length > 0) {
			return sortByServerOrder(user.linkedProfiles, orderIds);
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
				lastSeenAtMs: user.lastSeenAtMs,
				trackingIgnored: user.trackingIgnored ?? false
			}
		];
	}

	const linkedProfilesByUserId = $derived.by(() => {
		const orderIds = serverOrderIds;
		const map = new Map<string, LinkedUserProfileDto[]>();
		for (const u of users) {
			map.set(u.id, buildLinkedProfiles(u, orderIds));
		}
		return map;
	});

	function getLinkedProfiles(user: UserSummaryDto): LinkedUserProfileDto[] {
		return linkedProfilesByUserId.get(user.id) ?? buildLinkedProfiles(user, serverOrderIds);
	}

	const ignoredPeopleCount = $derived.by(
		() => users.filter((u) => getLinkedProfiles(u).some((p) => Boolean(p.trackingIgnored))).length
	);

	$effect(() => {
		if (usersQuery.hasLoaded && trackingFilter === 'ignored' && ignoredPeopleCount === 0) {
			trackingFilter = 'all';
			syncUsersUrl();
			untrack(() => {
				if (actionNotice?.tone === 'success' && !actionNotice.message.includes('Showing all users.')) {
					actionNotice = {
						...actionNotice,
						message: `${actionNotice.message} Showing all users.`
					};
				}
			});
		}
	});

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
			{ value: 'accounts', label: 'With Login' },
			{ value: 'media-only', label: 'No Login' }
		];
		if (unlinkedAccounts.length > 0) {
			opts.push({ value: 'unlinked', label: `Needs Link (${unlinkedAccounts.length})` });
		}
		return opts;
	});

	$effect(() => {
		if (accountsMetaQuery.hasLoaded && accessFilter === 'unlinked' && unlinkedAccounts.length === 0) {
			accessFilter = 'all';
			syncUsersUrl();
		}
	});

	type UnifiedEntry =
		| { kind: 'viewer'; key: string; user: UserSummaryDto; account: AccountResponse | null }
		| { kind: 'account'; key: string; account: AccountResponse };

	function sameUnifiedEntries(
		a: ReadonlyArray<UnifiedEntry>,
		b: ReadonlyArray<UnifiedEntry>
	): boolean {
		if (a.length !== b.length) return false;
		for (let i = 0; i < a.length; i += 1) {
			const x = a[i];
			const y = b[i];
			if (x.key !== y.key || x.kind !== y.kind) return false;
			if (x.kind === 'viewer') {
				if (y.kind !== 'viewer' || x.user !== y.user || x.account !== y.account) return false;
			} else if (y.kind !== 'account' || x.account !== y.account) {
				return false;
			}
		}
		return true;
	}

	const filteredEntries = $derived.by<UnifiedEntry[]>(() => {
		const q = query.trim().toLowerCase();
		const entries: UnifiedEntry[] = [];

		if (accessFilter !== 'unlinked') {
			const usedAccountKeys = new Set<string>();
			for (const u of users) {
				const account = u.accountId ? (accountsById.get(u.accountId) ?? null) : null;
				const isRealAccount = account !== null && !isUnclaimedAccount(account);
				if (accessFilter === 'accounts' && !isRealAccount) continue;
				if (accessFilter === 'media-only' && isRealAccount) continue;
				if (
					trackingFilter === 'ignored' &&
					!getLinkedProfiles(u).some((p) => Boolean(p.trackingIgnored))
				) {
					continue;
				}

				if (q) {
					const matchesUser =
						u.username.toLowerCase().includes(q) ||
						(u.displayName ?? '').toLowerCase().includes(q) ||
						Boolean(
							u.linkedProfiles &&
								u.linkedProfiles.length > 0 &&
								u.linkedProfiles.some(
									(p) =>
										p.username.toLowerCase().includes(q) ||
										(p.displayName ?? '').toLowerCase().includes(q)
								)
						);
					const matchesAccount =
						account !== null &&
						((!isUnclaimedAccount(account) && !isNoAuthAccount(account) && account.username.toLowerCase().includes(q)) ||
							(account.displayName ?? '').toLowerCase().includes(q) ||
							(account.email ?? '').toLowerCase().includes(q));
					if (!matchesUser && !matchesAccount) continue;
				}

				const key =
					u.accountId && !usedAccountKeys.has(u.accountId)
						? (usedAccountKeys.add(u.accountId), `viewer-account:${u.accountId}`)
						: `viewer:${u.id}`;
				entries.push({ kind: 'viewer', key, user: u, account });
			}
		}

		if (accessFilter !== 'media-only' && trackingFilter !== 'ignored') {
			for (const acc of visibleUnlinkedAccounts) {
				if (accessFilter === 'accounts' && isUnclaimedAccount(acc)) continue;
				if (q) {
					const matches =
						(!isUnclaimedAccount(acc) && !isNoAuthAccount(acc) && acc.username.toLowerCase().includes(q)) ||
						(acc.displayName ?? '').toLowerCase().includes(q) ||
						(acc.email ?? '').toLowerCase().includes(q);
					if (!matches) continue;
				}
				entries.push({ kind: 'account', key: `account:${acc.id}`, account: acc });
			}
		}

		const entryName = (entry: UnifiedEntry): string =>
			entry.kind === 'viewer'
				? (entry.user.displayName || entry.user.username).toLowerCase()
				: accountLabel(entry.account).toLowerCase();

		entries.sort((a, b) => {
			if (sortBy === 'name') {
				return entryName(a).localeCompare(entryName(b));
			}
			if (sortBy === 'recent') {
				const aSeen = a.kind === 'viewer' ? (a.user.lastSeenAtMs ?? 0) : -1;
				const bSeen = b.kind === 'viewer' ? (b.user.lastSeenAtMs ?? 0) : -1;
				if (bSeen !== aSeen) return bSeen - aSeen;
				return entryName(a).localeCompare(entryName(b));
			}
			if (sortBy === 'duration') {
				const aDur = a.kind === 'viewer' ? a.user.totalWatchDurationSec : -1;
				const bDur = b.kind === 'viewer' ? b.user.totalWatchDurationSec : -1;
				if (bDur !== aDur) return bDur - aDur;
				const aPlays = a.kind === 'viewer' ? a.user.totalPlays : -1;
				const bPlays = b.kind === 'viewer' ? b.user.totalPlays : -1;
				if (bPlays !== aPlays) return bPlays - aPlays;
				return entryName(a).localeCompare(entryName(b));
			}
			// Default: 'plays'
			const aPlays = a.kind === 'viewer' ? a.user.totalPlays : -1;
			const bPlays = b.kind === 'viewer' ? b.user.totalPlays : -1;
			if (bPlays !== aPlays) return bPlays - aPlays;
			const aDur = a.kind === 'viewer' ? a.user.totalWatchDurationSec : -1;
			const bDur = b.kind === 'viewer' ? b.user.totalWatchDurationSec : -1;
			if (bDur !== aDur) return bDur - aDur;
			return 0;
		});

		return entries;
	});

	let displayedEntries = $state.raw<UnifiedEntry[]>(untrack(() => filteredEntries));

	const cardElements = new Map<string, HTMLElement>();
	let usersGridEl = $state<HTMLDivElement | null>(null);

	const cardTransitionState = {
		prevKeys: new Set<string>(),
		prevRects: new Map<string, { left: number; top: number; width: number; height: number }>(),
		hasExiting: false
	};

	function trackCardEl(key: string) {
		return (node: HTMLElement) => {
			cardElements.set(key, node);
			return () => {
				if (cardElements.get(key) === node) {
					cardElements.delete(key);
				}
			};
		};
	}

	/**
	 * Svelte 5's keyed `{#each}` inserts new items into the DOM before calling `measure()`/`fix()`
	 * on exiting items, which shifts exiting grid cards forward by the number of inserted cards.
	 * Snapshotting each card's grid-relative rect in `$effect.pre` lets `userCardOut` restore the
	 * true pre-update slot before delegating to `streamCardOut`.
	 */
	function userCardOut(node: Element, params: { key: string; duration?: number }) {
		if (prefersReducedMotion()) {
			return { duration: 0 };
		}
		const prev = cardTransitionState.prevRects.get(params.key);
		if (prev && usersGridEl && node instanceof HTMLElement) {
			const gridRect = usersGridEl.getBoundingClientRect();
			const curRect = node.getBoundingClientRect();
			const dx = prev.left - (curRect.left - gridRect.left);
			const dy = prev.top - (curRect.top - gridRect.top);
			if (prev.width > 0 && Math.abs(prev.width - curRect.width) >= 1) {
				node.style.width = `${prev.width.toFixed(2)}px`;
			}
			if (prev.height > 0 && Math.abs(prev.height - curRect.height) >= 1) {
				node.style.height = `${prev.height.toFixed(2)}px`;
			}
			if (Math.abs(dx) >= 0.5 || Math.abs(dy) >= 0.5) {
				const correction = `translate(${dx.toFixed(2)}px, ${dy.toFixed(2)}px)`;
				node.style.transform = node.style.transform
					? `${correction} ${node.style.transform}`
					: correction;
			}
		}
		return streamCardOut(node, { duration: params.duration ?? 110 });
	}

	$effect.pre(() => {
		const next = filteredEntries;
		const gridEl = usersGridEl;
		const nextKeys = new Set(next.map((entry) => entry.key));

		if (!gridEl) {
			cardTransitionState.prevRects = new Map();
			cardTransitionState.hasExiting = false;
			cardTransitionState.prevKeys = nextKeys;
		} else {
			const exitingKeys: string[] = [];
			for (const key of cardTransitionState.prevKeys) {
				if (!nextKeys.has(key)) {
					exitingKeys.push(key);
				}
			}
			const nextRects = new Map<string, { left: number; top: number; width: number; height: number }>();
			if (exitingKeys.length > 0 && !prefersReducedMotion()) {
				const gridRect = gridEl.getBoundingClientRect();
				for (const key of exitingKeys) {
					const el = cardElements.get(key);
					if (!el) continue;
					const r = el.getBoundingClientRect();
					nextRects.set(key, {
						left: r.left - gridRect.left,
						top: r.top - gridRect.top,
						width: r.width,
						height: r.height
					});
				}
			}
			cardTransitionState.prevRects = nextRects;
			cardTransitionState.hasExiting = exitingKeys.length > 0;
			cardTransitionState.prevKeys = nextKeys;
		}

		untrack(() => {
			if (!sameUnifiedEntries(displayedEntries, next)) {
				displayedEntries = next;
			}
		});
	});

	const staleServerIds = $derived.by(() => {
		const ids = new Set<string>();
		for (const srv of serversStore.servers) {
			if (!srv.reachable) ids.add(srv.id);
		}
		return ids;
	});

	const liveStreamsForServer = $derived.by(() => {
		if (!selectedServerId) return streamsStore.streams;
		return streamsStore.streams.filter((s) => s.serverId === selectedServerId);
	});

	const activeStreamsByUserId = $derived.by(() => {
		const byUser = new Map<string, ActiveStreamDto[]>();
		for (const stream of liveStreamsForServer) {
			const uid = stream.user.id;
			const bucket = byUser.get(uid);
			if (bucket) {
				bucket.push(stream);
			} else {
				byUser.set(uid, [stream]);
			}
		}
		return byUser;
	});

	function getUserActiveStreams(
		user: UserSummaryDto,
		profiles: LinkedUserProfileDto[]
	): ActiveStreamDto[] {
		if (activeStreamsByUserId.size === 0) return [];
		const matched: ActiveStreamDto[] = [];
		const seenIds = new Set<string>();
		const collect = (id: string | null | undefined) => {
			if (!id || seenIds.has(id)) return;
			seenIds.add(id);
			const bucket = activeStreamsByUserId.get(id);
			if (bucket) {
				for (const stream of bucket) matched.push(stream);
			}
		};
		collect(user.id);
		collect(user.accountId);
		for (const p of profiles) collect(p.userId);
		return matched;
	}

	function getUserStreamBadge(user: UserSummaryDto, profiles: LinkedUserProfileDto[]) {
		const matched = getUserActiveStreams(user, profiles);
		return summarizeUserStreamsBadge(matched, {
			live: streamsStore.isLive,
			staleServerIds,
			allServersStale: serversStore.stale,
			fallbackCount: user.isStreaming ? user.activeStreamCount : 0
		});
	}

	const streamingCount = $derived.by(() => {
		if (streamsStore.isLive) {
			let count = 0;
			for (const u of users) {
				if (getUserActiveStreams(u, getLinkedProfiles(u)).length > 0) count += 1;
			}
			return count;
		}
		return users.filter((u) => u.isStreaming).length;
	});
	const totalPlays = $derived(users.reduce((sum, u) => sum + u.totalPlays, 0));
	const totalPeopleCount = $derived(users.length + (selectedServerId ? 0 : unlinkedAccounts.length));

	const activeProviderLabel = $derived(
		authStore.authMode === 'none'
			? 'None'
			: authStore.authMode === 'oidc'
				? authStore.oidcDisplayName || 'OIDC'
				: authStore.oidcEnabled
					? `Local + ${authStore.oidcDisplayName || 'OIDC'}`
					: 'Local'
	);

	function openCreateAccount(mediaUser: UserSummaryDto | null = null) {
		createInitialMediaUser = mediaUser;
		createMounted = true;
		createOpen = true;
	}

	function openCreateUnclaimedProfile(mediaUser: UserSummaryDto | null = null) {
		createUnclaimedInitialMediaUser = mediaUser;
		createUnclaimedMounted = true;
		createUnclaimedOpen = true;
	}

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

	function openLinkMediaUser(user: UserSummaryDto) {
		linkMediaUser = user;
		linkSheetMounted = true;
		linkSheetOpen = true;
	}

	async function handleAccountCreated(
		created: AccountResponse,
		linkedLabel?: string,
		linkError?: string
	) {
		upsertAccountInMetaCache(created);
		actionNotice = buildAccountCreatedNotice(
			created,
			createInitialMediaUser,
			'the media-server user',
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

	async function handleAccountUpdated(updated: AccountResponse, notice: string) {
		patchAccountInMetaCache(updated);
		if (manageAccount?.id === updated.id) {
			manageAccount = updated;
		}
		actionNotice = { tone: 'success', message: notice };
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
	}

	async function handleAccountDeleted(_deleted: AccountResponse, notice: string) {
		actionNotice = { tone: 'success', message: notice };
		await invalidateMiruQueries('users:', 'user:', 'history:users:');
	}

	async function handleTrackingChanged(
		result: UpdateUserTrackingResponse,
		notice: string,
		undoAction?: ActionNotice['undoAction']
	) {
		const wasFilteredToIgnored = trackingFilter === 'ignored';
		await invalidateMiruQueries('users:', 'user:', 'admin:console', 'admin:guardrails');
		if (result.discardedStreamCount > 0 && !streamsStore.isLive) {
			void streamsStore.refresh().catch(() => {});
		}
		trackingBusyUserId = null;
		const resetSuffix =
			wasFilteredToIgnored && !result.trackingIgnored && ignoredPeopleCount === 0
				? ' Showing all users.'
				: '';
		actionNotice = {
			tone: 'success',
			message: `${notice}${resetSuffix}`,
			...(undoAction ? { undoAction } : {})
		};
	}

	async function toggleUnlinkedTracking(
		user: UserSummaryDto,
		trackingIgnored: boolean
	): Promise<string | null> {
		const targetProfile = getLinkedProfiles(user)[0];
		const mediaUserId = targetProfile?.userId ?? user.id;
		trackingBusyUserId = mediaUserId;
		try {
			const res = unwrap(
				await api.PUT('/api/v1/users/{id}/tracking', {
					params: { path: { id: mediaUserId } },
					body: { trackingIgnored }
				})
			);
			const notice = formatTrackingToggleNotice({
				label: user.displayName || user.username,
				serverName: targetProfile?.serverName ?? user.serverName,
				trackingIgnored: res.trackingIgnored,
				discardedStreamCount: res.discardedStreamCount
			});
			const undoAction = !res.trackingIgnored
				? {
						label: 'Turn off again',
						onclick: (triggerEl: HTMLButtonElement) =>
							requestToggleUnlinkedTracking(user, true, triggerEl)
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

	function requestToggleUnlinkedTracking(
		user: UserSummaryDto,
		nextIgnored: boolean,
		triggerEl: HTMLButtonElement | null
	) {
		if (trackingBusyUserId !== null) return;
		if (nextIgnored) {
			trackingConfirmUser = user;
			trackingConfirmTriggerEl = triggerEl;
			trackingConfirmMounted = true;
			trackingConfirmOpen = true;
			return;
		}
		void toggleUnlinkedTracking(user, false);
	}

	async function handleConfirmIgnoreUnlinked(): Promise<string | null> {
		const user = trackingConfirmUser;
		if (!user) return null;
		return toggleUnlinkedTracking(user, true);
	}

	const trackingConfirmActiveStreams = $derived.by(() => {
		const user = trackingConfirmUser;
		if (!user) return 0;
		if (streamsStore.isLive) {
			return getUserActiveStreams(user, getLinkedProfiles(user)).length;
		}
		return user.isStreaming ? user.activeStreamCount : 0;
	});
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
		<div class="flex flex-col">
			<PageHeader
				title="Users"
				subtitle={hasLoaded
					? `${formatCount(totalPeopleCount, 'person', 'people')} · ${formatCount(realAccountsCount, 'Miru account', 'Miru accounts')} · ${streamingCount} streaming now · ${formatCount(totalPlays, 'lifetime play', 'lifetime plays')}`
					: 'People, Miru accounts, roles, and lifetime watch totals'}
				actionsClass="w-full md:ml-auto md:w-auto md:justify-end"
			>
				{#snippet badges()}
					{#if authStore.authMode !== 'none'}
						<Tag tone="neutral">Auth: {activeProviderLabel}</Tag>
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
							if (serverId && accessFilter === 'unlinked') {
								accessFilter = 'all';
							}
							syncUsersUrl();
						}}
					/>
					{#if hasUnlinkedMediaUsers || authStore.localEnabled}
						<div class="order-1 flex flex-wrap items-center gap-2 md:order-2">
							{#if hasUnlinkedMediaUsers}
								<Button
									variant={authStore.localEnabled ? 'outline' : 'primary'}
									size="sm"
									title="Group media-server profiles under one viewer without creating a Miru sign-in"
									onclick={() => openCreateUnclaimedProfile(null)}
									class="min-h-11 sm:min-h-8"
								>
									<Users class="h-3.5 w-3.5" />
									Create Viewer Profile
								</Button>
							{/if}
							{#if authStore.localEnabled}
								<Button
									variant="primary"
									size="sm"
									onclick={() => openCreateAccount(null)}
									class="min-h-11 sm:min-h-8"
								>
									<Plus class="h-3.5 w-3.5" />
									Create Account
								</Button>
							{/if}
						</div>
					{/if}
				{/snippet}
			</PageHeader>

			<div aria-live="polite" aria-atomic="true" class={actionNotice ? undefined : 'sr-only'}>
				{#if actionNotice}
					{@const notice = actionNotice}
					<div
						transition:modalBanner={{ duration: 220 }}
						role={notice.tone === 'warning' ? 'alert' : 'status'}
						class={cn(
							'mt-4 flex flex-wrap items-center justify-between gap-3 rounded-xl border px-4 py-2.5 text-xs',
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
					transition:modalBanner={{ duration: 220 }}
					role="alert"
					class="mt-4 flex flex-wrap items-center justify-between gap-3 rounded-xl border border-warning/40 bg-warning-soft px-4 py-2.5 text-xs text-warning"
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
		</div>

		<div class="flex flex-col">
			{#if isMobile.current}
				{@const activeMobileFilterCount =
					(accessFilter !== 'all' ? 1 : 0) +
					(trackingFilter === 'ignored' ? 1 : 0) +
					(sortBy !== 'plays' ? 1 : 0)}
				<div class="flex items-center gap-2">
					<div class="relative min-w-0 flex-1">
						<Search class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted" />
						<input
							type="search"
							use:searchShortcut
							bind:value={query}
							oninput={() => syncUsersUrl()}
							placeholder="Filter users…"
							aria-label="Filter users"
							aria-keyshortcuts="/"
							title="Press / to focus search"
							class={cn(
								'h-11 w-full rounded-lg border border-input-border bg-surface pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring [&::-webkit-search-cancel-button]:hidden',
								query ? 'pr-11' : 'pr-3'
							)}
						/>
						{#if query}
							<button
								type="button"
								onclick={() => {
									query = '';
									syncUsersUrl();
								}}
								aria-label="Clear search"
								title="Clear search"
								class="absolute right-0 top-1/2 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors motion-reduce:transition-none hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring"
							>
								<X class="h-3.5 w-3.5" />
							</button>
						{/if}
					</div>
					<button
						type="button"
						data-testid="users-mobile-filters-trigger"
						onclick={() => (mobileFiltersOpen = true)}
						class={cn(
							'inline-flex h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border px-3 font-heading text-xs font-semibold shadow-xs transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring dark:shadow-none',
							activeMobileFilterCount > 0
								? 'border-accent/60 bg-accent-soft/75 text-accent-hi'
								: 'border-input-border bg-surface text-fg-primary hover:border-border-strong'
						)}
					>
						<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5" />
						<span>Filters</span>
						{#if activeMobileFilterCount > 0}
							<span class="rounded-full bg-accent px-1.5 py-0.5 font-mono text-xs leading-none font-bold text-accent-fg tabular-nums">
								{activeMobileFilterCount}
							</span>
						{/if}
					</button>
				</div>

				<Sheet
					open={mobileFiltersOpen}
					onOpenChange={(next) => (mobileFiltersOpen = next)}
					title="Filter & Sort Users"
					description={accounts.length > 0 || users.length > 0
						? 'Narrow by account status and choose sort order'
						: 'Choose sort order for users'}
				>
					<div class="flex flex-col gap-4">
						<div class="flex flex-col gap-1.5">
							<label for="users-sort" class="font-heading text-xs font-semibold text-fg-secondary">
								Sort by
							</label>
							<Select
								id="users-sort"
								ariaLabel="Sort users"
								icon={ArrowUpDown}
								size="md"
								surface="surface"
								fullWidth
								options={SORT_OPTIONS}
								bind:value={sortBy}
								onchange={() => syncUsersUrl()}
								class="h-11 w-full text-xs"
							/>
						</div>
						{#if accounts.length > 0 || users.length > 0}
							<div class="flex flex-col gap-1.5">
								<span class="font-heading text-xs font-semibold text-fg-secondary">Account status</span>
								<SegmentedControl
									options={accessFilterOptions}
									value={accessFilter}
									onchange={(next) => {
										accessFilter = next;
										if (next === 'unlinked' && selectedServerId) {
											selectedServerId = null;
										}
										syncUsersUrl();
									}}
									label="Filter by account status"
									mobileTouchTarget
								/>
							</div>
						{/if}
						{#if ignoredPeopleCount > 0 || trackingFilter === 'ignored'}
							<div class="flex flex-col gap-1.5">
								<span class="font-heading text-xs font-semibold text-fg-secondary">Live tracking</span>
								<button
									type="button"
									data-testid="users-tracking-ignored-filter"
									aria-pressed={trackingFilter === 'ignored'}
									onclick={() => {
										trackingFilter = trackingFilter === 'ignored' ? 'all' : 'ignored';
										if (trackingFilter === 'ignored' && accessFilter === 'unlinked') {
											accessFilter = 'all';
										}
										syncUsersUrl();
									}}
									class={cn(
										'inline-flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 rounded-lg border px-3 font-heading text-xs font-semibold tabular-nums transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										trackingFilter === 'ignored'
											? 'border-warning/60 bg-warning-soft text-warning'
											: 'border-input-border bg-surface text-fg-primary hover:border-border-strong'
									)}
								>
									<span class="inline-flex items-center gap-2">
										<EyeOff aria-hidden="true" class="h-3.5 w-3.5 shrink-0" />
										<span>Tracking off ({ignoredPeopleCount})</span>
									</span>
									{#if trackingFilter === 'ignored'}
										<Check aria-hidden="true" class="h-4 w-4 shrink-0" />
									{/if}
								</button>
							</div>
						{/if}
					</div>
				</Sheet>
			{:else}
				<div class="flex flex-wrap items-center gap-2.5">
					<div class="relative min-w-52 flex-1 md:max-w-xs">
						<Search class="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-fg-muted" />
						<input
							type="search"
							use:searchShortcut
							bind:value={query}
							oninput={() => syncUsersUrl()}
							placeholder="Filter users…"
							aria-label="Filter users"
							aria-keyshortcuts="/"
							title="Press / to focus search"
							class={cn(
								'h-11 w-full rounded-lg border border-input-border bg-surface pl-9 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:h-9 [&::-webkit-search-cancel-button]:hidden',
								query ? 'pr-11 sm:pr-9' : 'pr-3 sm:pr-10'
							)}
						/>
						{#if query}
							<button
								type="button"
								onclick={() => {
									query = '';
									syncUsersUrl();
								}}
								aria-label="Clear search"
								title="Clear search"
								class="absolute right-0 top-1/2 inline-flex h-11 w-11 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors motion-reduce:transition-none hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:right-1 sm:h-7 sm:w-7"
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

					<Select
						id="users-sort"
						ariaLabel="Sort users"
						icon={ArrowUpDown}
						size="md"
						surface="surface"
						fullWidth={false}
						options={SORT_OPTIONS}
						bind:value={sortBy}
						onchange={() => syncUsersUrl()}
						class="h-11 w-full shrink-0 text-xs sm:h-9 sm:w-auto sm:min-w-40"
					/>

					{#if accounts.length > 0 || users.length > 0}
						<div class="ml-auto flex flex-wrap items-center justify-end gap-2">
							{#if ignoredPeopleCount > 0 || trackingFilter === 'ignored'}
								<button
									type="button"
									data-testid="users-tracking-ignored-filter"
									aria-pressed={trackingFilter === 'ignored'}
									onclick={() => {
										trackingFilter = trackingFilter === 'ignored' ? 'all' : 'ignored';
										if (trackingFilter === 'ignored' && accessFilter === 'unlinked') {
											accessFilter = 'all';
										}
										syncUsersUrl();
									}}
									class={cn(
										'inline-flex h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border px-2.5 font-heading text-xs font-semibold tabular-nums transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:h-9',
										trackingFilter === 'ignored'
											? 'border-warning/60 bg-warning-soft text-warning'
											: 'border-input-border bg-surface text-fg-secondary hover:border-border-strong hover:text-fg-primary'
									)}
								>
									<EyeOff aria-hidden="true" class="h-3.5 w-3.5" />
									<span>Tracking off ({ignoredPeopleCount})</span>
								</button>
							{/if}
							<SegmentedControl
								options={accessFilterOptions}
								value={accessFilter}
								onchange={(next) => {
									accessFilter = next;
									if (next === 'unlinked' && selectedServerId) {
										selectedServerId = null;
									}
									syncUsersUrl();
								}}
								label="Filter by account status"
							/>
						</div>
					{/if}
				</div>
			{/if}

			{#if trackingFilter === 'ignored'}
				<div
					data-testid="users-tracking-ignored-banner"
					transition:modalBanner={{ duration: 200, slideY: 0 }}
					class="mt-3 flex flex-col items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft/75 px-4 py-2.5 text-xs text-warning sm:flex-row sm:items-center sm:justify-between sm:gap-3"
				>
					<div class="flex min-w-0 flex-1 items-start gap-2 sm:items-center">
						<EyeOff class="mt-0.5 h-3.5 w-3.5 shrink-0 sm:mt-0" aria-hidden="true" />
						<span class="min-w-0 text-pretty tabular-nums">
							Showing {filteredEntries.length} of {totalPeopleCount}
							{totalPeopleCount === 1 ? 'person' : 'people'} with at least one server profile set to Tracking off (exempt from Live Activity, history, webhooks, and stream guardrails).
						</span>
					</div>
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => {
							trackingFilter = 'all';
							syncUsersUrl();
						}}
						class="min-h-11 shrink-0 sm:min-h-7"
					>
						Show all
					</Button>
				</div>
			{:else if accessFilter === 'unlinked'}
				<div
					transition:modalBanner={{ duration: 200, slideY: 0 }}
					class="mt-3 flex flex-wrap items-center justify-between gap-2.5 text-xs text-fg-secondary"
				>
					<div class="flex min-w-0 flex-1 items-center gap-2">
						<Info class="h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
						<span class="min-w-0 text-pretty">
							Showing Miru accounts that don’t have a linked media-server profile yet (applies across all servers).
						</span>
					</div>
				</div>
			{/if}
		</div>

		<div use:smoothResize={{ clip: false }} data-testid="users-directory" class="flex flex-col">
			{#if error}
				<div
					role="alert"
					class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
				>
					<div class="flex min-w-0 flex-1 items-center gap-2">
						<AlertTriangle class="h-4 w-4 shrink-0" aria-hidden="true" />
						<span class="min-w-0 text-pretty">{error}</span>
					</div>
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => void usersQuery.refetch()}
						class="min-h-11 shrink-0 sm:min-h-8"
					>
						Retry
					</Button>
				</div>
			{:else if loading && !hasLoaded}
				<div role="status" aria-busy="true" class="grid grid-cols-1 gap-3.5 md:grid-cols-2 xl:grid-cols-3">
					<span class="sr-only">Loading users…</span>
					{#each [0, 1, 2, 3, 4, 5] as idx (idx)}
						<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs dark:shadow-none">
							<div class="flex items-center gap-3">
								<Skeleton rounded="full" class="h-10 w-10 shrink-0" />
								<div class="flex min-w-0 flex-1 flex-col gap-1.5">
									<Skeleton class="h-4 w-32" />
									<Skeleton tone="muted" class="h-3 w-24" />
								</div>
							</div>
							<div class="flex flex-wrap gap-1.5">
								<Skeleton rounded="md" class="h-5 w-16" />
								<Skeleton tone="muted" rounded="md" class="h-5 w-20" />
							</div>
							<div class="flex items-center justify-between border-t border-border pt-2.5">
								<Skeleton tone="muted" class="h-3.5 w-20" />
								<Skeleton tone="muted" class="h-3.5 w-24" />
							</div>
						</div>
					{/each}
				</div>
			{:else}
				<div class="grid">
					{#if filteredEntries.length === 0}
						<div
							class={cn(
								'col-start-1 row-start-1 transition-opacity duration-150 motion-reduce:transition-none',
								refreshing && 'opacity-65'
							)}
							in:streamCardIn={{ duration: 200, delay: 75 }}
							out:streamCardOut={{ duration: 110 }}
						>
							{#if query.trim()}
								<EmptyState
									title={`No users match “${query.trim()}”`}
									action={{
										label: 'Clear search',
										onclick: () => {
											query = '';
											syncUsersUrl();
										}
									}}
								/>
							{:else if accessFilter !== 'all' || trackingFilter !== 'all'}
								<EmptyState
									title="No users in this view"
									description="Try switching back to All to see every person and Miru account."
									action={{
										label: 'Show all',
										onclick: () => {
											accessFilter = 'all';
											trackingFilter = 'all';
											syncUsersUrl();
										}
									}}
								/>
							{:else if loadedServerId}
								<EmptyState
									title="No users on this server"
									description="No synced media users belong to the selected server."
									action={{
										label: 'Show all servers',
										onclick: () => {
											selectedServerId = null;
											syncUsersUrl();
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
							bind:this={usersGridEl}
							data-testid="users-grid"
							class={cn(
								'relative col-start-1 row-start-1 grid grid-cols-1 gap-3.5 transition-opacity duration-150 motion-reduce:transition-none md:grid-cols-2 xl:grid-cols-3',
								refreshing && 'opacity-65'
							)}
							in:streamCardIn={{ duration: 200, delay: 75 }}
							out:streamCardOut={{ duration: 110 }}
						>
							{#each displayedEntries as entry (entry.key)}
								<div
									{@attach trackCardEl(entry.key)}
									class="h-full"
									in:streamCardIn={{ duration: 200, delay: cardTransitionState.hasExiting ? 75 : 0 }}
									out:userCardOut={{ key: entry.key, duration: 110 }}
									animate:flip={miruFlip((d) => Math.min(240, Math.max(200, Math.sqrt(d) * 11)))}
								>
									{#if entry.kind === 'viewer'}
										{@const user = entry.user}
										{@const account = entry.account}
										{@const unclaimed = isUnclaimedAccount(account)}
										{@const profiles = getLinkedProfiles(user)}
										{@const trackingSummary = getTrackingIgnoreSummary(profiles)}
										{@const singleMediaUserId = profiles[0]?.userId ?? user.id}
										{@const displayName = user.displayName || user.username}
										{@const streamBadge = getUserStreamBadge(user, profiles)}
										{@const isLiveStreaming = streamBadge !== null && !streamBadge.stale}
										{@const showServerBadges =
											serversStore.hasMultipleServers ||
											profiles.length > 1 ||
											profiles.some((p) => serversStore.isDisconnected(p.serverId))}
										<article
											data-testid="user-card"
											class={cn(
												'@container group relative miru-card-hover flex h-full flex-col gap-3 rounded-xl border bg-surface p-4 shadow-xs has-[a:focus-visible]:ring-2 has-[a:focus-visible]:ring-focus-ring hover:border-accent hover:shadow-sm dark:shadow-none dark:hover:shadow-none',
												isLiveStreaming && streamBadge.tone !== 'neutral' ? 'border-border-strong' : 'border-border'
											)}
										>
											<div class="flex items-start justify-between gap-3">
												<div class="flex min-w-0 flex-1 items-center gap-3">
													<ProxiedImage
														src={user.avatarUrl}
														alt=""
														fallbackLabel={displayName}
														variant="avatar"
														width={40}
														height={40}
														class="h-10 w-10 shrink-0 text-sm"
													/>
													<div class="min-w-0 flex-1">
														<h2
															title={displayName}
															class="truncate font-heading text-sm font-semibold text-fg-primary group-hover:text-accent-hi sm:text-base"
														>
															<a
																href={`/users/${encodeURIComponent(user.id)}`}
																class="after:absolute after:inset-0 after:rounded-xl focus-visible:outline-none"
															>
																{displayName}
															</a>
														</h2>
														<p class="truncate text-xs text-fg-muted">
															{#if account && !unclaimed && !isNoAuthAccount(account)}@{account.username}{:else if (unclaimed || isNoAuthAccount(account)) && profiles.length > 1}{profiles.length} linked servers{:else}@{user.username}{/if} · {#if isLiveStreaming}Active now{:else}<Timestamp at={user.lastSeenAtMs} />{/if}
														</p>
													</div>
												</div>

												{#if (account && !unclaimed && (account.disabled || account.selfLinkLocked)) || streamBadge}
													<div class="flex shrink-0 flex-wrap items-center justify-end gap-1.5">
														{#if account && !unclaimed && account.disabled}
															<StatusBadge tone="danger">Disabled</StatusBadge>
														{/if}
														{#if account && !unclaimed && account.selfLinkLocked}
															<StatusBadge tone="warning">Self-link locked</StatusBadge>
														{/if}
														{#if streamBadge}
															<StatusBadge
																tone={streamBadge.tone}
																pulse={streamBadge.pulse}
																title={streamBadge.stale ? 'Live updates unavailable — status may be stale' : undefined}
															>
																{streamBadge.label}
															</StatusBadge>
														{/if}
													</div>
												{/if}
											</div>

											{#if unclaimed || (account && !account.disabled) || trackingSummary.anyIgnored || showServerBadges}
												<div class="flex flex-wrap items-center gap-1.5">
													{#if unclaimed}
														<Tag tone="neutral">Unclaimed</Tag>
													{:else if account && !account.disabled}
														{#if account.role === 'ADMIN'}
															<Tag tone="primary">Admin</Tag>
														{:else}
															<Tag tone="neutral">{account.authProvider === 'OIDC' ? 'SSO User' : 'User'}</Tag>
														{/if}
													{/if}
													{#if trackingSummary.badgeLabel}
														<StatusBadge tone="warning">
															{#snippet indicator()}
																<EyeOff class="h-3 w-3 shrink-0" aria-hidden="true" />
															{/snippet}
															{trackingSummary.badgeLabel}
														</StatusBadge>
													{/if}
													{#if showServerBadges}
														{#each profiles as profile (profile.userId)}
															<ServerBadge
																serverId={profile.serverId}
																serverType={profile.serverType}
																serverName={profile.serverName}
																trackingOff={profiles.length > 1 && Boolean(profile.trackingIgnored)}
															/>
														{/each}
													{/if}
												</div>
											{/if}

											{#snippet unlinkedTrackingButton()}
												{@const isBusy = trackingBusyUserId === singleMediaUserId}
												<Button
													type="button"
													variant="outline"
													size="sm"
													disabled={trackingBusyUserId !== null}
													aria-busy={isBusy}
													aria-label={trackingSummary.allIgnored
														? `Resume tracking for ${displayName}`
														: `Turn off tracking for ${displayName}`}
													title={trackingSummary.allIgnored
														? 'Resume live tracking for this user'
														: 'Turn off live tracking for this user'}
													onclick={(e) =>
														requestToggleUnlinkedTracking(
															user,
															!trackingSummary.allIgnored,
															e.currentTarget as HTMLButtonElement
														)}
													class="min-h-11 sm:min-h-8"
												>
													{#if trackingSummary.allIgnored}
														<Eye class="h-3.5 w-3.5" />
														{isBusy ? 'Updating…' : 'Resume'}
													{:else}
														<EyeOff class="h-3.5 w-3.5" />
														{isBusy ? 'Updating…' : 'Turn off'}
													{/if}
												</Button>
											{/snippet}

											<div class="mt-auto flex flex-col gap-2.5 border-t border-border pt-2.5 @sm:flex-row @sm:items-end @sm:justify-between">
												<div class="flex items-end gap-5">
													<div>
														<p class="whitespace-nowrap text-xs text-fg-muted">Total Plays</p>
														<p class="font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
															{user.totalPlays.toLocaleString()}
														</p>
													</div>
													<div>
														<p class="whitespace-nowrap text-xs text-fg-muted">Watch Time</p>
														<p class="font-mono text-base font-bold text-fg-primary tabular-nums sm:text-lg">
															{formatDurationSec(user.totalWatchDurationSec)}
														</p>
													</div>
												</div>

												<div class="relative z-10 flex flex-wrap items-center justify-end gap-2 @sm:shrink-0">
													{#if accountsMetaReady && account}
														<Button
															type="button"
															variant="outline"
															size="sm"
															aria-label={`Manage ${displayName}`}
															onclick={() =>
																openManageAccount(
																	account,
																	null,
																	trackingFilter === 'ignored' ? 'links' : 'profile'
																)}
															class="min-h-11 sm:min-h-8"
														>
															<SlidersHorizontal class="h-3.5 w-3.5" />
															Manage
														</Button>
													{:else if accountsMetaReady && !account && !user.accountId && (authStore.localEnabled || accounts.length > 0 || unmergedMediaUsers.length > 0)}
														{#if !isAnonymousExternalUserId(user.externalUserId)}
															{@render unlinkedTrackingButton()}
														{/if}
														<Button
															type="button"
															variant="outline"
															size="sm"
															aria-label={`Link profile for ${displayName}`}
															onclick={() => openLinkMediaUser(user)}
															class="min-h-11 sm:min-h-8"
														>
															<Link2 class="h-3.5 w-3.5" />
															Link profile
														</Button>
													{:else}
														{#if !account && !user.accountId && !isAnonymousExternalUserId(user.externalUserId)}
															{@render unlinkedTrackingButton()}
														{/if}
														<span class="pointer-events-none inline-flex shrink-0 items-center gap-0.5 font-heading text-xs font-semibold text-accent-hi">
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
											class="flex h-full flex-col gap-3 rounded-xl border border-dashed border-border-strong bg-surface p-4 shadow-xs dark:shadow-none"
										>
											<div class="flex items-start justify-between gap-3">
												<div class="flex min-w-0 flex-1 items-center gap-3">
													<ProxiedImage
														src={account.avatarUrl}
														alt=""
														fallbackLabel={displayName}
														variant="avatar"
														width={40}
														height={40}
														class="h-10 w-10 shrink-0 text-sm"
													/>
													<div class="min-w-0 flex-1">
														<h2 class="truncate font-heading text-sm font-semibold text-fg-primary sm:text-base">
															{displayName}
														</h2>
														<p class="truncate text-xs text-fg-muted">
															{#if unclaimed}
																No Miru sign-in
															{:else if isNoAuthAccount(account)}
																No-auth admin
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
														{#if account.selfLinkLocked}
															<StatusBadge tone="warning">Self-link locked</StatusBadge>
														{/if}
														{#if account.role === 'ADMIN'}
															<Tag tone="primary">Admin</Tag>
														{:else}
															<Tag tone="neutral">User</Tag>
														{/if}
													{/if}
												</div>
											</div>

											<div class="flex flex-wrap items-center gap-1.5">
												{#if !unclaimed}
													<Tag tone={account.authProvider === 'OIDC' ? 'accent' : 'neutral'}>
														{formatAuthProviderLabel(account.authProvider)}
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
													class="min-h-11 sm:min-h-8"
												>
													<SlidersHorizontal class="h-3.5 w-3.5" />
													Manage
												</Button>
											</div>
										</article>
									{/if}
								</div>
							{/each}
						</div>
					{/if}
				</div>
			{/if}
		</div>
	{/if}
</div>

{#if authStore.isAdmin}
	{#if authStore.localEnabled && (createMounted || createOpen)}
		{#if createAccountSheet.Component}
			{@const CreateAccountSheet = createAccountSheet.Component}
			<CreateAccountSheet
				bind:open={createOpen}
				initialLinkedMediaUser={createInitialMediaUser}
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
				initialLinkedMediaUser={createUnclaimedInitialMediaUser}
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

	{#if linkSheetMounted || linkSheetOpen}
		{#if linkMediaUserSheet.Component}
			{@const LinkMediaUserSheet = linkMediaUserSheet.Component}
			<LinkMediaUserSheet
				bind:open={linkSheetOpen}
				mediaUser={linkMediaUser}
				{accounts}
				mediaUsers={unmergedMediaUsers}
				onselectaccount={(acc, mu) => openManageAccount(acc, mu.id)}
				oncreateaccount={(mu) => openCreateAccount(mu)}
				oncreateunclaimed={(mu) => openCreateUnclaimedProfile(mu)}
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
				id={`users-ignore-${trackingConfirmUser?.id ?? 'none'}`}
				targetName={trackingConfirmUser
					? trackingConfirmUser.displayName || trackingConfirmUser.username
					: ''}
				serverId={trackingConfirmUser
					? (getLinkedProfiles(trackingConfirmUser)[0]?.serverId ?? trackingConfirmUser.serverId ?? null)
					: null}
				serverType={trackingConfirmUser
					? (getLinkedProfiles(trackingConfirmUser)[0]?.serverType ?? trackingConfirmUser.serverType ?? null)
					: null}
				serverName={trackingConfirmUser
					? (getLinkedProfiles(trackingConfirmUser)[0]?.serverName ?? trackingConfirmUser.serverName ?? null)
					: null}
				activeStreamCount={trackingConfirmActiveStreams}
				onconfirm={handleConfirmIgnoreUnlinked}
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
