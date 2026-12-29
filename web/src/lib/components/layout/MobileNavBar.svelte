<script lang="ts">
	import type { Snippet } from 'svelte';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerStatusPopover from '$components/miru/ServerStatusPopover.svelte';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import MiruLogo from './MiruLogo.svelte';
	import {
		isNavRouteActive,
		type AppShellNavItem,
		type LiveUpdatesDisplay,
		type SingleServerDisplay
	} from './navTypes';

	type Props = {
		pathname: string;
		mobileNavItems: ReadonlyArray<AppShellNavItem>;
		liveUpdatesDisplay: LiveUpdatesDisplay;
		singleServerDisplay: SingleServerDisplay;
		manageRouteActive: boolean;
		manageSheetOpen: boolean;
		pendingRequestsBadge?: string | null;
		openIssuesBadge?: string | null;
		updateAvailable: boolean;
		updateTitle: string | undefined;
		profileRouteActive: boolean;
		mobileProfileActive: boolean;
		principalLabel: string;
		onOpenManageSheet: () => void;
		children?: Snippet;
	};

	let {
		pathname,
		mobileNavItems,
		liveUpdatesDisplay,
		singleServerDisplay,
		manageRouteActive,
		manageSheetOpen,
		pendingRequestsBadge = null,
		openIssuesBadge = null,
		updateAvailable,
		updateTitle,
		profileRouteActive,
		mobileProfileActive,
		principalLabel,
		onOpenManageSheet,
		children
	}: Props = $props();
</script>

<!-- MAIN CONTENT COLUMN (Mobile Top Bar + Page Body + Mobile M3 Bottom Nav) -->
<div class="flex min-w-0 flex-1 flex-col">
	<!-- COMPACT MOBILE PWA TOP APP BAR (<768px) -->
	<header
		class="sticky top-0 z-30 flex h-14 items-center justify-between gap-2 border-b border-border bg-surface px-4 md:hidden"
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

	{@render children?.()}

	<!-- COMPACT MOBILE PWA M3 BOTTOM NAVIGATION BAR (<768px, >=48px tap targets) -->
	<nav
		aria-label="Mobile navigation"
		data-sveltekit-preload-code="viewport"
		class="fixed inset-x-0 bottom-0 z-40 flex items-center justify-around gap-0.5 border-t border-border bg-surface px-1.5 pt-1.5 shadow-[0_-1px_3px_rgb(0_0_0/0.04)] dark:shadow-none md:hidden safe-pb"
	>
		{#each mobileNavItems as item (item.href)}
			{@const active = isNavRouteActive(item.href, pathname)}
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
				onclick={onOpenManageSheet}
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
					{#if pendingRequestsBadge}
						<span
							data-testid="mobile-manage-requests-badge"
							class="absolute -top-0.5 right-0.5 flex h-4.5 min-w-4.5 items-center justify-center rounded-full bg-accent px-1 font-mono text-xs leading-none font-bold text-accent-fg ring-2 ring-surface tabular-nums sm:right-1"
						>
							{pendingRequestsBadge}
						</span>
					{:else if openIssuesBadge}
						<span
							data-testid="mobile-manage-issues-badge"
							class="absolute -top-0.5 right-0.5 flex h-4.5 min-w-4.5 items-center justify-center rounded-full border border-border-strong bg-elevated px-1 font-mono text-xs leading-none font-bold text-fg-primary ring-2 ring-surface tabular-nums sm:right-1"
						>
							{openIssuesBadge}
						</span>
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
				{#if pendingRequestsBadge}
					<span class="sr-only">{pendingRequestsBadge} requests awaiting approval</span>
				{/if}
				{#if openIssuesBadge}
					<span class="sr-only">{openIssuesBadge} open issues</span>
				{/if}
				{#if updateAvailable && updateTitle}
					<span class="sr-only">{updateTitle}</span>
				{/if}
			</button>
		{/if}
		<a
			href="/profile"
			aria-current={profileRouteActive ? 'page' : mobileProfileActive ? 'true' : undefined}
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
