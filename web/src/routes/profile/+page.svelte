<script lang="ts" module>
	const loadManageAccountSheet = () => import('$components/miru/ManageAccountSheet.svelte');
</script>

<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Eye from '@lucide/svelte/icons/eye';
	import History from '@lucide/svelte/icons/history';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Lock from '@lucide/svelte/icons/lock';
	import LogOut from '@lucide/svelte/icons/log-out';
	import Moon from '@lucide/svelte/icons/moon';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Sun from '@lucide/svelte/icons/sun';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountResponse,
		ConfirmSelfLinkResponse,
		PersonalHighlightsResponse,
		PersonalRequestFunnelResponse,
		PersonalWaitingRequestDto,
		SelfLinkOptionsResponse,
		UserDetailResponse,
		UserRecentPlayDto,
		UserSummaryDto
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import Popover from '$components/ui/Popover.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import HighlightPatternCard, {
		type HighlightPatternCardMediaRef
	} from '$components/miru/HighlightPatternCard.svelte';
	import PersonalRequestsCard, {
		type PersonalRequestRange
	} from '$components/miru/PersonalRequestsCard.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import SelfLinkMediaServerModal from '$components/miru/SelfLinkMediaServerModal.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import WrappedPatternIcon from '$components/miru/WrappedPatternIcon.svelte';
	import { accountLabel, isNoAuthAccount } from '$lib/accounts';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { runThemeTransition } from '$lib/motion';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { canUseSelfServiceLinking } from '$lib/selfLinking';
	import { formatDurationSec } from '$lib/format/datetime';
	import { formatMediaTitle } from '$lib/format/streams';
	import { cn } from '$lib/utils';
	import {
		clearDismissedHighlightsWindowKey,
		formatPatternEyebrow,
		getPatternThemeAccent,
		readDismissedHighlightsWindowKey,
		resolveEffectiveTimeZone,
		resolvePersonalHighlightsScopeKey
	} from '$lib/wrappedHighlights';
	import { getDefaultWrappedYear, isWrappedSeason } from '$lib/wrappedSeason';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { themeStore } from '$stores/theme.svelte';

	const highlightsScopeKey = $derived(resolvePersonalHighlightsScopeKey(authStore));
	const effectiveTimeZone = $derived(resolveEffectiveTimeZone(preferencesStore.prefs.timeZone));

	const highlightsQuery = createMiruQuery<PersonalHighlightsResponse>(() => {
		const scopeKey = highlightsScopeKey;
		const tz = effectiveTimeZone;
		return {
			key: scopeKey ? queryKeys.personalHighlights(scopeKey, tz) : null,
			enabled: !authStore.loading && !preferencesStore.awaitingInitialLoad && scopeKey !== null,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			clearOnError: true,
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/highlights/current', {
						params: {
							query: {
								...(tz ? { tz } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const highlights = $derived(highlightsQuery.data);
	let dismissedWindowKey = $state<string | null>(readDismissedHighlightsWindowKey());
	let restoredHighlightsWindowKey = $state<string | null>(null);

	let personalRequestsRange = $state<PersonalRequestRange>('all');
	let personalRequestsExpanded = $state(false);
	const PERSONAL_REQUESTS_DEFAULT_LIMIT = 5;
	const PERSONAL_REQUESTS_EXPANDED_LIMIT = 100;
	const personalRequestsLimit = $derived(
		personalRequestsExpanded ? PERSONAL_REQUESTS_EXPANDED_LIMIT : PERSONAL_REQUESTS_DEFAULT_LIMIT
	);
	const requestsFeatureEnabled = $derived(
		capabilitiesStore.mediaRequestsEnabled &&
			(capabilitiesStore.seerrIntegrationEnabled || serversStore.hasMediaRequestServer)
	);

	const personalRequestsQuery = createMiruQuery<PersonalRequestFunnelResponse>(() => {
		const scopeKey = highlightsScopeKey;
		const range = personalRequestsRange;
		const limit = personalRequestsLimit;
		const scopePrefix = scopeKey ? `stats:request-funnel-me:${scopeKey}:` : null;
		return {
			key: scopeKey ? queryKeys.personalRequestFunnel(scopeKey, range, limit) : null,
			enabled: !authStore.loading && scopeKey !== null && requestsFeatureEnabled,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			keepPreviousData: scopePrefix
				? (prevKey, nextKey) => prevKey.startsWith(scopePrefix) && nextKey.startsWith(scopePrefix)
				: false,
			clearOnError: false,
			fallbackError: "Couldn't load your requests.",
			fetcher: (signal) =>
				api
					.GET('/api/v1/stats/request-funnel/me', {
						params: {
							query: {
								range,
								...(limit !== PERSONAL_REQUESTS_DEFAULT_LIMIT ? { limit } : {})
							}
						},
						signal
					})
					.then(unwrap)
		};
	});

	const personalRequests = $derived(personalRequestsQuery.data);

	const personalViewerId = $derived(
		highlightsScopeKey !== null
			? authStore.principal?.accountId?.trim() ||
					authStore.principal?.linkedMediaUserIds?.[0]?.trim() ||
					null
			: null
	);

	const watchPulseQuery = createMiruQuery<UserDetailResponse>(() => {
		const id = personalViewerId;
		return {
			key: id ? queryKeys.userDetail(id, null) : null,
			enabled: !authStore.loading && id !== null,
			staleTimeMs: ROUTE_CACHE_TTL_MS,
			clearOnError: false,
			fetcher: (signal) =>
				api
					.GET('/api/v1/users/{id}', {
						params: {
							path: { id: id! }
						},
						signal
					})
					.then(unwrap)
		};
	});

	const watchPulseData = $derived.by(() => {
		const data = watchPulseQuery.data;
		if (
			!data ||
			typeof data.totalPlays !== 'number' ||
			typeof data.totalWatchDurationSec !== 'number' ||
			!Array.isArray(data.recentPlays)
		) {
			return null;
		}
		return data;
	});

	// Admin self-service media links sheet state (for quick onboarding from empty state)
	let mediaLinksSheetOpen = $state(false);
	const manageAccountSheet = createLazyComponent(loadManageAccountSheet);
	let mediaLinksLoading = $state(false);
	let mediaLinksError = $state<string | null>(null);
	let mediaLinksNotice = $state<string | null>(null);
	let mediaLinksAccount = $state.raw<AccountResponse | null>(null);
	let mediaLinksAccounts = $state.raw<AccountResponse[]>([]);
	let mediaLinksUsers = $state.raw<UserSummaryDto[]>([]);
	let mediaLinksEmailLinkingEnabled = $state(false);
	let selfLinkModalOpen = $state(false);

	const canQuerySelfLinkOptions = $derived(
		!authStore.isAdmin && canUseSelfServiceLinking(authStore)
	);

	const selfLinkOptionsQuery = createMiruQuery<SelfLinkOptionsResponse>(() => ({
		key: queryKeys.selfLinkOptions(),
		enabled: canQuerySelfLinkOptions,
		allowUnlinked: true,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fallbackError: 'Couldn’t check self-service linking availability.',
		fetcher: (signal) =>
			api.GET('/api/v1/auth/me/media-links/options', { signal }).then(unwrap)
	}));

	const selfLinkOptionsLoading = $derived(
		canQuerySelfLinkOptions && selfLinkOptionsQuery.loading && !selfLinkOptionsQuery.hasLoaded
	);
	const selfLinkLocked = $derived(Boolean(selfLinkOptionsQuery.data?.selfLinkLocked));
	const selfLinkServers = $derived(
		!selfLinkLocked && Array.isArray(selfLinkOptionsQuery.data?.servers)
			? selfLinkOptionsQuery.data.servers
			: []
	);
	const canSelfLink = $derived(selfLinkServers.length > 0);

	const principalDisplayLabel = $derived(
		authStore.principal ? accountLabel(authStore.principal) : 'Profile'
	);
	const isNoAuthPrincipal = $derived(isNoAuthAccount(authStore.principal));
	const linkedCount = $derived(authStore.principal?.linkedMediaUserIds?.length ?? 0);
	const linkedMediaUsers = $derived(authStore.principal?.linkedMediaUsers ?? []);
	const hasNoConfiguredServers = $derived(
		serversStore.loaded && serversStore.configuredServers.length === 0
	);
	const inWrappedSeason = $derived(isWrappedSeason(new Date(), preferencesStore.prefs.timeZone));
	const defaultWrappedYear = $derived(
		getDefaultWrappedYear(new Date(), preferencesStore.prefs.timeZone)
	);
	const canMobileSignOut = $derived(authStore.authMode !== 'none' && authStore.authenticated);

	let mobileSignOutOpen = $state(false);
	const mobileSignOutTitleId = 'profile-mobile-sign-out-title';

	function handleMobileSignOutOpenChange(next: boolean) {
		if (!next && authStore.loggingOut) return;
		mobileSignOutOpen = next;
	}

	const profileMetaLine = $derived.by(() => {
		const p = authStore.principal;
		if (!p) return '';
		const parts: string[] = [];
		if (isNoAuthPrincipal) {
			parts.push('No-auth admin');
		} else {
			if (p.username) parts.push(`@${p.username}`);
			if (authStore.authMode === 'none') {
				parts.push('Auth disabled');
			} else {
				parts.push(p.authProvider === 'OIDC' ? 'SSO' : 'Local');
			}
		}
		if (linkedCount > 0) {
			parts.push(`${linkedCount} ${linkedCount === 1 ? 'linked profile' : 'linked profiles'}`);
		}
		return parts.join(' · ');
	});

	const displayedPatterns = $derived(highlights?.patterns ?? []);

	const showWatchPulse = $derived(
		!authStore.isUnlinkedUser &&
			authStore.authenticated &&
			highlightsScopeKey !== null &&
			watchPulseData !== null &&
			watchPulseData.totalPlays > 0
	);

	const showHighlightsSection = $derived(
		!authStore.isUnlinkedUser && authStore.authenticated && displayedPatterns.length > 0
	);

	const showPersonalRequestsSection = $derived(
		!authStore.isUnlinkedUser &&
			authStore.authenticated &&
			highlightsScopeKey !== null &&
			requestsFeatureEnabled &&
			Boolean(personalRequests?.seerrConfigured && personalRequests.hasAnyRequests)
	);

	const highlightsFailed = $derived(
		highlightsScopeKey !== null &&
			!highlightsQuery.loading &&
			Boolean(highlightsQuery.error) &&
			displayedPatterns.length === 0
	);

	const requestsFailed = $derived(
		highlightsScopeKey !== null &&
			requestsFeatureEnabled &&
			!personalRequestsQuery.loading &&
			Boolean(personalRequestsQuery.error) &&
			!personalRequests
	);

	const bothHubSectionsFailed = $derived(highlightsFailed && requestsFailed);
	const showHighlightsError = $derived(highlightsFailed && !bothHubSectionsFailed);
	const showRequestsError = $derived(requestsFailed && !bothHubSectionsFailed);
	const anyHubSectionFailed = $derived(highlightsFailed || requestsFailed);

	const watchPulseLoading = $derived(
		personalViewerId !== null &&
			!showWatchPulse &&
			(watchPulseQuery.loading || (!watchPulseQuery.hasLoaded && !watchPulseQuery.error))
	);

	const highlightsLoading = $derived(
		highlightsScopeKey !== null &&
			!showHighlightsSection &&
			(highlightsQuery.loading || (!highlightsQuery.hasLoaded && !highlightsQuery.error))
	);

	const requestsLoading = $derived(
		highlightsScopeKey !== null &&
			requestsFeatureEnabled &&
			!personalRequests &&
			(personalRequestsQuery.loading ||
				(!personalRequestsQuery.hasLoaded && !personalRequestsQuery.error))
	);

	const capabilitiesPending = $derived(
		highlightsScopeKey !== null && capabilitiesStore.loading
	);

	const hubQueriesLoading = $derived(
		highlightsLoading || requestsLoading || capabilitiesPending
	);

	const combinedHubError = $derived.by(() => {
		if (!bothHubSectionsFailed) return null;
		const hErr = highlightsQuery.error?.trim() || "Couldn't load your personal highlights.";
		const rErr = personalRequestsQuery.error?.trim() || "Couldn't load your requests.";
		return hErr === rErr ? hErr : `${hErr} ${rErr}`;
	});

	const showExploreSection = $derived(
		!authStore.loading &&
			authStore.authenticated &&
			!authStore.isUnlinkedUser &&
			linkedCount > 0 &&
			!hubQueriesLoading &&
			!bothHubSectionsFailed
	);

	const showHubEmptyState = $derived(
		!authStore.loading &&
			authStore.authenticated &&
			!showWatchPulse &&
			!watchPulseLoading &&
			!showHighlightsSection &&
			!showPersonalRequestsSection &&
			!hubQueriesLoading &&
			!anyHubSectionFailed
	);

	const highlightsThemeAccent = $derived(
		highlights?.theme ? getPatternThemeAccent(highlights.theme) : null
	);
	const highlightsTitle = $derived(highlights?.title?.trim() || 'Highlights & Patterns');
	const highlightsSubtitle = $derived.by(() => {
		switch (highlights?.window) {
			case 'halloween':
				return 'Seasonal watch patterns for October';
			case 'festive':
				return 'Holiday watch patterns from your history';
			case 'new_year':
				return 'New Year watch patterns from your history';
			case 'valentines':
				return 'Seasonal watch patterns for February';
			case 'spring':
				return 'Spring watch patterns from your history';
			case 'summer':
				return 'Summer watch patterns from your history';
			case 'autumn':
				return 'Autumn watch patterns from your history';
			case 'winter':
				return 'Winter watch patterns from your history';
			default:
				return 'Highlights from your watch history';
		}
	});

	function retryHubQueries() {
		void highlightsQuery.refetch();
		if (requestsFeatureEnabled) {
			void personalRequestsQuery.refetch();
		}
	}

	const effectiveHighlightsWindowKey = $derived(
		highlights ? highlights.windowKey?.trim() || highlights.window : null
	);

	const canRestoreDashboardHighlights = $derived(
		preferencesStore.prefs.showDashboardHighlights &&
			effectiveHighlightsWindowKey !== null &&
			dismissedWindowKey === effectiveHighlightsWindowKey
	);

	const showRestoredHighlightsConfirmation = $derived(
		preferencesStore.prefs.showDashboardHighlights &&
			effectiveHighlightsWindowKey !== null &&
			restoredHighlightsWindowKey === effectiveHighlightsWindowKey &&
			dismissedWindowKey !== effectiveHighlightsWindowKey
	);

	let lastHighlightsWindowKey: string | null = null;
	$effect(() => {
		const currentKey = effectiveHighlightsWindowKey;
		if (currentKey !== lastHighlightsWindowKey) {
			lastHighlightsWindowKey = currentKey;
			dismissedWindowKey = readDismissedHighlightsWindowKey();
			if (restoredHighlightsWindowKey !== null && restoredHighlightsWindowKey !== currentKey) {
				restoredHighlightsWindowKey = null;
			}
		}
	});

	function handleRestoreDashboardHighlights() {
		clearDismissedHighlightsWindowKey();
		dismissedWindowKey = null;
		restoredHighlightsWindowKey = effectiveHighlightsWindowKey;
	}

	function openWaitingRequestMedia(
		item: PersonalWaitingRequestDto,
		anchorEl?: HTMLElement | null
	) {
		const sid = item.serverId.trim() || null;
		void mediaDetailsModal.open(item.ratingKey, {
			...(item.mediaType === 'tv' ? { preferSeries: true } : {}),
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: true,
			title: item.title,
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}

	function openPatternMedia(
		mediaRef: HighlightPatternCardMediaRef,
		anchorEl?: HTMLElement | null
	) {
		const sid = mediaRef.serverId?.trim() || null;
		void mediaDetailsModal.open(mediaRef.ratingKey, {
			...(mediaRef.mediaType === 'show' ? { preferSeries: true } : {}),
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: mediaRef.mediaAvailable,
			title: mediaRef.title,
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}

	function openLastWatchedMedia(play: UserRecentPlayDto, anchorEl?: HTMLElement | null) {
		const sid = play.serverId.trim() || null;
		const title = play.grandparentTitle ? `${play.grandparentTitle} · ${play.title}` : play.title;
		void mediaDetailsModal.open(play.ratingKey, {
			...(sid ? { serverId: sid } : {}),
			mediaAvailable: play.mediaAvailable,
			title,
			serverName: sid ? serversStore.byId(sid)?.name : null,
			anchorEl: anchorEl ?? null
		});
	}

	async function openManageMediaLinks() {
		const principal = authStore.principal;
		if (!principal || !authStore.isAdmin || mediaLinksLoading) return;
		mediaLinksLoading = true;
		mediaLinksError = null;
		mediaLinksNotice = null;
		try {
			const [accRes, usersRes, sheetComponent] = await Promise.all([
				api.GET('/api/v1/admin/accounts'),
				api.GET('/api/v1/users', { params: { query: { merged: false, includeStats: false } } }),
				manageAccountSheet.retry()
			]);
			if (!sheetComponent) {
				mediaLinksError = manageAccountSheet.error ?? 'Failed to load account manager.';
				return;
			}
			const accData = unwrap(accRes);
			const usersData = unwrap(usersRes);
			const selfAccount = accData.accounts.find((a) => a.id === principal.accountId) ?? null;
			if (!selfAccount) {
				mediaLinksError = 'Unable to load your admin account details.';
				return;
			}
			mediaLinksAccounts = accData.accounts;
			mediaLinksEmailLinkingEnabled = accData.emailLinkingEnabled ?? false;
			mediaLinksUsers = usersData.users;
			mediaLinksAccount = selfAccount;
			mediaLinksSheetOpen = true;
		} catch (err) {
			mediaLinksError = err instanceof MiruApiError ? err.detail : 'Failed to load media server users';
		} finally {
			mediaLinksLoading = false;
		}
	}

	function handleSelfLinked(result: ConfirmSelfLinkResponse, serverName: string | null) {
		const resolvedServerName =
			serverName ??
			selfLinkServers.find((s) => s.serverId === result.serverId)?.serverName ??
			serversStore.byId(result.serverId)?.name ??
			'your media server';
		mediaLinksNotice = `Linked ${result.displayName || result.username} on ${resolvedServerName}.`;
	}

	function handleMediaLinksUpdated(updated: AccountResponse, notice?: string) {
		mediaLinksAccount = updated;
		mediaLinksAccounts = mediaLinksAccounts.map((a) => (a.id === updated.id ? updated : a));
		mediaLinksNotice = notice?.trim() || 'Updated your media server links.';
		void invalidateMiruQueries(
			queryKeys.selfLinkOptions(),
			'users:',
			'user:',
			'history:users:',
			'wrapped:',
			'highlights:',
			'stats:request-funnel-me:'
		);
	}
</script>

<svelte:head>
	<title>Profile · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader title={principalDisplayLabel}>
		{#snippet leading()}
			<ProxiedImage
				src={authStore.principal?.avatarUrl}
				alt=""
				fallbackLabel={principalDisplayLabel}
				variant="avatar"
				width={56}
				height={56}
				eager
				class="h-14 w-14 text-base"
			/>
		{/snippet}

		{#snippet badges()}
			{#if authStore.principal?.role === 'ADMIN' && !(isNoAuthPrincipal && !authStore.principal.hasCustomDisplayName)}
				<Tag tone="primary">Admin</Tag>
			{/if}
		{/snippet}

		{#snippet meta()}
			{#if profileMetaLine}
				<p class="text-xs text-fg-secondary sm:text-sm">{profileMetaLine}</p>
			{/if}
		{/snippet}

		{#snippet details()}
			{#if linkedMediaUsers.length > 0}
				<div class="flex flex-wrap items-center gap-x-3 gap-y-2 pt-0.5">
					<ul
						aria-label="Linked media server profiles"
						class="flex flex-wrap items-center gap-x-3 gap-y-1.5"
					>
						{#each linkedMediaUsers as profile (profile.id)}
							<li class="inline-flex min-w-0 items-center gap-1.5 text-xs text-fg-secondary">
								<ServerBadge serverId={profile.serverId} />
								<span class="truncate font-medium text-fg-primary">
									{profile.displayName || profile.username}
								</span>
							</li>
						{/each}
					</ul>
					{#if canSelfLink}
						<Button
							type="button"
							variant="outline"
							size="sm"
							class="min-h-11 shrink-0 sm:min-h-8"
							onclick={() => (selfLinkModalOpen = true)}
						>
							<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
							Link another server
						</Button>
					{/if}
				</div>
			{/if}
		{/snippet}

		{#snippet actions()}
			<div class="flex w-full items-center justify-between gap-2 sm:w-auto sm:justify-end">
				<div class="flex items-center gap-2">
					<a
						href="/settings"
						class={cn(
							buttonVariants({ variant: 'outline', size: 'sm' }),
							'min-h-11 px-3.5 md:h-8 md:min-h-0 md:px-3'
						)}
					>
						<SlidersHorizontal class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						Settings
					</a>
					<button
						type="button"
						onclick={(e) => runThemeTransition(() => void preferencesStore.toggleTheme(), { origin: e.currentTarget })}
						title={themeStore.resolved === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
						class="inline-flex min-h-11 min-w-11 shrink-0 cursor-pointer items-center justify-center gap-1.5 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-secondary transition-[background-color,border-color,color,scale] duration-150 hover:border-border-strong hover:bg-elevated hover:text-fg-primary active:scale-95 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 md:hidden"
					>
						<span aria-hidden="true" class="miru-theme-icon">
							<span class="miru-theme-icon-layer miru-theme-icon-sun" data-active={themeStore.resolved === 'dark' ? 'true' : 'false'}>
								<Sun class="h-4 w-4" />
							</span>
							<span class="miru-theme-icon-layer miru-theme-icon-moon" data-active={themeStore.resolved !== 'dark' ? 'true' : 'false'}>
								<Moon class="h-4 w-4" />
							</span>
						</span>
						<span>{themeStore.resolved === 'dark' ? 'Light' : 'Dark'}<span class="sr-only"> theme</span></span>
					</button>
				</div>
				{#if canMobileSignOut}
					<Popover
						open={mobileSignOutOpen}
						onOpenChange={handleMobileSignOutOpenChange}
						side="bottom"
						align="end"
						ariaLabelledby={mobileSignOutTitleId}
						class="w-64"
					>
						{#snippet trigger({ props })}
							<button
								{...props}
								type="button"
								class="inline-flex min-h-11 shrink-0 cursor-pointer items-center justify-center gap-1.5 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-secondary transition-[background-color,border-color,color,transform,translate,scale] duration-150 hover:border-danger/40 hover:bg-danger-soft hover:text-danger active:scale-95 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 data-[state=open]:border-danger/40 data-[state=open]:bg-danger-soft data-[state=open]:text-danger md:hidden"
							>
								<LogOut aria-hidden="true" class="h-4 w-4 shrink-0" />
								<span>Sign out</span>
							</button>
						{/snippet}
						<SignOutConfirmation
							titleId={mobileSignOutTitleId}
							oncancel={() => handleMobileSignOutOpenChange(false)}
							onsignedout={() => (mobileSignOutOpen = false)}
						/>
					</Popover>
				{/if}
			</div>
		{/snippet}
	</PageHeader>

	{#if mediaLinksNotice}
		<div
			role="status"
			aria-live="polite"
			class="animate-fade-in flex items-center justify-between gap-3 rounded-xl border border-success/35 bg-success-soft px-4 py-3 text-sm text-success"
		>
			<div class="flex min-w-0 items-center gap-2.5">
				<Check class="h-4 w-4 shrink-0" aria-hidden="true" />
				<span class="font-medium text-pretty">{mediaLinksNotice}</span>
			</div>
			<button
				type="button"
				aria-label="Dismiss confirmation"
				onclick={() => (mediaLinksNotice = null)}
				class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-success/80 transition-colors hover:bg-success/10 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
			>
				<X class="h-4 w-4" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if showWatchPulse && watchPulseData}
		{@const lastPlay = watchPulseData.recentPlays[0] ?? null}
		{@const lastPlayTitle = lastPlay ? formatMediaTitle(lastPlay) : null}
		<section
			aria-label="Your watch pulse"
			class="flex min-w-0 flex-col gap-3 rounded-xl border border-border bg-surface p-4 shadow-xs sm:flex-row sm:items-center sm:justify-between sm:gap-5 sm:p-5 dark:shadow-none"
		>
			<div class="flex shrink-0 flex-wrap items-center gap-x-6 gap-y-2">
				<div class="flex flex-col gap-0.5">
					<span class="font-heading text-xs font-semibold text-fg-secondary">All-time plays</span>
					<span class="font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums">
						{watchPulseData.totalPlays.toLocaleString()}
					</span>
				</div>
				<div class="hidden h-8 w-px bg-border sm:block" aria-hidden="true"></div>
				<div class="flex flex-col gap-0.5">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Watch time</span>
					<span class="font-mono text-xl font-bold tracking-tight text-fg-primary tabular-nums">
						{formatDurationSec(watchPulseData.totalWatchDurationSec)}
					</span>
				</div>
			</div>

			{#if lastPlay && lastPlayTitle}
				<button
					type="button"
					onclick={(e) => openLastWatchedMedia(lastPlay, e.currentTarget)}
					class="group flex min-w-0 cursor-pointer items-center gap-3 rounded-lg bg-elevated px-3 py-2 text-left transition-colors duration-150 hover:bg-subtle/60 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:max-w-sm"
				>
					{#if lastPlay.thumbUrl}
						<ProxiedImage
							src={lastPlay.thumbUrl}
							serverId={lastPlay.serverId}
							alt=""
							fallbackLabel={lastPlayTitle.primary}
							variant="poster"
							width={28}
							height={42}
							class="h-10.5 w-7 shrink-0 rounded-sm"
						/>
					{:else}
						<span
							class="flex h-10.5 w-7 shrink-0 items-center justify-center rounded-sm bg-surface text-fg-secondary"
						>
							<History aria-hidden="true" class="h-3.5 w-3.5" />
						</span>
					{/if}
					<span class="flex min-w-0 flex-1 flex-col gap-0.5">
						<span class="flex flex-wrap items-center gap-1.5 text-xs text-fg-secondary">
							<span class="font-heading font-semibold">Last watched</span>
							<span aria-hidden="true">·</span>
							<Timestamp
								at={lastPlay.stoppedAtMs || lastPlay.startedAtMs}
								class="font-mono text-xs text-fg-secondary"
							/>
							{#if serversStore.hasMultipleServers && lastPlay.serverId}
								<ServerBadge serverId={lastPlay.serverId} compact class="bg-surface" />
							{/if}
						</span>
						<span
							class="truncate font-heading text-sm font-semibold text-fg-primary transition-colors group-hover:text-accent-hi motion-reduce:transition-none"
						>
							{lastPlayTitle.primary}
						</span>
						{#if lastPlayTitle.secondary}
							<span class="truncate text-xs text-fg-secondary">
								{lastPlayTitle.secondary}
							</span>
						{/if}
					</span>
					<ChevronRight
						aria-hidden="true"
						class="h-4 w-4 shrink-0 text-fg-secondary transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none"
					/>
				</button>
			{/if}
		</section>
	{/if}

	{#if showHighlightsSection}
		<section
			aria-labelledby="profile-highlights-heading"
			data-highlights-window={highlights?.window ?? 'evergreen'}
			use:smoothResize
			class="flex min-w-0 flex-col gap-3.5 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex flex-wrap items-center justify-between gap-x-3 gap-y-2.5">
				<div class="flex min-w-0 flex-1 basis-[200px] items-center gap-3.5">
					{#if highlights?.theme && highlightsThemeAccent}
						<span
							class={cn(
								'flex h-10 w-10 shrink-0 items-center justify-center rounded-lg',
								highlightsThemeAccent.iconWrapClass
							)}
						>
							<WrappedPatternIcon theme={highlights.theme} class="h-4.5 w-4.5" />
						</span>
					{:else}
						<span
							class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent-hi"
						>
							<Sparkles aria-hidden="true" class="h-4.5 w-4.5" />
						</span>
					{/if}
					<div class="flex min-w-0 flex-col gap-0.5">
						<h2
							id="profile-highlights-heading"
							class="flex flex-wrap items-center gap-2 font-heading text-base font-semibold text-fg-primary"
						>
							<span>{highlightsTitle}</span>
						</h2>
						<p class="text-xs text-fg-secondary text-pretty">
							{highlightsSubtitle}
						</p>
					</div>
				</div>
				<div class="flex min-w-0 flex-wrap items-center gap-1.5" aria-live="polite" aria-atomic="true">
					{#if canRestoreDashboardHighlights}
						<Button
							type="button"
							variant="secondary"
							size="sm"
							onclick={handleRestoreDashboardHighlights}
						>
							<Eye class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							Show on Live Activity
						</Button>
					{:else if showRestoredHighlightsConfirmation}
						<span
							role="status"
							class="animate-fade-in inline-flex h-8 shrink-0 items-center gap-1.5 rounded-lg border border-success/35 bg-success-soft px-2.5 font-heading text-xs font-semibold text-success"
						>
							<Check class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
							<span>Shown on Live Activity</span>
						</span>
					{/if}
				</div>
			</div>

			<div
				class={cn(
					'grid gap-2.5',
					displayedPatterns.length === 1
						? 'grid-cols-1'
						: displayedPatterns.length === 2 || displayedPatterns.length === 4
							? 'grid-cols-1 sm:grid-cols-2'
							: displayedPatterns.length % 2 === 1
								? 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3 [&>*:last-child]:sm:col-span-2 [&>*:last-child]:lg:col-span-1'
								: 'grid-cols-1 sm:grid-cols-2 lg:grid-cols-3'
				)}
			>
				{#each displayedPatterns as pattern (pattern.id)}
					<HighlightPatternCard
						eyebrow={formatPatternEyebrow(pattern.eyebrow, pattern.kind)}
						headline={pattern.headline}
						subtitle={pattern.subtitle}
						metricLabel={pattern.metricLabel}
						kind={pattern.kind}
						theme={pattern.theme}
						mediaRef={pattern.mediaRef}
						surface="row"
						onselect={openPatternMedia}
					/>
				{/each}
			</div>
		</section>
	{:else if highlightsLoading}
		<section
			aria-label="Loading profile highlights"
			aria-busy="true"
			class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex items-center gap-3.5">
				<Skeleton class="h-10 w-10 rounded-lg" />
				<div class="flex flex-col gap-1.5">
					<Skeleton class="h-4 w-40" />
					<Skeleton class="h-3 w-56" />
				</div>
			</div>
			<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-3">
				<Skeleton class="h-24 w-full rounded-lg" />
				<Skeleton class="h-24 w-full rounded-lg" />
				<Skeleton class="h-24 w-full rounded-lg" />
			</div>
		</section>
	{:else if showHighlightsError && highlightsQuery.error}
		<section
			role="alert"
			aria-labelledby="profile-highlights-error-heading"
			class="flex flex-col items-start gap-4 rounded-xl border border-danger/40 bg-danger-soft/45 p-5 sm:p-6"
		>
			<div class="flex items-start gap-3.5">
				<span
					class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-danger-soft text-danger"
				>
					<AlertTriangle aria-hidden="true" class="h-4.5 w-4.5" />
				</span>
				<div class="flex min-w-0 flex-col gap-1">
					<h2
						id="profile-highlights-error-heading"
						class="font-heading text-base font-semibold text-fg-primary"
					>
						Couldn't load your personal highlights
					</h2>
					<p class="max-w-xl text-sm text-fg-secondary text-pretty">
						{highlightsQuery.error}
					</p>
				</div>
			</div>
			<Button type="button" variant="outline" size="sm" onclick={() => void highlightsQuery.refetch()}>
				<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
				Retry
			</Button>
		</section>
	{/if}

	{#if showPersonalRequestsSection && personalRequests}
		<PersonalRequestsCard
			data={personalRequests}
			range={personalRequestsRange}
			expanded={personalRequestsExpanded}
			refreshing={personalRequestsQuery.refreshing}
			error={personalRequestsQuery.error}
			onRangeChange={(next) => {
				personalRequestsRange = next;
				personalRequestsExpanded = false;
			}}
			onToggleExpanded={() => {
				personalRequestsExpanded = !personalRequestsExpanded;
			}}
			onSelectItem={openWaitingRequestMedia}
			onRetry={() => void personalRequestsQuery.refetch()}
		/>
	{:else if requestsLoading}
		<section
			aria-label="Loading your requests"
			aria-busy="true"
			class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex flex-wrap items-center justify-between gap-3">
				<div class="flex items-center gap-3.5">
					<Skeleton class="h-10 w-10 rounded-lg" />
					<div class="flex flex-col gap-1.5">
						<Skeleton class="h-4 w-32" />
						<Skeleton class="h-3 w-48" />
					</div>
				</div>
				<Skeleton class="h-8 w-36 rounded-lg" />
			</div>
			<div class="grid grid-cols-2 gap-2.5 lg:grid-cols-4">
				<Skeleton class="h-20 w-full rounded-lg" />
				<Skeleton class="h-20 w-full rounded-lg" />
				<Skeleton class="h-20 w-full rounded-lg" />
				<Skeleton class="h-20 w-full rounded-lg" />
			</div>
		</section>
	{:else if showRequestsError && personalRequestsQuery.error}
		<section
			role="alert"
			aria-labelledby="profile-requests-error-heading"
			class="flex flex-col items-start gap-4 rounded-xl border border-danger/40 bg-danger-soft/45 p-5 sm:p-6"
		>
			<div class="flex items-start gap-3.5">
				<span
					class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-danger-soft text-danger"
				>
					<AlertTriangle aria-hidden="true" class="h-4.5 w-4.5" />
				</span>
				<div class="flex min-w-0 flex-col gap-1">
					<h2
						id="profile-requests-error-heading"
						class="font-heading text-base font-semibold text-fg-primary"
					>
						Couldn't load your requests
					</h2>
					<p class="max-w-xl text-sm text-fg-secondary text-pretty">
						{personalRequestsQuery.error}
					</p>
				</div>
			</div>
			<Button
				type="button"
				variant="outline"
				size="sm"
				onclick={() => void personalRequestsQuery.refetch()}
			>
				<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
				Retry
			</Button>
		</section>
	{/if}

	{#if bothHubSectionsFailed && combinedHubError}
		<section
			role="alert"
			aria-labelledby="profile-error-heading"
			class="flex flex-col items-start gap-4 rounded-xl border border-danger/40 bg-danger-soft/45 p-5 sm:p-6"
		>
			<div class="flex items-start gap-3.5">
				<span
					class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-danger-soft text-danger"
				>
					<AlertTriangle aria-hidden="true" class="h-4.5 w-4.5" />
				</span>
				<div class="flex min-w-0 flex-col gap-1">
					<h2 id="profile-error-heading" class="font-heading text-base font-semibold text-fg-primary">
						Couldn't load your personal hub
					</h2>
					<p class="max-w-xl text-sm text-fg-secondary text-pretty">
						{combinedHubError}
					</p>
				</div>
			</div>
			<Button type="button" variant="outline" size="sm" onclick={retryHubQueries}>
				<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
				Retry
			</Button>
		</section>
	{:else if showHubEmptyState}
		{#if authStore.isAdmin && linkedCount === 0 && hasNoConfiguredServers}
			<section
				aria-labelledby="profile-empty-heading"
				class="flex flex-col items-start gap-4 rounded-xl border border-dashed border-border-strong/75 bg-surface p-5 sm:p-6"
			>
				<div class="flex items-start gap-3.5">
					<span
						class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary-soft text-primary-text"
					>
						<Server aria-hidden="true" class="h-4.5 w-4.5" />
					</span>
					<div class="flex min-w-0 flex-col gap-1">
						<h2 id="profile-empty-heading" class="font-heading text-base font-semibold text-fg-primary">
							Connect a media server first
						</h2>
						<p class="max-w-xl text-sm text-fg-secondary text-pretty">
							{#if requestsFeatureEnabled}
								Connect a media server in Admin to sync users and unlock Personal Highlights, Your Requests, and Year in Review (Dec–Jan).
							{:else}
								Connect a media server in Admin to sync users and unlock Personal Highlights and Year in Review (Dec–Jan).
							{/if}
						</p>
					</div>
				</div>

				<div class="flex flex-wrap items-center gap-2.5">
					<a href="/admin#servers" class={buttonVariants({ variant: 'primary', size: 'sm' })}>
						<Server class="h-3.5 w-3.5" aria-hidden="true" />
						Connect Media Server
					</a>
				</div>
			</section>
		{:else if authStore.isAdmin && linkedCount === 0}
			<section
				aria-labelledby="profile-empty-heading"
				class="flex flex-col items-start gap-4 rounded-xl border border-dashed border-border-strong/75 bg-surface p-5 sm:p-6"
			>
				<div class="flex items-start gap-3.5">
					<span
						class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary-soft text-primary-text"
					>
						<Link2 aria-hidden="true" class="h-4.5 w-4.5" />
					</span>
					<div class="flex min-w-0 flex-col gap-1">
						<h2 id="profile-empty-heading" class="font-heading text-base font-semibold text-fg-primary">
							Link your media server profile
						</h2>
						<p class="max-w-xl text-sm text-fg-secondary text-pretty">
							{#if requestsFeatureEnabled}
								Connect your media server profile to unlock Personal Highlights, Your Requests, and Year in Review (Dec–Jan).
							{:else}
								Connect your media server profile to unlock Personal Highlights and Year in Review (Dec–Jan).
							{/if}
						</p>
					</div>
				</div>

				{#if mediaLinksError}
					<div role="alert" class="w-full rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
						{mediaLinksError}
					</div>
				{/if}

				<div class="flex flex-wrap items-center gap-2.5">
					<Button
						type="button"
						variant="primary"
						size="sm"
						disabled={mediaLinksLoading}
						onclick={() => void openManageMediaLinks()}
					>
						<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
						{mediaLinksLoading ? 'Loading…' : 'Manage media links'}
					</Button>
				</div>
			</section>
		{:else if authStore.isUnlinkedUser}
			{@const unlinkedUsername = authStore.principal?.username?.trim() || ''}
			<section
				aria-labelledby="profile-empty-heading"
				class="flex flex-col items-start gap-4 rounded-xl border border-dashed border-border-strong/75 bg-surface p-5 sm:p-6"
			>
				<div class="flex items-start gap-3.5">
					<span
						class={cn(
							'flex h-10 w-10 shrink-0 items-center justify-center rounded-lg',
							canSelfLink
								? 'bg-primary-soft text-primary-text'
								: 'bg-elevated text-fg-secondary'
						)}
					>
						{#if selfLinkLocked}
							<Lock aria-hidden="true" class="h-4.5 w-4.5" />
						{:else}
							<Link2 aria-hidden="true" class="h-4.5 w-4.5" />
						{/if}
					</span>
					<div class="flex min-w-0 flex-col gap-1">
						<h2 id="profile-empty-heading" class="font-heading text-base font-semibold text-balance text-fg-primary">
							{canSelfLink ? 'Link your media server profile' : 'Account not linked yet'}
						</h2>
						{#if selfLinkOptionsLoading}
							<div role="status" aria-busy="true" class="mt-1 flex flex-col gap-1.5">
								<span class="sr-only">Checking available media servers…</span>
								<Skeleton tone="muted" class="h-3.5 w-72 max-w-full" />
								<Skeleton tone="muted" class="h-3.5 w-52 max-w-full" />
							</div>
						{:else}
							<p class="max-w-xl text-sm text-fg-secondary text-pretty">
								{#if canSelfLink}
									{#if requestsFeatureEnabled}
										Verify your media server profile without sharing passwords so your Personal Highlights and Your Requests can appear here. An administrator can still help with other servers or Plex Managed Home profiles.
									{:else}
										Verify your media server profile without sharing passwords so your Personal Highlights can appear here. An administrator can still help with other servers or Plex Managed Home profiles.
									{/if}
								{:else if selfLinkLocked}
									Self-service account linking is locked for your account by an administrator. Ask a server administrator to link your media server profile{#if unlinkedUsername} to <strong class="font-medium text-fg-primary">@{unlinkedUsername}</strong>{/if} so your {requestsFeatureEnabled ? 'Personal Highlights and Your Requests' : 'Personal Highlights'} can appear here.
								{:else if requestsFeatureEnabled}
									{#if unlinkedUsername}
										Ask a server administrator to link your media server profile to <strong class="font-medium text-fg-primary">@{unlinkedUsername}</strong> so your Personal Highlights and Your Requests can appear here.
									{:else}
										Ask a server administrator to link your media server profile so your Personal Highlights and Your Requests can appear here.
									{/if}
								{:else if unlinkedUsername}
									Ask a server administrator to link your media server profile to <strong class="font-medium text-fg-primary">@{unlinkedUsername}</strong> so your Personal Highlights can appear here.
								{:else}
									Ask a server administrator to link your media server profile so your Personal Highlights can appear here.
								{/if}
							</p>
						{/if}
					</div>
				</div>

				{#if selfLinkOptionsLoading}
					<Skeleton rounded="lg" class="h-9 w-40" />
				{:else if selfLinkOptionsQuery.error && !selfLinkOptionsQuery.data}
					<div
						role="alert"
						class="flex flex-wrap items-center gap-2 rounded-lg border border-danger/40 bg-danger-soft px-3.5 py-2 text-xs text-danger"
					>
						<AlertTriangle class="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
						<span class="text-pretty">{selfLinkOptionsQuery.error}</span>
						<Button
							type="button"
							variant="outline"
							size="sm"
							class="min-h-11 sm:min-h-7"
							onclick={() => void selfLinkOptionsQuery.refetch()}
						>
							<RefreshCw class="h-3 w-3" aria-hidden="true" />
							Retry
						</Button>
					</div>
				{:else if canSelfLink}
					<div class="flex flex-wrap items-center gap-2.5">
						<Button
							type="button"
							variant="primary"
							size="sm"
							class="min-h-11 sm:min-h-8"
							onclick={() => (selfLinkModalOpen = true)}
						>
							<Link2 class="h-3.5 w-3.5" aria-hidden="true" />
							Link a media server
						</Button>
					</div>
				{/if}
			</section>
		{:else}
			<section
				aria-labelledby="profile-empty-heading"
				class="flex flex-col items-start gap-4 rounded-xl border border-dashed border-border-strong/75 bg-surface p-5 sm:p-6"
			>
				<div class="flex items-start gap-3.5">
					<span
						class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent-hi"
					>
						<Sparkles aria-hidden="true" class="h-4.5 w-4.5" />
					</span>
					<div class="flex min-w-0 flex-col gap-1">
						<h2 id="profile-empty-heading" class="font-heading text-base font-semibold text-fg-primary">
							Your personal hub is ready
						</h2>
						<p class="max-w-xl text-sm text-fg-secondary text-pretty">
							{#if requestsFeatureEnabled}
								Personal Highlights and Your Requests will appear here as you watch across your servers.
							{:else}
								Personal Highlights will appear here as you watch across your servers.
							{/if}
						</p>
					</div>
				</div>
			</section>
		{/if}
	{/if}

	{#if showExploreSection}
		<section aria-label="Explore your activity" class="grid grid-cols-1 gap-3 sm:grid-cols-2">
			{#if inWrappedSeason}
				<a
					href="/wrapped"
					class="group flex min-w-0 items-center gap-3.5 rounded-xl border border-border bg-surface p-4 shadow-xs transition-[border-color,background-color] duration-150 hover:border-border-strong hover:bg-elevated/40 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:p-5 dark:shadow-none"
				>
					<span
						class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-primary-soft text-primary-text"
					>
						<Sparkles aria-hidden="true" class="h-4.5 w-4.5" />
					</span>
					<div class="flex min-w-0 flex-1 flex-col gap-0.5">
						<span class="font-heading text-sm font-semibold text-fg-primary">
							Year in Review
						</span>
						<span class="text-xs text-fg-secondary text-pretty">
							Explore your {defaultWrappedYear} watch recap across your servers.
						</span>
					</div>
					<ChevronRight
						aria-hidden="true"
						class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none"
					/>
				</a>
			{:else}
				<div
					class="flex min-w-0 items-center gap-3.5 rounded-xl border border-dashed border-border bg-surface p-4 sm:p-5"
				>
					<span
						class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-elevated text-fg-secondary"
					>
						<Sparkles aria-hidden="true" class="h-4.5 w-4.5" />
					</span>
					<div class="flex min-w-0 flex-1 flex-col gap-0.5">
						<span class="font-heading text-sm font-semibold text-fg-primary">
							Year in Review
						</span>
						<span class="text-xs text-fg-secondary text-pretty">
							Year in Review returns December 1
						</span>
					</div>
				</div>
			{/if}

			<a
				href="/history"
				class="group flex min-w-0 items-center gap-3.5 rounded-xl border border-border bg-surface p-4 shadow-xs transition-[border-color,background-color] duration-150 hover:border-border-strong hover:bg-elevated/40 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none sm:p-5 dark:shadow-none"
			>
				<span
					class="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg bg-accent-soft text-accent-hi"
				>
					<History aria-hidden="true" class="h-4.5 w-4.5" />
				</span>
				<div class="flex min-w-0 flex-1 flex-col gap-0.5">
					<span class="font-heading text-sm font-semibold text-fg-primary">
						Playback History
					</span>
					<span class="text-xs text-fg-secondary text-pretty">
						Browse your complete watch history and viewing trends.
					</span>
				</div>
				<ChevronRight
					aria-hidden="true"
					class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 ease-[var(--ease-out-quart)] group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none"
				/>
			</a>
		</section>
	{/if}
</div>

{#if canQuerySelfLinkOptions}
	<SelfLinkMediaServerModal
		bind:open={selfLinkModalOpen}
		options={selfLinkServers}
		onlinked={handleSelfLinked}
	/>
{/if}

{#if authStore.isAdmin && manageAccountSheet.Component}
	{@const ManageAccountSheet = manageAccountSheet.Component}
	<ManageAccountSheet
		bind:open={mediaLinksSheetOpen}
		account={mediaLinksAccount}
		accounts={mediaLinksAccounts}
		mediaUsers={mediaLinksUsers}
		emailLinkingEnabled={mediaLinksEmailLinkingEnabled}
		linksOnly
		onupdated={handleMediaLinksUpdated}
	/>
{:else if authStore.isAdmin && mediaLinksSheetOpen && manageAccountSheet.error}
	<LazyLoadFallback
		variant="floating"
		label="account manager"
		error={manageAccountSheet.error}
		onretry={() => void manageAccountSheet.retry()}
		ondismiss={() => {
			mediaLinksSheetOpen = false;
			manageAccountSheet.reset();
		}}
	/>
{/if}
