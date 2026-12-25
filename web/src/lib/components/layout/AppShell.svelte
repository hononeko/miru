<script lang="ts" module>
	const loadManageSheet = () => import('$components/ui/Sheet.svelte');
	const loadMediaDetailsModal = () => import('$components/miru/MediaDetailsModal.svelte');
	const loadMediaUnavailablePopover = () =>
		import('$components/miru/MediaUnavailablePopover.svelte');
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import { onMount, tick } from 'svelte';
	import { page } from '$app/state';
	import Popover from '$components/ui/Popover.svelte';
	import { api } from '$api/client';
	import type { SystemUpdateStatusResponse } from '$api/types';
	import Radio from '@lucide/svelte/icons/radio';
	import History from '@lucide/svelte/icons/history';
	import Users from '@lucide/svelte/icons/users';
	import Library from '@lucide/svelte/icons/library';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Check from '@lucide/svelte/icons/check';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import PanelLeftClose from '@lucide/svelte/icons/panel-left-close';
	import PanelLeftOpen from '@lucide/svelte/icons/panel-left-open';
	import Sun from '@lucide/svelte/icons/sun';
	import Moon from '@lucide/svelte/icons/moon';
	import LogOut from '@lucide/svelte/icons/log-out';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import MiruLogo from './MiruLogo.svelte';
	import BackToTop from '$components/ui/BackToTop.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerStatusList from '$components/miru/ServerStatusList.svelte';
	import ServerStatusPopover from '$components/miru/ServerStatusPopover.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { themeStore } from '$stores/theme.svelte';
	import { accountLabel } from '$lib/accounts';
	import { getVisibleAdminSections, resolveActiveAdminSection } from '$lib/admin/sections';
	import { filterStreamsByCapabilities } from '$lib/format/streams';
	import { cn } from '$lib/utils';
	import { hasOpenDialog, isEditableElement } from '$lib/actions/searchShortcut';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { describeLiveConnection } from '$lib/liveConnection';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { lockPageScroll } from '$lib/scrollLock';
	import { formatUnsavedSignOutWarning, settingsDirty } from '$lib/settingsDirty.svelte';
	import { getServerStatus } from '$lib/serverStatus';
	import { MOBILE_VIEWPORT_QUERY, TABLET_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { getWrappedSeasonYear, isWrappedSeason } from '$lib/wrappedSeason';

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
	const manageSheetLoader = createLazyComponent(loadManageSheet);
	const mediaDetailsModalLoader = createLazyComponent(loadMediaDetailsModal);
	const mediaUnavailablePopoverLoader = createLazyComponent(loadMediaUnavailablePopover);
	let desktopCollapsed = $state(readDesktopCollapsed());

	$effect(() => {
		if (manageSheetOpen) {
			void manageSheetLoader.load();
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

		const onKeyDown = (event: KeyboardEvent) => {
			if (event.defaultPrevented) return;
			if (event.key === 'Escape' && isTabletOverlay) {
				if (signOutOpen || hasOpenDialog()) return;
				event.preventDefault();
				void closeTabletDrawer({ restoreFocus: true });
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
		return () => {
			window.removeEventListener('keydown', onKeyDown);
		};
	});

	const systemUpdateQuery = createMiruQuery<SystemUpdateStatusResponse | null>(() => ({
		key: authStore.isAdmin ? queryKeys.adminSystemUpdate() : null,
		enabled: authStore.isAdmin,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api.GET('/api/v1/admin/system/update', { signal }).then((res) => res.data ?? null)
	}));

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

	const navItems = $derived.by(() => {
		const visibleStreamCount = filterStreamsByCapabilities(streamsStore.streams, {
			musicEnabled: capabilitiesStore.musicEnabled,
			liveTvEnabled: capabilitiesStore.liveTvEnabled
		}).length;
		const liveBadge = connection.live && visibleStreamCount > 0 ? String(visibleStreamCount) : null;
		const items: Array<{
			href: string;
			label: string;
			icon: typeof Radio;
			badge: string | null;
			updateAvailable?: boolean;
			seasonalYear?: number;
		}> = [
			{ href: '/', label: 'Live', icon: Radio, badge: liveBadge },
			{ href: '/history', label: 'History', icon: History, badge: null }
		];
		if (authStore.isAdmin) {
			items.push({ href: '/users', label: 'Users', icon: Users, badge: null });
		}
		items.push({ href: '/libraries', label: 'Libraries', icon: Library, badge: null });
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
			? navItems.filter((item) => item.href !== '/users' && item.href !== '/admin' && item.href !== '/wrapped')
			: navItems.filter((item) => item.href !== '/wrapped')
	);

	const manageNavItems = [
		{
			href: '/users',
			label: 'Users',
			description: 'Viewers, accounts & roles',
			icon: Users
		},
		{
			href: '/admin',
			label: 'Admin',
			description: 'Servers, keys, guardrails & system',
			icon: ShieldCheck
		}
	] as const;

	const adminSectionShortcuts = $derived(
		getVisibleAdminSections({ seerrIntegrationEnabled: capabilitiesStore.seerrIntegrationEnabled })
	);

	const activeAdminSectionId = $derived.by(() => {
		if (!isActive('/admin', page.url.pathname)) return null;
		const liveHash =
			manageSheetOpen && typeof window !== 'undefined' && window.location.pathname === page.url.pathname
				? window.location.hash
				: '';
		return resolveActiveAdminSection(page.url, {
			seerrIntegrationEnabled: capabilitiesStore.seerrIntegrationEnabled,
			liveHash
		});
	});

	function isActive(href: string, pathname: string): boolean {
		if (href === '/') return pathname === '/';
		return pathname === href || pathname.startsWith(`${href}/`);
	}

	const manageRouteActive = $derived(
		isActive('/users', page.url.pathname) || isActive('/admin', page.url.pathname)
	);
	const profileRouteActive = $derived(isActive('/profile', page.url.pathname));
	const settingsRouteActive = $derived(isActive('/settings', page.url.pathname));
	const wrappedRouteActive = $derived(isActive('/wrapped', page.url.pathname));
	const mobileProfileActive = $derived(profileRouteActive || settingsRouteActive);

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

	const connection = $derived(describeLiveConnection(streamsStore.status));
	const liveUpdatesDisplay = $derived.by(() => {
		if (connection.live && serversStore.allOffline) {
			return {
				label: 'Offline',
				shortLabel: 'Offline',
				tone: 'danger' as const,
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
				tone: 'warning' as const,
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
	const singleServerDisplay = $derived.by(() => {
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
				tone: 'neutral' as const,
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

	const showMobileWrappedLink = $derived(wrappedSeason);

	const collapsedStatus = $derived.by(() => {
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
	class="sr-only z-[60] rounded-lg bg-surface px-4 py-2.5 font-heading text-sm font-semibold text-fg-primary shadow-lg focus:not-sr-only focus:fixed focus:top-3 focus:left-3 focus:px-4 focus:py-2.5 focus:outline-2 focus:outline-offset-2 focus:outline-focus-ring"
>
	Skip to content
</a>
<div class="flex min-h-dvh w-full bg-canvas text-fg-primary">
	<!-- TABLET OVERLAY BACKDROP & LAYOUT SPACER (md: 768px..1023px when expanded) -->
	{#if isTabletOverlay}
		<div
			aria-hidden="true"
			data-testid="sidebar-backdrop"
			onclick={() => void closeTabletDrawer({ restoreFocus: false })}
			class="miru-modal-backdrop animate-fade-in fixed inset-0 z-40 hidden md:block lg:hidden"
		></div>
		<div aria-hidden="true" class="hidden w-[68px] shrink-0 md:block lg:hidden"></div>
	{/if}

	<!-- UNIFIED COLLAPSIBLE SIDEBAR (md+: >=768px) -->
	<aside
		data-testid="app-sidebar"
		data-collapsed={isCollapsed ? 'true' : 'false'}
		data-overlay={isTabletOverlay ? 'true' : 'false'}
		class={cn(
			'hidden md:flex shrink-0 flex-col justify-between overflow-x-hidden border-r bg-surface py-4',
			isTabletOverlay
				? 'animate-drawer-in fixed inset-y-0 left-0 z-50 h-dvh w-60 border-border-strong shadow-xl'
				: cn(
						'sticky top-0 h-dvh border-border transition-[width] duration-[220ms] ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						isCollapsed ? 'w-[68px]' : 'w-60'
					)
		)}
	>
		<!-- Persistent header + divider + nav so icons glide smoothly down/up in lockstep with sidebar width -->
		<div class="flex w-full flex-col gap-3.5 px-3.5">
			<div class="relative flex flex-col">
				<div class="flex h-9 items-center">
					<a
						href="/"
						onclick={handleNavLinkClick}
						aria-label={isCollapsed ? 'Miru Home' : undefined}
						title={isCollapsed ? 'Miru' : undefined}
						class="group flex h-9 min-w-0 items-center gap-2.5 rounded-lg pl-1 whitespace-nowrap"
					>
						<MiruLogo size={30} class="shrink-0" />
						<span
							aria-hidden={isCollapsed ? 'true' : undefined}
							class={cn(
								'font-display text-xl font-bold tracking-wide text-fg-primary transition-opacity ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								isCollapsed ? 'pointer-events-none opacity-0 duration-100' : 'opacity-100 duration-150 delay-75'
							)}
						>
							Miru
						</span>
					</a>
				</div>

				<!-- Animated spacer reserves row 2 beneath the logo when collapsed, gliding divider & nav down/up -->
				<div
					aria-hidden="true"
					data-testid="sidebar-toggle-spacer"
					class={cn(
						'grid transition-[grid-template-rows] duration-[220ms] ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						isCollapsed ? 'grid-rows-[1fr]' : 'grid-rows-[0fr]'
					)}
				>
					<div class="min-h-0 overflow-hidden">
						<div class="h-10"></div>
					</div>
				</div>

				<button
					bind:this={sidebarToggleBtn}
					type="button"
					onclick={handleSidebarToggleClick}
					aria-label={isCollapsed ? 'Expand sidebar' : 'Collapse sidebar'}
					aria-expanded={isCollapsed ? 'false' : 'true'}
					title={isCollapsed ? 'Expand sidebar (Ctrl+B)' : 'Collapse sidebar (Ctrl+B)'}
					data-testid="sidebar-toggle"
					class={cn(
						'absolute top-0.5 inline-flex h-8 w-8 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[translate,right,background-color,color,scale] duration-[220ms] ease-[var(--ease-out-quart)] hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:transition-none motion-reduce:active:scale-100',
						isCollapsed ? 'right-[3.5px] translate-y-[42px]' : 'right-0 translate-y-0'
					)}
				>
					<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
						<span class="miru-icon-swap-layer" data-active={isCollapsed ? 'true' : 'false'}>
							<PanelLeftOpen class="h-4 w-4" />
						</span>
						<span class="miru-icon-swap-layer" data-active={!isCollapsed ? 'true' : 'false'}>
							<PanelLeftClose class="h-4 w-4" />
						</span>
					</span>
				</button>
			</div>

			<div class="h-px w-full bg-border"></div>

			<nav
				aria-label="Primary navigation"
				data-sveltekit-preload-code="viewport"
				class="flex w-full flex-col gap-1"
			>
				{#each navItems as item (item.href)}
					{@const active = isActive(item.href, page.url.pathname)}
					{@const Icon = item.icon}
					{@const collapsedTitle =
						item.updateAvailable && updateTitle
							? updateTitle
							: item.seasonalYear
								? `${item.label} (${item.seasonalYear})`
								: item.badge
									? `${item.label} (${item.badge})`
									: item.label}
					{@const collapsedAriaLabel =
						item.updateAvailable && updateTitle
							? `${item.label} — ${updateTitle}`
							: item.seasonalYear
								? `${item.label} (${item.seasonalYear})`
								: item.badge
									? `${item.label} ${item.badge}`
									: item.label}
					{#if item.href === '/admin'}
						<div class="my-1 h-px w-full bg-border"></div>
					{/if}
					<a
						href={item.href}
						onclick={handleNavLinkClick}
						aria-current={active ? 'page' : undefined}
						aria-label={isCollapsed ? collapsedAriaLabel : undefined}
						title={isCollapsed ? collapsedTitle : item.updateAvailable ? updateTitle : undefined}
						class={cn(
							'group relative flex h-9 w-full items-center rounded-lg pl-3 font-heading text-[13px] transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none motion-reduce:active:scale-100',
							isCollapsed ? 'pr-0 active:scale-95' : 'pr-2.5 active:scale-[0.985]',
							active
								? isCollapsed
									? 'bg-primary-soft text-primary-text ring-1 ring-primary/25'
									: item.seasonalYear
										? 'bg-primary-soft font-semibold text-primary-text'
										: 'bg-primary-soft font-semibold text-fg-primary'
								: isCollapsed && item.seasonalYear
									? 'miru-seasonal-shimmer border border-primary/35 bg-primary-soft/45 text-primary-text hover:bg-primary-soft/80'
									: item.seasonalYear
										? 'font-semibold text-primary-text hover:bg-primary-soft/60'
										: isCollapsed
											? 'text-fg-muted hover:bg-elevated hover:text-fg-primary'
											: 'font-medium text-fg-secondary hover:bg-elevated hover:text-fg-primary'
						)}
					>
						<Icon
							aria-hidden="true"
							class={cn(
								'h-4 w-4 shrink-0 transition-colors duration-150 motion-reduce:transition-none',
								item.seasonalYear && 'miru-seasonal-sparkle',
								active
									? 'text-primary-text'
									: item.seasonalYear
										? 'text-primary-text'
										: 'text-fg-muted group-hover:text-fg-primary'
							)}
						/>
						<span
							aria-hidden={isCollapsed ? 'true' : undefined}
							class={cn(
								'ml-2.5 flex min-w-0 flex-1 items-center justify-between gap-2 overflow-hidden whitespace-nowrap transition-opacity ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								isCollapsed ? 'pointer-events-none opacity-0 duration-100' : 'opacity-100 duration-150 delay-75'
							)}
						>
							<span class={cn('truncate', item.seasonalYear && !active && 'miru-seasonal-text-glint')}>
								{item.label}
							</span>
							{#if !isCollapsed}
								{#if item.badge}
									<span class="shrink-0 rounded-full bg-accent px-2 py-0.5 font-mono text-xs font-semibold text-accent-fg tabular-nums">
										{item.badge}
									</span>
								{:else if item.seasonalYear}
									<span
										data-testid="seasonal-wrapped-year"
										class={cn(
											'inline-flex shrink-0 items-center rounded-full border border-primary/25 px-2 py-0.5 font-mono text-xs font-semibold text-primary-text tabular-nums',
											active
												? 'bg-surface'
												: 'miru-seasonal-shimmer miru-seasonal-shimmer-tail bg-primary-soft'
										)}
									>
										{item.seasonalYear}
									</span>
								{:else if item.updateAvailable}
									<span
										data-testid="admin-update-badge"
										class="shrink-0 rounded-full bg-primary px-2 py-0.5 font-heading text-xs font-semibold text-primary-fg"
									>
										Update
									</span>
								{/if}
							{/if}
						</span>
						{#if isCollapsed}
							{#if item.badge}
								<span
									aria-hidden="true"
									data-testid="collapsed-live-badge"
									class="animate-fade-in absolute -top-1 -right-1 flex h-4.5 min-w-4.5 items-center justify-center rounded-full bg-accent px-1 font-mono text-xs leading-none font-bold text-accent-fg ring-2 ring-surface tabular-nums motion-reduce:animate-none"
								>
									{item.badge}
								</span>
							{:else if item.updateAvailable}
								<span
									aria-hidden="true"
									data-testid="sidebar-admin-update-dot"
									class="animate-fade-in absolute top-1.5 right-1.5 h-2 w-2 rounded-full bg-primary ring-2 ring-surface motion-reduce:animate-none"
								></span>
							{/if}
						{/if}
					</a>
				{/each}
			</nav>
		</div>

		<div
			data-testid="sidebar-footer"
			use:smoothResize={{ duration: 220, enabled: !isTabletOverlay, animateOnWidthChange: true }}
			class="flex w-full flex-col justify-end"
		>
			{#if isCollapsed}
				<div class="animate-panel-in flex flex-col items-center gap-2 px-2 motion-reduce:animate-none">
				<Popover
					bind:open={collapsedStatusOpen}
					side="right"
					align="end"
					sideOffset={10}
					ariaLabel="Server and live connection status"
					testId="collapsed-server-status-popover"
					class="w-64"
				>
					{#snippet trigger({ props })}
						<button
							{...props}
							type="button"
							aria-label={collapsedStatus.ariaLabel}
							title={collapsedStatus.title}
							data-testid="collapsed-server-status-trigger"
							data-degraded={collapsedStatus.degraded ? 'true' : 'false'}
							class={cn(
								'inline-flex h-9 cursor-pointer items-center justify-center gap-1 rounded-lg border transition-[border-color,background-color,color,transform,translate,scale] duration-150 active:scale-95 motion-reduce:transition-none motion-reduce:active:scale-100 data-[state=open]:border-border-strong',
								collapsedStatus.compactCount ? 'min-w-10 px-1.5' : 'w-9',
								collapsedStatus.degraded
									? 'border-danger/40 bg-danger-soft text-danger hover:border-danger/60'
									: 'border-border bg-elevated text-fg-secondary hover:border-border-strong hover:text-fg-primary'
							)}
						>
							<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', collapsedStatus.dotClass)}></span>
							{#if collapsedStatus.compactCount}
								<span aria-hidden="true" class="font-mono text-xs leading-none font-semibold tabular-nums">
									{collapsedStatus.compactCount}
								</span>
							{/if}
						</button>
					{/snippet}
					{#if serversStore.hasMultipleServers}
								<div class="flex flex-col gap-2">
									<p class="font-heading text-xs font-semibold text-fg-muted">
										Media servers
									</p>
									<ServerStatusList servers={serversStore.configuredServers} stale={serversStore.stale} />
									<div
										class="mt-0.5 flex items-center justify-between gap-2 border-t border-border pt-2"
										title={liveUpdatesDisplay.title}
										data-testid="collapsed-live-connection-status"
										data-status={streamsStore.status}
									>
										<span class="flex min-w-0 items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
											<span class={cn('h-2 w-2 shrink-0 rounded-full', liveUpdatesDisplay.dotClass)}></span>
											<span class="truncate">Live updates</span>
										</span>
										<span class={cn('shrink-0 font-heading text-xs font-semibold', liveUpdatesDisplay.textClass)}>
											{liveUpdatesDisplay.label}
										</span>
									</div>
								</div>
							{:else}
								<div
									class="flex flex-col gap-1.5"
									data-testid="collapsed-live-connection-status"
									data-status={streamsStore.status}
									data-server-id={singleServer?.id}
									data-server-status={singleServerStatus?.kind}
								>
									<div class="flex items-center justify-between gap-2">
										<span class="flex min-w-0 items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
											<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', singleServerDisplay.dotClass)}></span>
											<span class="truncate">{singleServerDisplay.name}</span>
										</span>
										<span class={cn('shrink-0 font-heading text-xs font-semibold', singleServerDisplay.textClass)}>
											{singleServerDisplay.label}
										</span>
									</div>
									{#if singleServerDisplay.srDescription}
										<p class="text-xs text-fg-muted">{singleServerDisplay.srDescription}</p>
									{/if}
								</div>
							{/if}
							{#if serverVersion}
								<p class="mt-2 border-t border-border pt-2 text-center font-mono text-xs text-fg-muted tabular-nums">
									Miru v{serverVersion}
								</p>
							{/if}
				</Popover>

				<a
					href="/settings"
					onclick={handleNavLinkClick}
					aria-current={settingsRouteActive ? 'page' : undefined}
					aria-label="Settings"
					title="Settings"
					class={cn(
						'inline-flex h-9 w-9 items-center justify-center rounded-lg transition-[background-color,color,transform,translate,scale] duration-150 active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100',
						settingsRouteActive
							? 'bg-primary-soft text-primary-text'
							: 'text-fg-secondary hover:bg-elevated hover:text-fg-primary'
					)}
				>
					<SlidersHorizontal aria-hidden="true" class="h-4 w-4" />
				</a>

				<button
					type="button"
					onclick={() => void preferencesStore.toggleTheme()}
					aria-label="Toggle color theme"
					title={themeStore.resolved === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
					class="inline-flex h-9 w-9 cursor-pointer items-center justify-center rounded-lg text-fg-secondary transition-[background-color,color,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:transition-none motion-reduce:active:scale-100"
				>
					<span aria-hidden="true" class="miru-theme-icon">
						<span class="miru-theme-icon-layer miru-theme-icon-sun" data-active={themeStore.resolved === 'dark' ? 'true' : 'false'}>
							<Sun class="h-4 w-4" />
						</span>
						<span class="miru-theme-icon-layer miru-theme-icon-moon" data-active={themeStore.resolved !== 'dark' ? 'true' : 'false'}>
							<Moon class="h-4 w-4" />
						</span>
					</span>
				</button>

				<a
					href="/profile"
					aria-current={profileRouteActive ? 'page' : undefined}
					aria-label="Profile"
					title={authStore.principal ? `${principalLabel} — Profile` : 'Profile'}
					class={cn(
						'inline-flex h-9 w-9 items-center justify-center rounded-full ring-2 transition-transform duration-150 ease-[var(--ease-out-quart)] hover:scale-105 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:hover:scale-100',
						profileRouteActive
							? 'bg-primary-soft ring-primary'
							: 'ring-border hover:ring-border-strong'
					)}
				>
					<ProxiedImage
						src={authStore.principal?.avatarUrl}
						alt=""
						fallbackLabel={principalLabel}
						variant="avatar"
						width={36}
						height={36}
						class="h-9 w-9 text-xs"
					/>
				</a>

				{#if authStore.authMode !== 'none' && authStore.authenticated}
					<Popover
						open={signOutOpen}
						onOpenChange={handleSignOutOpenChange}
						side="right"
						align="end"
						sideOffset={10}
						ariaLabelledby={signOutTitleId}
						class="w-60"
					>
						{#snippet trigger({ props })}
							<button
								{...props}
								type="button"
								aria-label="Sign out"
								title="Sign out"
								class="inline-flex h-9 w-9 cursor-pointer items-center justify-center rounded-lg text-fg-secondary transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-danger-soft hover:text-danger active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 data-[state=open]:bg-danger-soft data-[state=open]:text-danger"
							>
								<LogOut aria-hidden="true" class="h-4 w-4" />
							</button>
						{/snippet}
						<SignOutConfirmation
							titleId={signOutTitleId}
							description={signOutDirtyDescription}
							descriptionTone={signOutDirtyDescription ? 'warning' : 'default'}
							oncancel={() => handleSignOutOpenChange(false)}
							onsignedout={() => (signOutOpen = false)}
						/>
					</Popover>
				{/if}
			</div>
		{:else}
			<div class="animate-fade-in flex min-w-[239px] flex-col gap-2.5 px-3.5 motion-reduce:animate-none">
				{#if serversStore.hasMultipleServers}
					<div class="flex flex-col rounded-lg border border-border bg-canvas" data-testid="sidebar-server-status">
						<div class="flex flex-col gap-2.5 px-3 py-2.5">
							<p class="whitespace-nowrap font-heading text-xs font-semibold text-fg-muted">
								Media servers
							</p>
							<ServerStatusList servers={serversStore.configuredServers} stale={serversStore.stale} />
						</div>
						<div
							class="flex items-center justify-between gap-2 whitespace-nowrap border-t border-border px-3 py-2"
							title={liveUpdatesDisplay.title}
							data-testid="live-connection-status"
							data-status={streamsStore.status}
						>
							<span class="flex min-w-0 items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
								<span class={cn('h-2 w-2 shrink-0 rounded-full', liveUpdatesDisplay.dotClass)}></span>
								<span class="truncate">Live updates</span>
							</span>
							<span class={cn('shrink-0 font-heading text-xs font-semibold', liveUpdatesDisplay.textClass)}>
								{liveUpdatesDisplay.label}
							</span>
						</div>
					</div>
				{:else}
					<div
						class="flex items-center justify-between gap-2 whitespace-nowrap rounded-lg border border-border bg-canvas px-3 py-2"
						title={singleServerDisplay.title}
						data-testid="live-connection-status"
						data-status={streamsStore.status}
						data-server-id={singleServer?.id}
						data-server-status={singleServerStatus?.kind}
					>
						<span class="flex min-w-0 items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
							<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', singleServerDisplay.dotClass)}></span>
							<span class="truncate">
								{singleServerDisplay.name}
							</span>
						</span>
						<span class={cn('shrink-0 font-heading text-xs font-semibold', singleServerDisplay.textClass)}>
							{singleServerDisplay.label}
							{#if singleServerDisplay.srDescription}
								<span class="sr-only">: {singleServerDisplay.srDescription}</span>
							{/if}
						</span>
					</div>
				{/if}

				<div class="rounded-lg border border-border bg-canvas">
					<a
						href="/profile"
						onclick={handleNavLinkClick}
						aria-current={profileRouteActive ? 'page' : undefined}
						title={authStore.principal ? `${principalLabel} — Profile` : 'Profile'}
						class={cn(
							'group flex min-w-0 items-center gap-2.5 rounded-t-[7px] px-3 py-2.5 text-left transition-colors duration-150 motion-reduce:transition-none focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring',
							profileRouteActive
								? 'bg-primary-soft text-fg-primary'
								: 'hover:bg-elevated active:bg-elevated/80'
						)}
					>
						<!-- The visible name and role start the link's name (WCAG 2.5.3); the avatar repeats the name -->
						<ProxiedImage
							src={authStore.principal?.avatarUrl}
							alt=""
							fallbackLabel={principalLabel}
							variant="avatar"
							width={32}
							height={32}
							class={cn(
								'h-8 w-8 shrink-0 text-xs ring-1 transition-shadow duration-150 motion-reduce:transition-none',
								profileRouteActive ? 'ring-primary' : 'ring-border group-hover:ring-border-strong'
							)}
						/>
						<div class="min-w-0 flex-1">
							<p class="truncate font-heading text-[13px] leading-tight font-semibold text-fg-primary">
								{principalLabel}
							</p>
							<p
								class={cn(
									'mt-0.5 text-xs leading-tight',
									profileRouteActive ? 'font-medium text-primary-text' : 'text-fg-muted'
								)}
							>
								{authStore.principal?.role === 'ADMIN' ? 'Admin' : 'User'}
							</p>
						</div>
						<ChevronRight
							aria-hidden="true"
							class={cn(
								'h-3.5 w-3.5 shrink-0 transition-[transform,translate,scale,color] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
								profileRouteActive
									? 'text-primary-text'
									: 'text-fg-muted group-hover:translate-x-0.5 group-hover:text-fg-primary'
							)}
						/>
						<span class="sr-only">Profile</span>
					</a>
					<div class="flex items-center gap-1 border-t border-border p-1">
						<a
							href="/settings"
							onclick={handleNavLinkClick}
							aria-current={settingsRouteActive ? 'page' : undefined}
							title="Settings"
							class={cn(
								'inline-flex h-8 min-w-0 flex-1 items-center gap-2 rounded-md px-2.5 font-heading text-xs font-medium transition-[background-color,color,transform,translate,scale] duration-150 active:scale-[0.98] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100',
								settingsRouteActive
									? 'bg-primary-soft font-semibold text-primary-text'
									: 'text-fg-secondary hover:bg-elevated hover:text-fg-primary'
							)}
						>
							<SlidersHorizontal aria-hidden="true" class="h-3.5 w-3.5 shrink-0" />
							<span class="truncate">Settings</span>
						</a>
						<button
							type="button"
							onclick={() => void preferencesStore.toggleTheme()}
							aria-label="Toggle color theme"
							title={themeStore.resolved === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
							class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-[background-color,color,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-95 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
						>
							<span aria-hidden="true" class="miru-theme-icon">
								<span class="miru-theme-icon-layer miru-theme-icon-sun" data-active={themeStore.resolved === 'dark' ? 'true' : 'false'}>
									<Sun class="h-4 w-4" />
								</span>
								<span class="miru-theme-icon-layer miru-theme-icon-moon" data-active={themeStore.resolved !== 'dark' ? 'true' : 'false'}>
									<Moon class="h-4 w-4" />
								</span>
							</span>
						</button>
						{#if authStore.authMode !== 'none' && authStore.authenticated}
							<Popover
								open={signOutOpen}
								onOpenChange={handleSignOutOpenChange}
								side="top"
								align="end"
								ariaLabelledby={signOutTitleId}
								class="w-60"
							>
								{#snippet trigger({ props })}
									<button
										{...props}
										type="button"
										aria-label="Sign out"
										title="Sign out"
										class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-[background-color,color,transform,translate,scale] duration-150 hover:bg-danger-soft hover:text-danger active:scale-95 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 data-[state=open]:bg-danger-soft data-[state=open]:text-danger"
									>
										<LogOut aria-hidden="true" class="h-4 w-4" />
									</button>
								{/snippet}
								<SignOutConfirmation
									titleId={signOutTitleId}
									description={signOutDirtyDescription}
									descriptionTone={signOutDirtyDescription ? 'warning' : 'default'}
									oncancel={() => handleSignOutOpenChange(false)}
									onsignedout={() => (signOutOpen = false)}
								/>
							</Popover>
						{/if}
					</div>
				</div>
				{#if serverVersion}
					<p class="whitespace-nowrap px-1 text-center font-mono text-xs text-fg-muted tabular-nums">
						Miru v{serverVersion}
					</p>
				{/if}
			</div>
			{/if}
		</div>
	</aside>

	<!-- MAIN CONTENT COLUMN (Mobile Top Bar + Page Body + Mobile M3 Bottom Nav) -->
	<div class="flex min-w-0 flex-1 flex-col">
		<!-- COMPACT MOBILE PWA TOP APP BAR (<768px) -->
		<header
			class="sticky top-0 z-30 flex h-14 items-center justify-between gap-2 border-b border-border bg-surface px-3 sm:px-4 md:hidden"
		>
			<div class="flex min-w-0 items-center gap-2">
				<a href="/" class="group flex shrink-0 items-center gap-1.5">
					<MiruLogo size={24} />
					<span class="font-display text-lg font-bold tracking-wide text-fg-primary">Miru</span>
				</a>
				{#if serversStore.hasMultipleServers}
					<StatusBadge
						tone={liveUpdatesDisplay.tone}
						pulse={liveUpdatesDisplay.pulse}
						title={liveUpdatesDisplay.title}
						class="shrink-0"
					>
						{liveUpdatesDisplay.shortLabel}
					</StatusBadge>
				{:else}
					<StatusBadge
						tone={singleServerDisplay.tone}
						pulse={singleServerDisplay.pulse}
						title={singleServerDisplay.title}
						class="shrink-0"
					>
						{singleServerDisplay.mobileLabel}
					</StatusBadge>
				{/if}
			</div>
			{#if showMobileWrappedLink || serversStore.hasMultipleServers}
				<div class="flex shrink-0 items-center gap-1.5 sm:gap-2">
					{#if showMobileWrappedLink}
						<a
							href="/wrapped"
							aria-current={wrappedRouteActive ? 'page' : undefined}
							aria-label={`${wrappedSeasonYear} Review — Year in Review`}
							title={`${wrappedSeasonYear} Year in Review`}
							data-testid="mobile-header-wrapped-link"
							class={cn(
								'inline-flex min-h-11 shrink-0 items-center gap-1.5 rounded-full px-2.5 text-xs font-semibold transition-[background-color,border-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-95 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 sm:px-3 [-webkit-tap-highlight-color:transparent]',
								wrappedRouteActive
									? 'border border-primary/60 bg-primary-soft text-primary-text ring-1 ring-primary/25'
									: 'miru-seasonal-shimmer border border-primary/35 bg-primary-soft/45 text-primary-text hover:bg-primary-soft/80'
							)}
						>
							<Sparkles
								aria-hidden="true"
								class={cn('h-3.5 w-3.5 shrink-0', !wrappedRouteActive && 'miru-seasonal-sparkle')}
							/>
							<span class="whitespace-nowrap">
								<span class="font-mono tabular-nums">{wrappedSeasonYear}</span>
								<span class="font-heading">Review</span>
							</span>
						</a>
					{/if}
					{#if serversStore.hasMultipleServers}
						<ServerStatusPopover servers={serversStore.configuredServers} stale={serversStore.stale} />
					{/if}
				</div>
			{/if}
		</header>

		<main
			id="main-content"
			tabindex="-1"
			class="mx-auto w-full max-w-[1440px] flex-1 scroll-mt-20 px-4 py-5 pb-24 outline-none md:scroll-mt-0 md:px-6 md:py-6 md:pb-8 lg:px-8 lg:py-7"
		>
			{@render children?.()}
		</main>

		<BackToTop />

		<!-- COMPACT MOBILE PWA M3 BOTTOM NAVIGATION BAR (<768px, >=48px tap targets) -->
		<nav
			aria-label="Mobile navigation"
			data-sveltekit-preload-code="viewport"
			class="fixed inset-x-0 bottom-0 z-40 flex items-center justify-around gap-0.5 border-t border-border bg-surface px-1.5 pt-1.5 shadow-[0_-1px_3px_rgb(0_0_0/0.04)] dark:shadow-none md:hidden safe-pb"
		>
			{#each mobileNavItems as item (item.href)}
				{@const active = isActive(item.href, page.url.pathname)}
				{@const Icon = item.icon}
				<a
					href={item.href}
					aria-current={active ? 'page' : undefined}
					class="group flex min-h-[48px] min-w-0 flex-1 flex-col items-center justify-center gap-0.5 rounded-xl px-1 py-1 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring [-webkit-tap-highlight-color:transparent]"
				>
					<span
						class={cn(
							'relative flex h-8 w-12 items-center justify-center rounded-full transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-active:scale-95 sm:w-14 motion-reduce:transition-none motion-reduce:group-active:scale-100',
							active
								? 'bg-primary-soft text-primary-text'
								: 'text-fg-muted group-hover:bg-elevated group-hover:text-fg-primary'
						)}
					>
						<Icon aria-hidden="true" class="h-[18px] w-[18px]" />
						{#if item.badge}
							<span
								class="absolute -top-0.5 right-0.5 flex h-4.5 min-w-4.5 items-center justify-center rounded-full bg-accent px-1 font-mono text-xs leading-none font-bold text-accent-fg ring-2 ring-surface tabular-nums sm:right-1"
							>
								{item.badge}
							</span>
						{/if}
					</span>
					<span
						class={cn(
							'max-w-full truncate text-center font-heading text-xs leading-tight transition-colors duration-150 motion-reduce:transition-none',
							active ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted group-hover:text-fg-primary'
						)}
					>
						{item.label}
					</span>
				</a>
			{/each}
			{#if authStore.isAdmin}
				{@const manageActive = manageRouteActive || manageSheetOpen}
				<button
					type="button"
					onclick={() => (manageSheetOpen = true)}
					aria-haspopup="dialog"
					aria-expanded={manageSheetOpen}
					title={updateTitle}
					data-testid="mobile-manage-trigger"
					data-active={manageActive ? 'true' : 'false'}
					class="group flex min-h-[48px] min-w-0 flex-1 cursor-pointer flex-col items-center justify-center gap-0.5 rounded-xl px-1 py-1 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring [-webkit-tap-highlight-color:transparent]"
				>
					<span
						class={cn(
							'relative flex h-8 w-12 items-center justify-center rounded-full transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-active:scale-95 sm:w-14 motion-reduce:transition-none motion-reduce:group-active:scale-100',
							manageActive
								? 'bg-primary-soft text-primary-text'
								: 'text-fg-muted group-hover:bg-elevated group-hover:text-fg-primary'
						)}
					>
						<ShieldCheck aria-hidden="true" class="h-[18px] w-[18px]" />
						{#if updateAvailable}
							<span
								aria-hidden="true"
								data-testid="mobile-manage-update-dot"
								class="absolute top-1 right-2.5 h-2 w-2 rounded-full bg-primary ring-2 ring-surface sm:right-3.5"
							></span>
						{/if}
					</span>
					<span
						class={cn(
							'max-w-full truncate text-center font-heading text-xs leading-tight transition-colors duration-150 motion-reduce:transition-none',
							manageActive ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted group-hover:text-fg-primary'
						)}
					>
						Manage
					</span>
					{#if updateAvailable && updateTitle}
						<span class="sr-only">{updateTitle}</span>
					{/if}
				</button>
			{/if}
			<a
				href="/profile"
				aria-current={profileRouteActive ? 'page' : settingsRouteActive ? 'true' : undefined}
				title={authStore.principal ? principalLabel : 'Profile'}
				data-testid="mobile-profile-link"
				data-active={mobileProfileActive ? 'true' : 'false'}
				class="group flex min-h-[48px] min-w-0 flex-1 flex-col items-center justify-center gap-0.5 rounded-xl px-1 py-1 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring [-webkit-tap-highlight-color:transparent]"
			>
				<span
					class={cn(
						'relative flex h-8 w-12 items-center justify-center rounded-full transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] group-active:scale-95 sm:w-14 motion-reduce:transition-none motion-reduce:group-active:scale-100',
						mobileProfileActive
							? 'bg-primary-soft text-primary-text'
							: 'text-fg-muted group-hover:bg-elevated group-hover:text-fg-primary'
					)}
				>
					<ProxiedImage
						src={authStore.principal?.avatarUrl}
						alt=""
						fallbackLabel={principalLabel}
						variant="avatar"
						width={22}
						height={22}
						class={cn(
							'h-[22px] w-[22px] text-xs leading-none transition-colors duration-150 motion-reduce:transition-none',
							mobileProfileActive
								? 'border-primary/70 bg-primary-soft text-primary-text ring-1 ring-primary/35'
								: 'border-border-strong bg-elevated text-fg-secondary'
						)}
					/>
				</span>
				<span
					class={cn(
						'max-w-full truncate text-center font-heading text-xs leading-tight transition-colors duration-150 motion-reduce:transition-none',
						mobileProfileActive ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted group-hover:text-fg-primary'
					)}
				>
					Profile
				</span>
			</a>
		</nav>
	</div>
</div>

{#if authStore.isAdmin && manageSheetLoader.Component}
	{@const ManageSheet = manageSheetLoader.Component}
	<ManageSheet
		open={manageSheetOpen}
		onOpenChange={(open) => (manageSheetOpen = open)}
		title="Manage"
		description="People, access, and server settings"
	>
		<nav aria-label="Manage navigation" data-sveltekit-preload-code="viewport" class="flex flex-col gap-4">
			<div class="flex flex-col gap-1 rounded-xl bg-elevated/70 p-1">
				{#each manageNavItems as item}
					{@const active = isActive(item.href, page.url.pathname)}
					{@const Icon = item.icon}
					{@const showUpdate = item.href === '/admin' && updateAvailable}
					{@const rowDescription =
						showUpdate && availableUpdateVersion
							? `Miru v${availableUpdateVersion} available · ${item.description}`
							: item.description}
					<a
						href={item.href}
						aria-current={active ? 'page' : undefined}
						title={showUpdate ? updateTitle : undefined}
						onclick={() => (manageSheetOpen = false)}
						class={cn(
							'group flex min-h-[56px] items-center justify-between gap-3 rounded-lg px-3 py-2.5 transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
							active
								? 'bg-primary-soft text-fg-primary'
								: 'text-fg-primary hover:bg-surface/80'
						)}
					>
						<span class="flex min-w-0 items-center gap-3">
							<span
								class={cn(
									'flex h-9 w-9 shrink-0 items-center justify-center rounded-lg transition-colors duration-150 motion-reduce:transition-none',
									active ? 'bg-primary/15 text-primary-text' : 'bg-surface text-fg-secondary group-hover:text-fg-primary'
								)}
							>
								<Icon aria-hidden="true" class="h-[18px] w-[18px]" />
							</span>
							<span class="flex min-w-0 flex-col gap-0.5">
								<span class="font-heading text-sm font-semibold text-fg-primary">
									{item.label}
								</span>
								<span class={cn('truncate text-xs', showUpdate ? 'font-medium text-primary-text' : 'text-fg-secondary')}>
									{rowDescription}
								</span>
							</span>
						</span>
						<span class="flex shrink-0 items-center gap-2">
							{#if showUpdate}
								<span
									data-testid="manage-sheet-admin-update-badge"
									class="rounded-full bg-primary px-2 py-0.5 font-heading text-xs font-semibold text-primary-fg"
								>
									Update
								</span>
							{/if}
							{#if active}
								<Check aria-hidden="true" class="h-4 w-4 shrink-0 text-primary-text" />
							{:else}
								<ChevronRight aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 group-hover:translate-x-0.5 motion-reduce:transition-none" />
							{/if}
						</span>
					</a>
				{/each}
			</div>

			<div class="flex flex-col gap-2">
				<p class="px-1 font-heading text-xs font-semibold text-fg-muted">
					Admin sections
				</p>
				<div class="grid grid-cols-2 gap-1.5" data-testid="manage-sheet-admin-shortcuts">
					{#each adminSectionShortcuts as section}
						{@const SectionIcon = section.icon}
						{@const sectionActive = activeAdminSectionId === section.id}
						<a
							href={section.href}
							aria-current={sectionActive ? 'location' : undefined}
							onclick={() => (manageSheetOpen = false)}
							class={cn(
								'flex min-h-[44px] items-center gap-2.5 rounded-lg px-3 py-2 font-heading text-xs font-semibold transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.98] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
								sectionActive
									? 'bg-primary-soft text-primary-text'
									: 'bg-elevated/70 text-fg-secondary hover:bg-elevated hover:text-fg-primary'
							)}
						>
							<SectionIcon
								aria-hidden="true"
								class={cn('h-4 w-4 shrink-0', sectionActive ? 'text-primary-text' : 'text-fg-muted')}
							/>
							<span class="truncate">{section.label}</span>
						</a>
					{/each}
				</div>
			</div>

			{#if serverVersion || (updateAvailable && availableUpdateVersion)}
				<div
					data-testid="manage-sheet-footer"
					class="flex items-center justify-between gap-2 border-t border-border pt-3 text-xs"
				>
					{#if serverVersion}
						<span class="font-mono text-fg-muted tabular-nums">
							Miru v{serverVersion}
						</span>
					{:else}
						<span></span>
					{/if}
					{#if updateAvailable && availableUpdateVersion}
						<a
							href="/admin#servers"
							onclick={() => (manageSheetOpen = false)}
							class="font-heading font-semibold text-primary-text hover:underline"
						>
							v{availableUpdateVersion} available
						</a>
					{/if}
				</div>
			{/if}
		</nav>
	</ManageSheet>
{:else if authStore.isAdmin && manageSheetOpen && manageSheetLoader.error}
	<LazyLoadFallback
		variant="floating"
		label="navigation menu"
		error={manageSheetLoader.error}
		onretry={() => void manageSheetLoader.retry()}
		ondismiss={() => {
			manageSheetOpen = false;
			manageSheetLoader.reset();
		}}
	/>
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

<style>
	@keyframes -global-miru-seasonal-sparkle {
		0%,
		6%,
		28%,
		100% {
			opacity: 1;
			transform: scale(1) rotate(0deg);
			filter: brightness(1);
		}
		14% {
			opacity: 1;
			transform: scale(1.14) rotate(10deg);
			filter: brightness(1.28);
		}
		21% {
			opacity: 0.85;
			transform: scale(0.96) rotate(-4deg);
			filter: brightness(1.05);
		}
	}

	@keyframes -global-miru-seasonal-sparkle-hover {
		0%,
		100% {
			opacity: 1;
			transform: scale(1) rotate(0deg);
			filter: brightness(1);
		}
		45% {
			opacity: 1;
			transform: scale(1.16) rotate(12deg);
			filter: brightness(1.32);
		}
	}

	@keyframes miru-seasonal-shimmer {
		0% {
			transform: translateX(-140%);
			opacity: 0;
		}
		4% {
			opacity: 1;
		}
		22% {
			opacity: 1;
		}
		26%,
		100% {
			transform: translateX(140%);
			opacity: 0;
		}
	}

	@keyframes miru-seasonal-shimmer-hover {
		0% {
			transform: translateX(-140%);
			opacity: 0;
		}
		15% {
			opacity: 1;
		}
		85% {
			opacity: 1;
		}
		100% {
			transform: translateX(140%);
			opacity: 0;
		}
	}

	@keyframes miru-seasonal-text-glint {
		0% {
			background-position: 100% 0;
		}
		22%,
		100% {
			background-position: 0% 0;
		}
	}

	@keyframes miru-seasonal-text-glint-hover {
		0% {
			background-position: 100% 0;
		}
		100% {
			background-position: 0% 0;
		}
	}

	a :global(.miru-seasonal-sparkle) {
		transform-box: fill-box;
		transform-origin: center;
		animation: miru-seasonal-sparkle 4.8s ease-in-out 0.6s infinite;
	}

	a.group:hover :global(.miru-seasonal-sparkle) {
		animation: miru-seasonal-sparkle-hover 600ms var(--ease-out-quart) 1;
	}

	.miru-seasonal-shimmer {
		position: relative;
		overflow: hidden;
	}

	.miru-seasonal-shimmer::after {
		content: '';
		position: absolute;
		inset: 0;
		pointer-events: none;
		background: linear-gradient(
			110deg,
			transparent 18%,
			var(--seasonal-shimmer-glow) 38%,
			var(--seasonal-shimmer-glint) 50%,
			var(--seasonal-shimmer-glow) 62%,
			transparent 82%
		);
		transform: translateX(-140%);
		opacity: 0;
		will-change: transform, opacity;
		animation: miru-seasonal-shimmer 4.8s ease-in-out 0.6s infinite;
	}

	.miru-seasonal-shimmer:hover::after,
	.group:hover .miru-seasonal-shimmer::after {
		animation: miru-seasonal-shimmer-hover 750ms var(--ease-out-quart) 1;
	}

	.miru-seasonal-shimmer-tail::after {
		animation-delay: 0.92s;
	}

	.group:hover .miru-seasonal-shimmer-tail::after {
		animation: miru-seasonal-shimmer-hover 650ms var(--ease-out-quart) 180ms 1;
	}

	.miru-seasonal-text-glint {
		background-image: linear-gradient(
			110deg,
			var(--primary-text) 0%,
			var(--primary-text) 40%,
			var(--seasonal-text-glint) 50%,
			var(--primary-text) 60%,
			var(--primary-text) 100%
		);
		background-size: 260% 100%;
		background-position: 100% 0;
		background-clip: text;
		-webkit-background-clip: text;
		-webkit-text-fill-color: transparent;
		animation: miru-seasonal-text-glint 4.8s ease-in-out 0.72s infinite;
	}

	.group:hover .miru-seasonal-text-glint {
		animation: miru-seasonal-text-glint-hover 700ms var(--ease-out-quart) 1;
	}

	:global(:root[data-motion='reduced']) .miru-seasonal-shimmer::after {
		animation: none !important;
		display: none !important;
	}

	:global(:root[data-motion='reduced']) a :global(.miru-seasonal-sparkle) {
		animation: none !important;
	}

	:global(:root[data-motion='reduced']) .miru-seasonal-text-glint {
		animation: none !important;
		background-image: none !important;
		-webkit-text-fill-color: currentColor !important;
	}

	@media (prefers-reduced-motion: reduce) {
		:global(:root:not([data-motion='full'])) .miru-seasonal-shimmer::after {
			animation: none !important;
			display: none !important;
		}

		:global(:root:not([data-motion='full'])) a :global(.miru-seasonal-sparkle) {
			animation: none !important;
		}

		:global(:root:not([data-motion='full'])) .miru-seasonal-text-glint {
			animation: none !important;
			background-image: none !important;
			-webkit-text-fill-color: currentColor !important;
		}
	}
</style>
