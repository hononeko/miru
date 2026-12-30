<script lang="ts" module>
	const loadMediaDetailsModal = () => import('$components/miru/MediaDetailsModal.svelte');
	const loadMediaUnavailablePopover = () =>
		import('$components/miru/MediaUnavailablePopover.svelte');
	const loadMobileManageSheet = () => import('./MobileManageSheet.svelte');
</script>

<script lang="ts">
	import './seasonalNav.css';
	import type { Snippet } from 'svelte';
	import { onMount, tick } from 'svelte';
	import { page } from '$app/state';
	import { api } from '$api/client';
	import type {
		MediaRequestSummaryResponse,
		ReportedIssueSummaryResponse,
		SystemUpdateStatusResponse
	} from '$api/types';
	import Flag from '@lucide/svelte/icons/flag';
	import History from '@lucide/svelte/icons/history';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Library from '@lucide/svelte/icons/library';
	import Radio from '@lucide/svelte/icons/radio';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Users from '@lucide/svelte/icons/users';
	import BackToTop from '$components/ui/BackToTop.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Toaster from '$components/ui/Toaster.svelte';
	import { accountLabel } from '$lib/accounts';
	import { hasOpenDialog, isEditableElement } from '$lib/actions/searchShortcut';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { describeLiveConnection } from '$lib/liveConnection';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { lockPageScroll } from '$lib/scrollLock';
	import { getServerStatus } from '$lib/serverStatus';
	import { formatUnsavedSignOutWarning, settingsDirty } from '$lib/settingsDirty.svelte';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, TABLET_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { getWrappedSeasonYear, isWrappedSeason } from '$lib/wrappedSeason';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import DesktopSidebar from './DesktopSidebar.svelte';
	import KeyboardShortcutsModal from './KeyboardShortcutsModal.svelte';
	import MobileNavBar from './MobileNavBar.svelte';
	import {
		isNavRouteActive,
		type AppShellNavItem,
		type CollapsedStatusDisplay,
		type LiveUpdatesDisplay,
		type SingleServerDisplay
	} from './navTypes';

	type Props = {
		children?: Snippet;
	};

	let { children }: Props = $props();

	const signOutTitleId = 'sidebar-sign-out-title';
	const signOutDirtyDescription = $derived(formatUnsavedSignOutWarning(settingsDirty.sections));
	const SIDEBAR_COLLAPSED_STORAGE_KEY = 'miru-sidebar-collapsed';

	function readDesktopCollapsed(): boolean {
		if (typeof window === 'undefined') return false;
		try {
			return window.localStorage.getItem(SIDEBAR_COLLAPSED_STORAGE_KEY) === 'true';
		} catch {
			return false;
		}
	}

	function writeDesktopCollapsed(collapsed: boolean): void {
		if (typeof document !== 'undefined') {
			if (collapsed) {
				document.documentElement.dataset.sidebarCollapsed = 'true';
			} else {
				delete document.documentElement.dataset.sidebarCollapsed;
			}
		}
		if (typeof window === 'undefined') return;
		try {
			window.localStorage.setItem(SIDEBAR_COLLAPSED_STORAGE_KEY, collapsed ? 'true' : 'false');
		} catch {
			// Ignore storage quota or private-mode failures
		}
	}

	let serverVersion = $state<string | null>(null);
	let signOutOpen = $state(false);
	let collapsedStatusOpen = $state(false);
	let manageSheetOpen = $state(false);
	let manageSheetMounted = $state(false);
	let shortcutsOpen = $state(false);
	const mediaDetailsModalLoader = createLazyComponent(loadMediaDetailsModal);
	const mediaUnavailablePopoverLoader = createLazyComponent(loadMediaUnavailablePopover);
	const mobileManageSheetLoader = createLazyComponent(loadMobileManageSheet);
	let desktopCollapsed = $state(readDesktopCollapsed());

	$effect(() => {
		if (typeof document === 'undefined') return;
		if (desktopCollapsed) {
			document.documentElement.dataset.sidebarCollapsed = 'true';
		} else {
			delete document.documentElement.dataset.sidebarCollapsed;
		}
	});

	$effect(() => {
		if (authStore.isAdmin && (manageSheetMounted || manageSheetOpen)) {
			void mobileManageSheetLoader.load();
		}
	});

	$effect(() => {
		if (mediaDetailsModal.isOpen || mediaDetailsModal.loading) {
			void mediaDetailsModalLoader.load();
		}
	});

	$effect(() => {
		if (mediaDetailsModal.unavailable !== null) {
			void mediaUnavailablePopoverLoader.load();
		}
	});

	let tabletExpanded = $state(false);
	let sidebarToggleBtn = $state<HTMLButtonElement | null>(null);
	const isMobileViewport = useMediaQuery(MOBILE_VIEWPORT_QUERY);
	const isTabletViewport = useMediaQuery(TABLET_VIEWPORT_QUERY);
	const isTablet = $derived(isTabletViewport.current);
	const isTabletOverlay = $derived(isTablet && tabletExpanded);
	const isCollapsed = $derived(isTablet ? !tabletExpanded : desktopCollapsed);

	async function openTabletDrawer() {
		tabletExpanded = true;
		await tick();
		sidebarToggleBtn?.focus();
	}

	async function closeTabletDrawer(options: { restoreFocus?: boolean } = {}) {
		tabletExpanded = false;
		if (options.restoreFocus) {
			await tick();
			sidebarToggleBtn?.focus();
		}
	}

	async function toggleDesktopSidebar(options: { preserveToggleFocus?: boolean } = {}) {
		const next = !desktopCollapsed;
		desktopCollapsed = next;
		writeDesktopCollapsed(next);
		if (options.preserveToggleFocus) {
			await tick();
			sidebarToggleBtn?.focus();
		}
	}

	function handleSidebarToggleClick() {
		if (isTablet) {
			if (tabletExpanded) {
				void closeTabletDrawer({ restoreFocus: true });
			} else {
				void openTabletDrawer();
			}
		} else {
			void toggleDesktopSidebar({ preserveToggleFocus: true });
		}
	}

	onMount(() => {
		if (typeof window === 'undefined') return;
		if (authStore.serverVersion) {
			serverVersion = authStore.serverVersion;
		} else {
			void api
				.GET('/healthz')
				.then((res) => {
					if (res.data?.version) {
						serverVersion = res.data.version;
					}
				})
				.catch(() => {});
		}

		const onOpenShortcuts = () => {
			shortcutsOpen = true;
		};

		const onKeyDown = (event: KeyboardEvent) => {
			if (event.defaultPrevented) return;
			if (event.key === 'Escape' && isTabletOverlay) {
				if (signOutOpen || hasOpenDialog()) return;
				event.preventDefault();
				void closeTabletDrawer({ restoreFocus: true });
				return;
			}
			if (
				!event.ctrlKey &&
				!event.metaKey &&
				!event.altKey &&
				event.key === '?'
			) {
				if (
					isEditableElement(event.target) ||
					isEditableElement(document.activeElement)
				) {
					return;
				}
				if (!shortcutsOpen && hasOpenDialog()) return;
				event.preventDefault();
				shortcutsOpen = !shortcutsOpen;
				return;
			}
			if (
				(event.ctrlKey || event.metaKey) &&
				!event.altKey &&
				!event.shiftKey &&
				event.key.toLowerCase() === 'b'
			) {
				if (isMobileViewport.current) return;
				if (
					isEditableElement(event.target) ||
					isEditableElement(document.activeElement) ||
					hasOpenDialog()
				) {
					return;
				}
				event.preventDefault();
				if (isTablet) {
					if (tabletExpanded) {
						void closeTabletDrawer({ restoreFocus: true });
					} else {
						void openTabletDrawer();
					}
				} else {
					void toggleDesktopSidebar();
				}
			}
		};

		window.addEventListener('keydown', onKeyDown);
		window.addEventListener('miru:open-shortcuts', onOpenShortcuts);
		return () => {
			window.removeEventListener('keydown', onKeyDown);
			window.removeEventListener('miru:open-shortcuts', onOpenShortcuts);
		};
	});

	const systemUpdateQuery = createMiruQuery<SystemUpdateStatusResponse | null>(() => ({
		key: authStore.isAdmin ? queryKeys.adminSystemUpdate() : null,
		enabled: authStore.isAdmin,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api.GET('/api/v1/admin/system/update', { signal }).then((res) => res.data ?? null)
	}));

	const requestsSummaryQuery = createMiruQuery<MediaRequestSummaryResponse | null>(() => ({
		key:
			authStore.isAdmin && capabilitiesStore.mediaRequestsEnabled
				? queryKeys.adminRequestsSummary()
				: null,
		enabled: authStore.isAdmin && capabilitiesStore.mediaRequestsEnabled,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/requests/summary', { signal })
				.then((res) => res.data ?? null)
				.catch(() => null)
	}));

	const hasRequestSources = $derived(
		capabilitiesStore.mediaRequestsEnabled && requestsSummaryQuery.data?.hasSources === true
	);
	const pendingRequestsBadge = $derived(
		hasRequestSources && requestsSummaryQuery.data && requestsSummaryQuery.data.needsApproval > 0
			? String(requestsSummaryQuery.data.needsApproval)
			: null
	);

	const issuesSummaryQuery = createMiruQuery<ReportedIssueSummaryResponse | null>(() => ({
		key:
			authStore.isAdmin && capabilitiesStore.reportedIssuesEnabled
				? queryKeys.adminIssuesSummary()
				: null,
		enabled: authStore.isAdmin && capabilitiesStore.reportedIssuesEnabled,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/issues/summary', { signal })
				.then((res) => res.data ?? null)
				.catch(() => null)
	}));

	const hasIssueSources = $derived(
		capabilitiesStore.reportedIssuesEnabled && issuesSummaryQuery.data?.hasSources === true
	);
	const openIssuesBadge = $derived(
		hasIssueSources && issuesSummaryQuery.data && issuesSummaryQuery.data.openCount > 0
			? String(issuesSummaryQuery.data.openCount)
			: null
	);

	const updateAvailable = $derived(Boolean(systemUpdateQuery.data?.updateAvailable));
	const availableUpdateVersion = $derived(
		systemUpdateQuery.data?.updateAvailable
			? (systemUpdateQuery.data.latestRelease?.version ?? null)
			: null
	);

	const updateTitle = $derived(
		updateAvailable
			? availableUpdateVersion
				? `Update available: v${availableUpdateVersion}`
				: 'Update available'
			: undefined
	);

	const wrappedSeason = $derived(isWrappedSeason(new Date(), preferencesStore.prefs.timeZone));
	const wrappedSeasonYear = $derived(getWrappedSeasonYear(new Date(), preferencesStore.prefs.timeZone));
	const connection = $derived(describeLiveConnection(streamsStore.status));

	const navItems = $derived.by((): AppShellNavItem[] => {
		const visibleStreamCount = streamsStore.visibleCount;
		const liveBadge = connection.live && visibleStreamCount > 0 ? String(visibleStreamCount) : null;
		const items: AppShellNavItem[] = [
			{ href: '/', label: 'Live', icon: Radio, badge: liveBadge },
			{ href: '/history', label: 'History', icon: History, badge: null }
		];
		if (authStore.isAdmin) {
			items.push({ href: '/users', label: 'Users', icon: Users, badge: null });
		}
		items.push({ href: '/libraries', label: 'Libraries', icon: Library, badge: null });
		if (authStore.isAdmin && hasRequestSources) {
			items.push({
				href: '/requests',
				label: 'Requests',
				icon: Inbox,
				badge: pendingRequestsBadge,
				badgeLabel: pendingRequestsBadge ? 'awaiting approval' : undefined
			});
		}
		if (authStore.isAdmin && hasIssueSources) {
			items.push({
				href: '/issues',
				label: 'Issues',
				icon: Flag,
				badge: openIssuesBadge,
				badgeLabel: openIssuesBadge ? 'open issues' : undefined,
				badgeTone: 'quiet'
			});
		}
		if (wrappedSeason) {
			items.push({
				href: '/wrapped',
				label: 'Year in Review',
				icon: Sparkles,
				badge: null,
				seasonalYear: wrappedSeasonYear
			});
		}
		if (authStore.isAdmin) {
			items.push({ href: '/admin', label: 'Admin', icon: ShieldCheck, badge: null, updateAvailable });
		}
		return items;
	});

	const mobileNavItems = $derived(
		authStore.isAdmin
			? navItems.filter(
					(item) =>
						item.href !== '/users' &&
						item.href !== '/admin' &&
						item.href !== '/requests' &&
						item.href !== '/issues' &&
						item.href !== '/wrapped'
				)
			: navItems.filter((item) => item.href !== '/wrapped')
	);

	const manageRouteActive = $derived(
		isNavRouteActive('/users', page.url.pathname) ||
			isNavRouteActive('/requests', page.url.pathname) ||
			isNavRouteActive('/issues', page.url.pathname) ||
			isNavRouteActive('/admin', page.url.pathname)
	);
	const profileRouteActive = $derived(isNavRouteActive('/profile', page.url.pathname));
	const settingsRouteActive = $derived(isNavRouteActive('/settings', page.url.pathname));
	const wrappedRouteActive = $derived(isNavRouteActive('/wrapped', page.url.pathname));
	const mobileProfileActive = $derived(profileRouteActive || settingsRouteActive || wrappedRouteActive);

	let lastPathname = page.url.pathname;
	$effect(() => {
		const nextPathname = page.url.pathname;
		if (nextPathname !== lastPathname) {
			lastPathname = nextPathname;
			manageSheetOpen = false;
			tabletExpanded = false;
			collapsedStatusOpen = false;
		}
	});

	let wasMobileViewport = isMobileViewport.current;
	$effect(() => {
		const mobileNow = isMobileViewport.current;
		if (wasMobileViewport && !mobileNow && manageSheetOpen) {
			manageSheetOpen = false;
		}
		wasMobileViewport = mobileNow;
	});

	$effect(() => {
		if (!isTablet && tabletExpanded) {
			tabletExpanded = false;
		}
	});

	$effect(() => {
		if (typeof document === 'undefined') return;
		if (desktopCollapsed) {
			document.documentElement.dataset.sidebarCollapsed = 'true';
		} else {
			delete document.documentElement.dataset.sidebarCollapsed;
		}
	});

	$effect(() => {
		if (!isTabletOverlay) return;
		return lockPageScroll();
	});

	$effect(() => {
		if (isCollapsed) {
			if (!authStore.loggingOut && signOutOpen) {
				signOutOpen = false;
			}
		} else if (collapsedStatusOpen) {
			collapsedStatusOpen = false;
		}
	});

	$effect(() => {
		if (!authStore.isAdmin && manageSheetOpen) {
			manageSheetOpen = false;
		}
	});

	const liveUpdatesDisplay = $derived.by((): LiveUpdatesDisplay => {
		if (connection.live && serversStore.allOffline) {
			return {
				label: 'Offline',
				shortLabel: 'Offline',
				tone: 'danger',
				dotClass: 'bg-danger',
				textClass: 'text-danger',
				pulse: false,
				title: 'Connected to Miru, but all configured media servers are offline'
			};
		}
		if (connection.live && serversStore.hasPartialOutage) {
			const offlineNames = serversStore.configuredServers
				.filter((server) => !server.reachable)
				.map((server) => serversStore.disambiguatedNamesById.get(server.id) ?? server.name);
			const verb = offlineNames.length === 1 ? 'is' : 'are';
			return {
				label: 'Degraded',
				shortLabel: 'Degraded',
				tone: 'warning',
				dotClass: 'bg-warning',
				textClass: 'text-warning',
				pulse: false,
				title: `Connected to Miru, but ${offlineNames.join(', ')} ${verb} offline`
			};
		}
		return {
			label: connection.label,
			shortLabel: connection.label,
			tone: connection.tone,
			dotClass: connection.dotClass,
			textClass: 'text-fg-secondary',
			pulse: connection.live,
			title: "Miru's live connection to this browser"
		};
	});

	const telemetryTargetLabel = $derived(streamsStore.serverName ?? 'Live updates');
	const singleServer = $derived(
		serversStore.configuredServers.length === 1 ? serversStore.configuredServers[0] : null
	);
	const singleServerStatus = $derived(
		singleServer ? getServerStatus(singleServer, { stale: serversStore.stale }) : null
	);
	const singleServerDisplay = $derived.by((): SingleServerDisplay => {
		if (singleServer && singleServerStatus && connection.live) {
			return {
				name: singleServer.name || telemetryTargetLabel,
				label: singleServerStatus.label,
				dotClass: cn(
					singleServerStatus.dotClass,
					singleServerStatus.kind === 'reconnecting' && 'animate-pulse motion-reduce:animate-none'
				),
				textClass: singleServerStatus.textClass,
				title: `${singleServer.name}: ${singleServerStatus.description}`,
				srDescription: singleServerStatus.description,
				tone: singleServerStatus.tone,
				pulse: singleServerStatus.kind === 'live',
				mobileLabel: singleServerStatus.label
			};
		}
		if (connection.live && serversStore.loaded && serversStore.configuredServers.length === 0) {
			return {
				name: 'Media servers',
				label: 'No servers',
				dotClass: 'bg-fg-muted',
				textClass: 'text-fg-secondary',
				title: 'No media servers configured yet',
				srDescription: null,
				tone: 'neutral',
				pulse: false,
				mobileLabel: 'No servers'
			};
		}
		const name = singleServer?.name || telemetryTargetLabel;
		return {
			name,
			label: connection.label,
			dotClass: connection.dotClass,
			textClass: 'text-fg-secondary',
			title: singleServer
				? `${singleServer.name}: Miru live updates (${connection.label})`
				: "Miru's live connection to this browser",
			srDescription: null,
			tone: connection.tone,
			pulse: connection.live,
			mobileLabel: connection.label
		};
	});

	const collapsedStatus = $derived.by((): CollapsedStatusDisplay => {
		if (serversStore.hasMultipleServers) {
			const statuses = serversStore.configuredServers.map((server) => ({
				server,
				status: getServerStatus(server, { stale: serversStore.stale })
			}));
			const allUnknown =
				serversStore.stale ||
				(statuses.length > 0 && statuses.every(({ status }) => status.kind === 'unknown'));
			const upCount = statuses.filter(
				({ status }) => status.kind !== 'offline' && status.kind !== 'unknown'
			).length;
			const degraded =
				(!allUnknown && upCount < statuses.length) ||
				streamsStore.status === 'offline' ||
				serversStore.allOffline;
			const reconnecting =
				!degraded &&
				(statuses.some(({ status }) => status.kind === 'reconnecting') ||
					streamsStore.status === 'reconnecting' ||
					streamsStore.status === 'connecting');
			const compactCount = allUnknown ? `?/${statuses.length}` : `${upCount}/${statuses.length}`;
			const ariaLabel = allUnknown
				? `${compactCount} server status unknown. Live updates: ${liveUpdatesDisplay.label}`
				: `${compactCount} servers up. Live updates: ${liveUpdatesDisplay.label}. ${statuses
						.map(({ server, status }) => `${server.name} ${status.label}`)
						.join(', ')}`;
			return {
				compactCount,
				degraded,
				dotClass: degraded
					? 'bg-danger'
					: reconnecting
						? 'bg-warning animate-pulse motion-reduce:animate-none'
						: allUnknown
							? 'bg-fg-muted'
							: liveUpdatesDisplay.dotClass,
				ariaLabel,
				title: `Media servers (${compactCount}) · Live updates: ${liveUpdatesDisplay.label}`
			};
		}

		const degraded = singleServerDisplay.tone === 'danger';
		return {
			compactCount: null,
			degraded,
			dotClass: singleServerDisplay.dotClass,
			ariaLabel: singleServerDisplay.srDescription
				? `${singleServerDisplay.name}: ${singleServerDisplay.label}. ${singleServerDisplay.srDescription}`
				: `${singleServerDisplay.name}: ${singleServerDisplay.label}`,
			title: singleServerDisplay.title
		};
	});

	const principalLabel = $derived(authStore.principal ? accountLabel(authStore.principal) : 'Guest');

	function handleSignOutOpenChange(open: boolean) {
		if (!authStore.loggingOut) signOutOpen = open;
	}

	function handleNavLinkClick() {
		if (isTabletOverlay) {
			void closeTabletDrawer({ restoreFocus: false });
		}
	}
</script>

<!-- First focusable element: keyboard users skip the navigation and status controls (WCAG 2.4.1) -->
<a
	href="#main-content"
	class="sr-only z-[60] rounded-lg bg-surface font-heading text-sm font-semibold text-fg-primary shadow-lg focus:not-sr-only focus:fixed focus:top-3 focus:left-3 focus:px-4 focus:py-2.5 focus:outline-2 focus:outline-offset-2 focus:outline-focus-ring"
>
	Skip to content
</a>

<div class="flex min-h-dvh w-full bg-canvas text-fg-primary">
	<DesktopSidebar
		pathname={page.url.pathname}
		{navItems}
		{isCollapsed}
		{isTabletOverlay}
		bind:collapsedStatusOpen
		{signOutOpen}
		{signOutTitleId}
		{signOutDirtyDescription}
		{updateTitle}
		{serverVersion}
		{principalLabel}
		{profileRouteActive}
		{settingsRouteActive}
		{liveUpdatesDisplay}
		singleServerId={singleServer?.id}
		singleServerStatusKind={singleServerStatus?.kind}
		{singleServerDisplay}
		{collapsedStatus}
		bind:sidebarToggleBtn
		onSidebarToggleClick={handleSidebarToggleClick}
		onCloseTabletBackdrop={() => void closeTabletDrawer({ restoreFocus: false })}
		onNavLinkClick={handleNavLinkClick}
		onSignOutOpenChange={handleSignOutOpenChange}
		onSignedOut={() => (signOutOpen = false)}
		onOpenShortcuts={() => (shortcutsOpen = true)}
	/>

	<MobileNavBar
		pathname={page.url.pathname}
		{mobileNavItems}
		{liveUpdatesDisplay}
		{singleServerDisplay}
		{manageRouteActive}
		{manageSheetOpen}
		{pendingRequestsBadge}
		{openIssuesBadge}
		{updateAvailable}
		{updateTitle}
		{profileRouteActive}
		{mobileProfileActive}
		{principalLabel}
		onOpenManageSheet={() => {
			manageSheetMounted = true;
			manageSheetOpen = true;
		}}
	>
		<main
			id="main-content"
			tabindex="-1"
			class="mx-auto w-full max-w-[1440px] flex-1 scroll-mt-20 px-4 pt-5 pb-24 outline-none md:scroll-mt-0 md:px-6 md:pt-6 md:pb-20 lg:px-8 lg:pt-7 lg:pb-20"
		>
			{@render children?.()}
		</main>
		<BackToTop />
	</MobileNavBar>
</div>

{#if authStore.isAdmin && (manageSheetMounted || manageSheetOpen)}
	{#if mobileManageSheetLoader.Component}
		{@const MobileManageSheet = mobileManageSheetLoader.Component}
		<MobileManageSheet
			open={manageSheetOpen}
			url={page.url}
			{serverVersion}
			{updateAvailable}
			{availableUpdateVersion}
			{updateTitle}
			showRequestsLink={hasRequestSources}
			{pendingRequestsBadge}
			showIssuesLink={hasIssueSources}
			{openIssuesBadge}
			showWrappedLink={wrappedSeason}
			{wrappedSeasonYear}
			onOpenChange={(next) => (manageSheetOpen = next)}
		/>
	{:else if manageSheetOpen && mobileManageSheetLoader.error}
		<LazyLoadFallback
			variant="floating"
			label="manage menu"
			error={mobileManageSheetLoader.error}
			onretry={() => void mobileManageSheetLoader.retry()}
			ondismiss={() => {
				manageSheetOpen = false;
				mobileManageSheetLoader.reset();
			}}
		/>
	{/if}
{/if}

{#if mediaDetailsModalLoader.Component}
	{@const MediaDetailsModal = mediaDetailsModalLoader.Component}
	<MediaDetailsModal />
{:else if (mediaDetailsModal.isOpen || mediaDetailsModal.loading) && mediaDetailsModalLoader.error}
	<LazyLoadFallback
		variant="floating"
		label="media details"
		error={mediaDetailsModalLoader.error}
		onretry={() => void mediaDetailsModalLoader.retry()}
		ondismiss={() => {
			mediaDetailsModal.close();
			mediaDetailsModalLoader.reset();
		}}
	/>
{/if}

{#if mediaUnavailablePopoverLoader.Component}
	{@const MediaUnavailablePopover = mediaUnavailablePopoverLoader.Component}
	<MediaUnavailablePopover />
{:else if mediaDetailsModal.unavailable !== null && mediaUnavailablePopoverLoader.error}
	<LazyLoadFallback
		variant="floating"
		label="media status"
		error={mediaUnavailablePopoverLoader.error}
		onretry={() => void mediaUnavailablePopoverLoader.retry()}
		ondismiss={() => {
			mediaDetailsModal.dismissUnavailable();
			mediaUnavailablePopoverLoader.reset();
		}}
	/>
{/if}

<KeyboardShortcutsModal
	bind:open={shortcutsOpen}
	onOpenChange={(next) => (shortcutsOpen = next)}
/>

<Toaster />
