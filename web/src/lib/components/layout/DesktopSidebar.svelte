<script lang="ts">
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Keyboard from '@lucide/svelte/icons/keyboard';
	import LogOut from '@lucide/svelte/icons/log-out';
	import Moon from '@lucide/svelte/icons/moon';
	import PanelLeftClose from '@lucide/svelte/icons/panel-left-close';
	import PanelLeftOpen from '@lucide/svelte/icons/panel-left-open';
	import Radio from '@lucide/svelte/icons/radio';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Sun from '@lucide/svelte/icons/sun';
	import Popover from '$components/ui/Popover.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import ServerStatusList from '$components/miru/ServerStatusList.svelte';
	import SignOutConfirmation from '$components/miru/SignOutConfirmation.svelte';
	import { formatPrimaryShortcut } from '$lib/actions/searchShortcut';
	import { runThemeTransition } from '$lib/motion';
	import { getServerStatus, type ServerStatusKind } from '$lib/serverStatus';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import { themeStore } from '$stores/theme.svelte';
	import MiruLogo from './MiruLogo.svelte';
	import {
		isNavRouteActive,
		type AppShellNavItem,
		type CollapsedStatusDisplay,
		type LiveUpdatesDisplay,
		type SingleServerDisplay
	} from './navTypes';

	type Props = {
		pathname: string;
		navItems: ReadonlyArray<AppShellNavItem>;
		isCollapsed: boolean;
		isTabletOverlay: boolean;
		collapsedStatusOpen: boolean;
		signOutOpen: boolean;
		signOutTitleId: string;
		signOutDirtyDescription: string | undefined;
		updateTitle: string | undefined;
		serverVersion: string | null;
		principalLabel: string;
		profileRouteActive: boolean;
		settingsRouteActive: boolean;
		liveUpdatesDisplay: LiveUpdatesDisplay;
		singleServerId: string | undefined;
		singleServerStatusKind: ServerStatusKind | undefined;
		singleServerDisplay: SingleServerDisplay;
		collapsedStatus: CollapsedStatusDisplay;
		sidebarToggleBtn?: HTMLButtonElement | null;
		onSidebarToggleClick: () => void;
		onCloseTabletBackdrop: () => void;
		onNavLinkClick: () => void;
		onSignOutOpenChange: (open: boolean) => void;
		onSignedOut: () => void;
		onOpenShortcuts?: () => void;
	};

	let {
		pathname,
		navItems,
		isCollapsed,
		isTabletOverlay,
		collapsedStatusOpen = $bindable(false),
		signOutOpen,
		signOutTitleId,
		signOutDirtyDescription,
		updateTitle,
		serverVersion,
		principalLabel,
		profileRouteActive,
		settingsRouteActive,
		liveUpdatesDisplay,
		singleServerId,
		singleServerStatusKind,
		singleServerDisplay,
		collapsedStatus,
		sidebarToggleBtn = $bindable<HTMLButtonElement | null>(null),
		onSidebarToggleClick,
		onCloseTabletBackdrop,
		onNavLinkClick,
		onSignOutOpenChange,
		onSignedOut,
		onOpenShortcuts
	}: Props = $props();

	const sidebarToggleShortcut = formatPrimaryShortcut('B');

	const singleServerType = $derived(
		singleServerId ? (serversStore.byId(singleServerId)?.serverType ?? null) : null
	);

	const multiServerSummary = $derived.by(() => {
		const configured = serversStore.configuredServers;
		if (configured.length === 0) return null;
		const statuses = configured.map((s) => getServerStatus(s, { stale: serversStore.stale }));
		const allUnknown = serversStore.stale || statuses.every((s) => s.kind === 'unknown');
		const upCount = statuses.filter((s) => s.kind !== 'offline' && s.kind !== 'unknown').length;
		const degraded = !allUnknown && upCount < statuses.length;
		const reconnecting = !degraded && !allUnknown && statuses.some((s) => s.kind === 'reconnecting');
		return {
			label: allUnknown ? `?/${statuses.length}` : `${upCount}/${statuses.length} up`,
			toneClass: degraded
				? 'font-semibold text-danger'
				: reconnecting
					? 'font-semibold text-warning'
					: 'text-fg-muted'
		};
	});
</script>

<!-- TABLET OVERLAY BACKDROP & LAYOUT SPACER (md: 768px..1023px when expanded) -->
{#if isTabletOverlay}
	<div
		aria-hidden="true"
		data-testid="sidebar-backdrop"
		onclick={onCloseTabletBackdrop}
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
					onclick={onNavLinkClick}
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
				onclick={onSidebarToggleClick}
				aria-label={isCollapsed ? 'Expand sidebar' : 'Collapse sidebar'}
				aria-expanded={isCollapsed ? 'false' : 'true'}
				title={isCollapsed
					? `Expand sidebar (${sidebarToggleShortcut})`
					: `Collapse sidebar (${sidebarToggleShortcut})`}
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
				{@const active = isNavRouteActive(item.href, pathname)}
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
								? item.badgeLabel
									? `${item.label}, ${item.badge} ${item.badgeLabel}`
									: `${item.label} ${item.badge}`
								: item.label}
				{#if item.href === '/admin'}
					<div class="my-1 h-px w-full bg-border"></div>
				{/if}
				<a
					href={item.href}
					onclick={onNavLinkClick}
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
								<span
									class={cn(
										'shrink-0 rounded-full px-2 py-0.5 font-mono text-xs font-semibold tabular-nums',
										item.badgeTone === 'quiet'
											? 'border border-border-strong bg-elevated text-fg-secondary'
											: 'bg-accent text-accent-fg'
									)}
								>
									{item.badge}{#if item.badgeLabel}<span class="sr-only"> {item.badgeLabel}</span>{/if}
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
									class="shrink-0 rounded-full border border-primary/35 bg-primary-soft px-2 py-0.5 font-heading text-xs font-semibold text-primary-text"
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
								data-testid={item.href === '/' ? 'collapsed-live-badge' : 'collapsed-nav-badge'}
								class={cn(
									'animate-fade-in absolute -top-1 -right-1 flex h-4.5 min-w-4.5 items-center justify-center rounded-full px-1 font-mono text-xs leading-none font-bold ring-2 ring-surface tabular-nums motion-reduce:animate-none',
									item.badgeTone === 'quiet'
										? 'border border-border-strong bg-elevated text-fg-primary'
										: 'bg-accent text-accent-fg'
								)}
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

	<div data-testid="sidebar-footer" class="flex w-full flex-col justify-end">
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
						<div class="flex flex-col gap-1.5">
							<div class="flex items-center justify-between gap-2">
								<p class="font-heading text-xs font-semibold text-fg-muted">
									Media servers
								</p>
								{#if multiServerSummary}
									<span class={cn('font-mono text-xs tabular-nums', multiServerSummary.toneClass)}>
										{multiServerSummary.label}
									</span>
								{/if}
							</div>
							<ServerStatusList
								servers={serversStore.configuredServers}
								stale={serversStore.stale}
								class="-mx-1.5"
							/>
							<div
								class="mt-0.5 flex items-center justify-between gap-2 border-t border-border/60 pt-2"
								title={liveUpdatesDisplay.title}
								data-testid="collapsed-live-connection-status"
								data-status={streamsStore.status}
							>
								<span class="flex min-w-0 items-center gap-1.5 font-heading text-xs font-medium text-fg-secondary">
									<Radio aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
									<span class="truncate">Live updates</span>
								</span>
								<span class="inline-flex shrink-0 items-center gap-1 whitespace-nowrap">
									<span aria-hidden="true" class={cn('h-1.5 w-1.5 shrink-0 rounded-full', liveUpdatesDisplay.dotClass)}></span>
									<span
										class={cn(
											'font-heading text-xs',
											liveUpdatesDisplay.textClass === 'text-success'
												? 'font-medium text-fg-secondary'
												: cn('font-semibold', liveUpdatesDisplay.textClass)
										)}
									>
										{liveUpdatesDisplay.label}
									</span>
								</span>
							</div>
						</div>
					{:else}
						<div
							class="flex flex-col gap-1.5"
							data-testid="collapsed-live-connection-status"
							data-status={streamsStore.status}
							data-server-id={singleServerId}
							data-server-status={singleServerStatusKind}
						>
							<div class="flex items-center justify-between gap-2">
								<span class="flex min-w-0 items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
									{#if singleServerType}
										<ServerProviderGlyph
											serverType={singleServerType}
											class={cn(
												'h-3.5 w-3.5 shrink-0',
												singleServerStatusKind === 'offline' ? 'text-danger' : 'text-fg-muted'
											)}
										/>
									{:else}
										<Radio aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
									{/if}
									<span class="truncate">{singleServerDisplay.name}</span>
								</span>
								<span class="inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap">
									<span aria-hidden="true" class={cn('h-1.5 w-1.5 shrink-0 rounded-full', singleServerDisplay.dotClass)}></span>
									<span
										class={cn(
											'font-heading text-xs',
											singleServerDisplay.textClass === 'text-success'
												? 'font-medium text-fg-secondary'
												: singleServerDisplay.textClass === 'text-accent-hi'
													? 'font-medium text-fg-muted'
													: cn('font-medium', singleServerDisplay.textClass)
										)}
									>
										{singleServerDisplay.label}
									</span>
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
					onclick={onNavLinkClick}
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
					onclick={(e) => runThemeTransition(() => void preferencesStore.toggleTheme(), { origin: e.currentTarget })}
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

				<button
					type="button"
					onclick={() => onOpenShortcuts?.()}
					aria-label="Keyboard shortcuts"
					title="Keyboard shortcuts (?)"
					class="inline-flex h-9 w-9 cursor-pointer items-center justify-center rounded-lg text-fg-secondary transition-[background-color,color,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
				>
					<Keyboard aria-hidden="true" class="h-4 w-4" />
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
						onOpenChange={onSignOutOpenChange}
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
							oncancel={() => onSignOutOpenChange(false)}
							onsignedout={onSignedOut}
						/>
					</Popover>
				{/if}
			</div>
		{:else}
			<div class="animate-fade-in flex min-w-[239px] flex-col gap-2.5 px-3.5 motion-reduce:animate-none">
				{#if serversStore.hasMultipleServers}
					<div class="flex flex-col rounded-lg border border-border bg-canvas" data-testid="sidebar-server-status">
						<div class="flex items-center justify-between gap-2 px-2.5 pt-2 pb-1.5">
							<p class="whitespace-nowrap font-heading text-xs font-semibold text-fg-muted">
								Media servers
							</p>
							{#if multiServerSummary}
								<span
									data-testid="sidebar-server-summary"
									class={cn('shrink-0 font-mono text-xs tabular-nums', multiServerSummary.toneClass)}
								>
									{multiServerSummary.label}
								</span>
							{/if}
						</div>
						<div class="px-1 pb-1.5">
							<ServerStatusList servers={serversStore.configuredServers} stale={serversStore.stale} />
						</div>
						<div
							class="flex items-center justify-between gap-2 whitespace-nowrap rounded-b-[7px] border-t border-border/60 bg-surface/40 px-2.5 py-1.5"
							title={liveUpdatesDisplay.title}
							data-testid="live-connection-status"
							data-status={streamsStore.status}
						>
							<span class="flex min-w-0 items-center gap-1.5 font-heading text-xs font-medium text-fg-muted">
								<Radio aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
								<span class="truncate">Live updates</span>
							</span>
							<span class="inline-flex shrink-0 items-center gap-1 whitespace-nowrap">
								<span aria-hidden="true" class={cn('h-1.5 w-1.5 shrink-0 rounded-full', liveUpdatesDisplay.dotClass)}></span>
								<span
									class={cn(
										'font-heading text-xs',
										liveUpdatesDisplay.textClass === 'text-success'
											? 'font-medium text-fg-secondary'
											: cn('font-semibold', liveUpdatesDisplay.textClass)
									)}
								>
									{liveUpdatesDisplay.label}
								</span>
							</span>
						</div>
					</div>
				{:else}
					<div
						class="flex items-center justify-between gap-2 whitespace-nowrap rounded-lg border border-border bg-canvas px-2.5 py-2"
						title={singleServerDisplay.title}
						data-testid="live-connection-status"
						data-status={streamsStore.status}
						data-server-id={singleServerId}
						data-server-status={singleServerStatusKind}
					>
						<span class="flex min-w-0 items-center gap-1.5 font-heading text-xs font-medium text-fg-primary">
							{#if singleServerType}
								<ServerProviderGlyph
									serverType={singleServerType}
									class={cn(
										'h-3.5 w-3.5 shrink-0',
										singleServerStatusKind === 'offline' ? 'text-danger' : 'text-fg-muted'
									)}
								/>
							{:else}
								<Radio aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
							{/if}
							<span class="truncate">
								{singleServerDisplay.name}
							</span>
						</span>
						<span class="inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap">
							<span aria-hidden="true" class={cn('h-1.5 w-1.5 shrink-0 rounded-full', singleServerDisplay.dotClass)}></span>
							<span
								class={cn(
									'font-heading text-xs',
									singleServerDisplay.textClass === 'text-success'
										? 'font-medium text-fg-secondary'
										: singleServerDisplay.textClass === 'text-accent-hi'
											? 'font-medium text-fg-muted'
											: cn('font-medium', singleServerDisplay.textClass)
								)}
							>
								{singleServerDisplay.label}
								{#if singleServerDisplay.srDescription}
									<span class="sr-only">: {singleServerDisplay.srDescription}</span>
								{/if}
							</span>
						</span>
					</div>
				{/if}

				<div class="rounded-lg border border-border bg-canvas">
					<a
						href="/profile"
						onclick={onNavLinkClick}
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
							onclick={onNavLinkClick}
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
							onclick={() => onOpenShortcuts?.()}
							aria-label="Keyboard shortcuts"
							title="Keyboard shortcuts (?)"
							class="inline-flex h-8 w-8 shrink-0 cursor-pointer items-center justify-center rounded-md text-fg-secondary transition-[background-color,color,scale] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-95 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
						>
							<Keyboard aria-hidden="true" class="h-4 w-4" />
						</button>
						<button
							type="button"
							onclick={(e) => runThemeTransition(() => void preferencesStore.toggleTheme(), { origin: e.currentTarget })}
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
								onOpenChange={onSignOutOpenChange}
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
									oncancel={() => onSignOutOpenChange(false)}
									onsignedout={onSignedOut}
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
