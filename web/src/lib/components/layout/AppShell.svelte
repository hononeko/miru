<script lang="ts">
	import type { Snippet } from 'svelte';
	import { onMount } from 'svelte';
	import { page } from '$app/state';
	import { Popover } from 'bits-ui';
	import { api } from '$api/client';
	import Radio from '@lucide/svelte/icons/radio';
	import History from '@lucide/svelte/icons/history';
	import Users from '@lucide/svelte/icons/users';
	import Library from '@lucide/svelte/icons/library';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Check from '@lucide/svelte/icons/check';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Sun from '@lucide/svelte/icons/sun';
	import Moon from '@lucide/svelte/icons/moon';
	import LogOut from '@lucide/svelte/icons/log-out';
	import MiruLogo from './MiruLogo.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerStatusList from '$components/miru/ServerStatusList.svelte';
	import ServerStatusPopover from '$components/miru/ServerStatusPopover.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import UserPreferencesModal from '$components/miru/UserPreferencesModal.svelte';
	import MediaDetailsModal from '$components/miru/MediaDetailsModal.svelte';
	import MediaUnavailablePopover from '$components/miru/MediaUnavailablePopover.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { themeStore } from '$stores/theme.svelte';
	import { cn } from '$lib/utils';
	import { describeLiveConnection } from '$lib/liveConnection';
	import { getServerStatus } from '$lib/serverStatus';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';

	type Props = {
		children?: Snippet;
	};

	let { children }: Props = $props();

	const signOutTitleId = 'sidebar-sign-out-title';

	let serverVersion = $state<string | null>(null);
	let updateAvailable = $state(false);
	let availableUpdateVersion = $state<string | null>(null);
	let signOutOpen = $state(false);
	let manageSheetOpen = $state(false);
	const isMobileViewport = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	onMount(() => {
		if (typeof window === 'undefined') return;
		void api
			.GET('/healthz')
			.then((res) => {
				if (res.data?.version) {
					serverVersion = res.data.version;
				}
			})
			.catch(() => {});
	});

	$effect(() => {
		if (typeof window === 'undefined' || !authStore.isAdmin) {
			updateAvailable = false;
			availableUpdateVersion = null;
			return;
		}
		let cancelled = false;
		void api
			.GET('/api/v1/admin/system/update')
			.then((res) => {
				if (cancelled || !res.data) return;
				updateAvailable = Boolean(res.data.updateAvailable);
				availableUpdateVersion = res.data.updateAvailable ? (res.data.latestRelease?.version ?? null) : null;
			})
			.catch(() => {});
		return () => {
			cancelled = true;
		};
	});

	const updateTitle = $derived(
		updateAvailable
			? availableUpdateVersion
				? `Update available: v${availableUpdateVersion}`
				: 'Update available'
			: undefined
	);

	const navItems = $derived.by(() => {
		const liveBadge = connection.live && streamsStore.totalCount > 0 ? String(streamsStore.totalCount) : null;
		const items: Array<{
			href: string;
			label: string;
			icon: typeof Radio;
			badge: string | null;
			updateAvailable?: boolean;
		}> = [
			{ href: '/', label: 'Live', icon: Radio, badge: liveBadge },
			{ href: '/history', label: 'History', icon: History, badge: null }
		];
		if (authStore.isAdmin) {
			items.push({ href: '/users', label: 'Users', icon: Users, badge: null });
		}
		items.push({ href: '/libraries', label: 'Libraries', icon: Library, badge: null });
		items.push({ href: '/wrapped', label: 'Year in Review', icon: Sparkles, badge: null });
		if (authStore.isAdmin) {
			items.push({ href: '/admin', label: 'Admin', icon: ShieldCheck, badge: null, updateAvailable });
		}
		return items;
	});

	const mobileNavItems = $derived(
		authStore.isAdmin
			? navItems.filter((item) => item.href !== '/users' && item.href !== '/admin' && item.href !== '/wrapped')
			: navItems
	);

	const manageNavItems = [
		{
			href: '/users',
			label: 'Users',
			description: 'Media rosters, aliases & watch stats',
			icon: Users
		},
		{
			href: '/admin',
			label: 'Admin',
			description: 'Servers, accounts & system settings',
			icon: ShieldCheck
		}
	] as const;

	function isActive(href: string, pathname: string): boolean {
		if (href === '/') return pathname === '/';
		return pathname === href || pathname.startsWith(`${href}/`);
	}

	const manageRouteActive = $derived(
		isActive('/users', page.url.pathname) || isActive('/admin', page.url.pathname)
	);

	let lastPathname = page.url.pathname;
	$effect(() => {
		const nextPathname = page.url.pathname;
		if (nextPathname !== lastPathname) {
			lastPathname = nextPathname;
			manageSheetOpen = false;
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
		if (!authStore.isAdmin && manageSheetOpen) {
			manageSheetOpen = false;
		}
	});

	const connection = $derived(describeLiveConnection(streamsStore.status));
	const connectionShortLabel = $derived(
		connection.live && streamsStore.totalCount > 0 ? `${connection.label} · ${streamsStore.totalCount}` : connection.label
	);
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
		return {
			label: connection.label,
			shortLabel: connectionShortLabel,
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
			const isReachableActive =
				singleServerStatus.kind === 'live' || singleServerStatus.kind === 'polling';
			const mobileLabel =
				isReachableActive && streamsStore.totalCount > 0
					? `${singleServerStatus.label} · ${streamsStore.totalCount}`
					: singleServerStatus.label;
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
				mobileLabel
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
			mobileLabel: connectionShortLabel
		};
	});
	const principalLabel = $derived(authStore.principal?.displayName || authStore.principal?.username || 'Guest');

	function handleSignOutOpenChange(open: boolean) {
		if (!authStore.loggingOut) signOutOpen = open;
	}
</script>

<!-- First focusable element: keyboard users skip the navigation and status controls (WCAG 2.4.1) -->
<a
	href="#main-content"
	class="sr-only z-[60] rounded-lg bg-surface px-4 py-2.5 font-heading text-sm font-semibold text-fg-primary shadow-lg focus:not-sr-only focus:fixed focus:top-3 focus:left-3 focus:outline-2 focus:outline-offset-2 focus:outline-focus-ring"
>
	Skip to content
</a>
<div class="flex min-h-dvh w-full bg-canvas text-fg-primary">
	<!-- EXPANDED DESKTOP SIDEBAR (lg: >=1024px) -->
	<aside
		class="hidden lg:flex lg:w-60 lg:shrink-0 lg:flex-col lg:justify-between border-r border-border bg-surface p-4 sticky top-0 h-dvh"
	>
		<div class="flex flex-col gap-4">
			<div class="flex items-center justify-between px-1">
				<a href="/" class="group flex items-center gap-2.5">
					<MiruLogo size={30} />
					<span class="font-display text-xl font-bold tracking-wide text-fg-primary">Miru</span>
				</a>
			</div>

			<div class="h-px bg-border"></div>

			<nav aria-label="Primary navigation" data-sveltekit-preload-code="viewport" class="flex flex-col gap-1">
				{#each navItems as item}
					{@const active = isActive(item.href, page.url.pathname)}
					{@const Icon = item.icon}
					{#if item.href === '/admin'}
						<div class="my-1.5 h-px bg-border"></div>
					{/if}
					<a
						href={item.href}
						aria-current={active ? 'page' : undefined}
						title={item.updateAvailable ? updateTitle : undefined}
						class={cn(
							'group flex items-center justify-between rounded-lg px-3 py-2 font-heading text-[13px] transition-[background-color,color,transform] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.985] motion-reduce:active:scale-100',
							active
								? 'bg-primary-soft font-semibold text-fg-primary'
								: 'font-medium text-fg-secondary hover:bg-elevated hover:text-fg-primary'
						)}
					>
						<span class="flex items-center gap-2.5">
							<Icon
								class={cn(
									'h-4 w-4 transition-colors duration-150',
									active ? 'text-primary-text' : 'text-fg-muted group-hover:text-fg-primary'
								)}
							/>
							{item.label}
						</span>
						{#if item.badge}
							<span class="rounded-full bg-cyan px-2 py-0.5 font-mono text-xs font-semibold text-cyan-fg tabular-nums">
								{item.badge}
							</span>
						{:else if item.updateAvailable}
							<span
								data-testid="admin-update-badge"
								class="rounded-full bg-primary px-2 py-0.5 font-heading text-xs font-semibold text-primary-fg"
							>
								Update
							</span>
						{/if}
					</a>
				{/each}
			</nav>
		</div>

		<div class="flex flex-col gap-2.5">
			{#if serversStore.hasMultipleServers}
				<div class="flex flex-col rounded-lg border border-border bg-canvas" data-testid="sidebar-server-status">
					<div class="flex flex-col gap-2 px-3 pt-2 pb-2.5">
						<p class="font-heading text-xs font-semibold text-fg-muted">
							Media servers
						</p>
						<ServerStatusList servers={serversStore.configuredServers} stale={serversStore.stale} />
					</div>
					<div
						class="flex items-center justify-between gap-2 border-t border-border px-3 py-2"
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
					class="flex items-center justify-between gap-2 rounded-lg border border-border bg-canvas px-3 py-2"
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

			<div class="flex items-center justify-between gap-1 rounded-lg border border-border bg-elevated px-2 py-1.5">
				<button
					type="button"
					onclick={() => preferencesStore.openModal()}
					class="flex min-w-0 flex-1 cursor-pointer items-center gap-2 rounded-md px-1 py-0.5 text-left transition-colors hover:bg-surface"
				>
					<!-- The visible name and role start the button's name (WCAG 2.5.3); the avatar repeats the name -->
					<ProxiedImage
						src={authStore.principal?.avatarUrl}
						alt=""
						fallbackLabel={principalLabel}
						variant="avatar"
						class="h-7 w-7 text-xs"
					/>
					<div class="min-w-0">
						<p class="truncate font-heading text-xs font-semibold text-fg-primary">
							{principalLabel}
						</p>
						<p class="text-xs text-fg-muted">
							{authStore.principal?.role === 'ADMIN' ? 'Admin' : 'User'}
						</p>
					</div>
					<span class="sr-only">Open user preferences</span>
				</button>
				<div class="flex shrink-0 items-center gap-1">
					<button
						type="button"
						onclick={() => void preferencesStore.toggleTheme()}
						aria-label="Toggle color theme"
						class="inline-flex h-7 w-7 items-center justify-center rounded-md text-fg-secondary transition-[background-color,color,transform] duration-150 hover:bg-surface hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 cursor-pointer"
					>
						{#key themeStore.resolved}
							{#if themeStore.resolved === 'dark'}
								<Sun class="animate-icon-pop h-3.5 w-3.5" />
							{:else}
								<Moon class="animate-icon-pop h-3.5 w-3.5" />
							{/if}
						{/key}
					</button>
					{#if authStore.authMode !== 'none' && authStore.authenticated}
						<Popover.Root bind:open={() => signOutOpen, handleSignOutOpenChange}>
							<Popover.Trigger
								type="button"
								aria-label="Sign out"
								class="inline-flex h-7 w-7 items-center justify-center rounded-md text-fg-secondary transition-[background-color,color,transform] duration-150 hover:bg-danger-soft hover:text-danger active:scale-90 motion-reduce:active:scale-100 cursor-pointer data-[state=open]:bg-danger-soft data-[state=open]:text-danger"
							>
								<LogOut class="h-3.5 w-3.5" />
							</Popover.Trigger>
							<Popover.Portal>
								<Popover.Content
									side="top"
									align="end"
									sideOffset={8}
									collisionPadding={12}
									aria-labelledby={signOutTitleId}
									class="miru-popover z-50 w-60 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
								>
									<Popover.Arrow class="text-border-strong" width={10} height={5} />
									<SignOutConfirmation
										titleId={signOutTitleId}
										oncancel={() => handleSignOutOpenChange(false)}
										onsignedout={() => (signOutOpen = false)}
									/>
								</Popover.Content>
							</Popover.Portal>
						</Popover.Root>
					{/if}
				</div>
			</div>
			{#if serverVersion}
				<p class="px-1 text-center font-mono text-xs text-fg-muted tabular-nums">
					Miru v{serverVersion}
				</p>
			{/if}
		</div>
	</aside>

	<!-- MEDIUM TABLET NAVIGATION RAIL (md: 768px..1023px) -->
	<aside
		class="hidden md:flex lg:hidden w-20 shrink-0 flex-col items-center justify-between border-r border-border bg-surface py-4 px-2 sticky top-0 h-dvh"
	>
		<div class="flex w-full flex-col items-center gap-4">
			<a href="/" aria-label="Miru Home" class="group">
				<MiruLogo size={32} />
			</a>
			<div class="h-px w-10 bg-border"></div>
			<nav aria-label="Tablet navigation" data-sveltekit-preload-code="viewport" class="flex w-full flex-col items-center gap-2">
				{#each navItems as item}
					{@const active = isActive(item.href, page.url.pathname)}
					{@const Icon = item.icon}
					<a
						href={item.href}
						aria-current={active ? 'page' : undefined}
						title={item.updateAvailable ? updateTitle : undefined}
						class="group flex w-full flex-col items-center gap-1 py-0.5"
					>
						<span
							class={cn(
								'relative flex h-8 w-14 items-center justify-center rounded-full transition-[background-color,color,transform] duration-200 ease-[var(--ease-out-quart)] group-active:scale-95 motion-reduce:group-active:scale-100',
								active ? 'bg-primary-soft text-primary-text' : 'text-fg-muted hover:bg-elevated hover:text-fg-primary'
							)}
						>
							<Icon class="h-4 w-4" />
							{#if item.updateAvailable}
								<span
									aria-hidden="true"
									data-testid="tablet-admin-update-dot"
									class="absolute top-1 right-2.5 h-2 w-2 rounded-full bg-primary ring-2 ring-surface"
								></span>
							{/if}
						</span>
						<span
							class={cn(
								'text-center font-heading text-xs leading-tight',
								active ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted'
							)}
						>
							{item.label}
						</span>
						{#if item.updateAvailable && updateTitle}
							<span class="sr-only">{updateTitle}</span>
						{/if}
					</a>
				{/each}
			</nav>
		</div>

		<div class="flex flex-col items-center gap-2">
			<button
				type="button"
				onclick={() => void preferencesStore.toggleTheme()}
				aria-label="Toggle color theme"
				class="inline-flex h-10 w-10 items-center justify-center rounded-full text-fg-secondary transition-[background-color,color,transform] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 cursor-pointer"
			>
				{#key themeStore.resolved}
					{#if themeStore.resolved === 'dark'}
						<Sun class="animate-icon-pop h-4 w-4" />
					{:else}
						<Moon class="animate-icon-pop h-4 w-4" />
					{/if}
				{/key}
			</button>
			<button
				type="button"
				onclick={() => preferencesStore.openModal()}
				aria-label="Open user preferences"
				title={authStore.principal ? principalLabel : 'User preferences'}
				class="inline-flex cursor-pointer items-center justify-center rounded-full ring-2 ring-border transition-transform duration-150 ease-[var(--ease-out-quart)] hover:scale-105 hover:ring-border-strong focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:hover:scale-100"
			>
				<ProxiedImage
					src={authStore.principal?.avatarUrl}
					alt={principalLabel}
					fallbackLabel={principalLabel}
					variant="avatar"
					class="h-9 w-9 text-xs"
				/>
			</button>
		</div>
	</aside>

	<!-- MAIN CONTENT COLUMN (Mobile Top Bar + Page Body + Mobile M3 Bottom Nav) -->
	<div class="flex min-w-0 flex-1 flex-col">
		<!-- COMPACT MOBILE PWA TOP APP BAR (<768px) -->
		<header
			class="sticky top-0 z-30 flex h-14 items-center justify-between gap-2 border-b border-border bg-surface/95 px-3 backdrop-blur-md sm:px-4 md:hidden"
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
			{#if serversStore.hasMultipleServers}
				<div class="flex shrink-0 items-center gap-1.5 sm:gap-2">
					<ServerStatusPopover servers={serversStore.configuredServers} stale={serversStore.stale} />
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

		<!-- COMPACT MOBILE PWA M3 BOTTOM NAVIGATION BAR (<768px, >=48px tap targets) -->
		<nav
			aria-label="Mobile navigation"
			data-sveltekit-preload-code="viewport"
			class="fixed inset-x-0 bottom-0 z-40 flex items-center justify-around border-t border-border bg-surface/95 px-1 pt-2 backdrop-blur-md md:hidden safe-pb"
		>
			{#each mobileNavItems as item}
				{@const active = isActive(item.href, page.url.pathname)}
				{@const Icon = item.icon}
				<a
					href={item.href}
					aria-current={active ? 'page' : undefined}
					class="group flex min-h-[48px] min-w-0 flex-1 flex-col items-center justify-center gap-1 [-webkit-tap-highlight-color:transparent]"
				>
					<span
						class={cn(
							'relative flex h-7 w-11 items-center justify-center rounded-full transition-[background-color,color,transform] duration-200 ease-[var(--ease-out-quart)] group-active:scale-95 sm:w-13 motion-reduce:group-active:scale-100',
							active ? 'bg-primary-soft text-primary-text' : 'text-fg-muted'
						)}
					>
						<Icon class="h-4 w-4" />
						{#if item.badge}
							<span
								class="absolute -top-1 right-0.5 flex h-4.5 min-w-4.5 items-center justify-center rounded-full bg-cyan px-1 font-mono text-xs leading-none font-bold text-cyan-fg tabular-nums sm:right-1"
							>
								{item.badge}
							</span>
						{/if}
					</span>
					<span
						class={cn(
							'max-w-full truncate text-center font-heading text-xs leading-tight',
							active ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted'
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
					class="group flex min-h-[48px] min-w-0 flex-1 cursor-pointer flex-col items-center justify-center gap-1 [-webkit-tap-highlight-color:transparent]"
				>
					<span
						class={cn(
							'relative flex h-7 w-11 items-center justify-center rounded-full transition-[background-color,color,transform] duration-200 ease-[var(--ease-out-quart)] group-active:scale-95 sm:w-13 motion-reduce:group-active:scale-100',
							manageActive ? 'bg-primary-soft text-primary-text' : 'text-fg-muted'
						)}
					>
						<ShieldCheck class="h-4 w-4" />
						{#if updateAvailable}
							<span
								aria-hidden="true"
								data-testid="mobile-manage-update-dot"
								class="absolute top-0.5 right-2 h-2 w-2 rounded-full bg-primary ring-2 ring-surface sm:right-3"
							></span>
						{/if}
					</span>
					<span
						class={cn(
							'max-w-full truncate text-center font-heading text-xs leading-tight',
							manageActive ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted'
						)}
					>
						Manage
					</span>
					{#if updateAvailable && updateTitle}
						<span class="sr-only">{updateTitle}</span>
					{/if}
				</button>
			{/if}
			<button
				type="button"
				onclick={() => preferencesStore.openModal()}
				aria-haspopup="dialog"
				aria-expanded={preferencesStore.modalOpen}
				title={authStore.principal ? principalLabel : 'User preferences'}
				class="group flex min-h-[48px] min-w-0 flex-1 cursor-pointer flex-col items-center justify-center gap-1 [-webkit-tap-highlight-color:transparent]"
			>
				<span
					class={cn(
						'relative flex h-7 w-11 items-center justify-center rounded-full transition-[background-color,color,transform] duration-200 ease-[var(--ease-out-quart)] group-active:scale-95 sm:w-13 motion-reduce:group-active:scale-100',
						preferencesStore.modalOpen ? 'bg-primary-soft text-primary-text' : 'text-fg-muted'
					)}
				>
					<ProxiedImage
						src={authStore.principal?.avatarUrl}
						alt=""
						fallbackLabel={principalLabel}
						variant="avatar"
						class={cn('h-6 w-6 text-xs', preferencesStore.modalOpen && 'ring-1 ring-primary')}
					/>
				</span>
				<span
					class={cn(
						'max-w-full truncate text-center font-heading text-xs leading-tight',
						preferencesStore.modalOpen ? 'font-semibold text-fg-primary' : 'font-medium text-fg-muted'
					)}
				>
					Profile
				</span>
				<span class="sr-only">Open user preferences</span>
			</button>
		</nav>
	</div>
</div>

{#if authStore.isAdmin}
	<Sheet
		open={manageSheetOpen}
		onOpenChange={(open) => (manageSheetOpen = open)}
		title="Manage"
		description="Users and server administration"
	>
		<nav aria-label="Manage navigation" data-sveltekit-preload-code="viewport" class="flex flex-col gap-2">
			{#each manageNavItems as item}
				{@const active = isActive(item.href, page.url.pathname)}
				{@const Icon = item.icon}
				{@const showUpdate = item.href === '/admin' && updateAvailable}
				<a
					href={item.href}
					aria-current={active ? 'page' : undefined}
					title={showUpdate ? updateTitle : undefined}
					onclick={() => (manageSheetOpen = false)}
					class={cn(
						'group flex min-h-[56px] items-center justify-between gap-3 rounded-xl border px-3.5 py-3 transition-[background-color,border-color,transform] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
						active
							? 'border-primary/40 bg-primary-soft text-fg-primary'
							: 'border-border bg-canvas text-fg-primary hover:border-border-strong hover:bg-elevated'
					)}
				>
					<span class="flex min-w-0 items-center gap-3">
						<span
							class={cn(
								'flex h-9 w-9 shrink-0 items-center justify-center rounded-lg',
								active ? 'bg-primary/15 text-primary-text' : 'bg-elevated text-fg-secondary'
							)}
						>
							<Icon aria-hidden="true" class="h-4 w-4" />
						</span>
						<span class="flex min-w-0 flex-col gap-0.5">
							<span class="font-heading text-sm font-semibold text-fg-primary">
								{item.label}
							</span>
							<span class="text-xs text-fg-secondary">
								{item.description}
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
							<ChevronRight aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-muted" />
						{/if}
					</span>
				</a>
			{/each}
		</nav>
	</Sheet>
{/if}

<UserPreferencesModal />
<MediaDetailsModal />
<MediaUnavailablePopover />
