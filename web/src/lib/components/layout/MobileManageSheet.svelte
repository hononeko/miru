<script lang="ts" module>
	const loadManageSheet = () => import('$components/ui/Sheet.svelte');
</script>

<script lang="ts">
	import Check from '@lucide/svelte/icons/check';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Flag from '@lucide/svelte/icons/flag';
	import Inbox from '@lucide/svelte/icons/inbox';
	import Moon from '@lucide/svelte/icons/moon';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import Sparkles from '@lucide/svelte/icons/sparkles';
	import Sun from '@lucide/svelte/icons/sun';
	import Users from '@lucide/svelte/icons/users';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import { getVisibleAdminSections, resolveActiveAdminSection } from '$lib/admin/sections';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { runThemeTransition } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { themeStore } from '$stores/theme.svelte';
	import { isNavRouteActive } from './navTypes';

	type Props = {
		open: boolean;
		url: { pathname: string; searchParams: Pick<URLSearchParams, 'get'>; hash: string };
		serverVersion: string | null;
		updateAvailable: boolean;
		availableUpdateVersion: string | null;
		updateTitle: string | undefined;
		showRequestsLink?: boolean;
		pendingRequestsBadge?: string | null;
		showIssuesLink?: boolean;
		openIssuesBadge?: string | null;
		showWrappedLink?: boolean;
		wrappedSeasonYear?: number;
		onOpenChange: (open: boolean) => void;
	};

	let {
		open,
		url,
		serverVersion,
		updateAvailable,
		availableUpdateVersion,
		updateTitle,
		showRequestsLink = false,
		pendingRequestsBadge = null,
		showIssuesLink = false,
		openIssuesBadge = null,
		showWrappedLink = false,
		wrappedSeasonYear,
		onOpenChange
	}: Props = $props();

	const manageSheetLoader = createLazyComponent(loadManageSheet);

	$effect(() => {
		if (open) {
			void manageSheetLoader.load();
		}
	});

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

	const hasCapabilityIntegrationServer = $derived(
		(capabilitiesStore.mediaRequestsEnabled && serversStore.hasMediaRequestServer) ||
			(capabilitiesStore.reportedIssuesEnabled && serversStore.hasReportedIssueServer)
	);

	const adminSectionShortcuts = $derived(
		getVisibleAdminSections({
			seerrIntegrationEnabled: capabilitiesStore.seerrIntegrationEnabled,
			hasCapabilityIntegrationServer,
			notificationsEnabled: capabilitiesStore.notificationsEnabled
		})
	);

	const activeAdminSectionId = $derived.by(() => {
		if (!isNavRouteActive('/admin', url.pathname)) return null;
		const liveHash =
			open && typeof window !== 'undefined' && window.location.pathname === url.pathname
				? window.location.hash
				: '';
		return resolveActiveAdminSection(url, {
			seerrIntegrationEnabled: capabilitiesStore.seerrIntegrationEnabled,
			hasCapabilityIntegrationServer,
			notificationsEnabled: capabilitiesStore.notificationsEnabled,
			liveHash
		});
	});
</script>

{#if manageSheetLoader.Component}
	{@const ManageSheet = manageSheetLoader.Component}
	<ManageSheet
		{open}
		{onOpenChange}
		title="Manage"
		description="Users, access, and server settings"
	>
		<nav aria-label="Manage navigation" data-sveltekit-preload-code="viewport" class="flex flex-col gap-4">
			<div class="flex flex-col gap-1 rounded-xl bg-elevated/70 p-1">
				{#each manageNavItems as item (item.href)}
					{@const active = isNavRouteActive(item.href, url.pathname)}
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
						onclick={() => onOpenChange(false)}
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
									class="rounded-full border border-primary/35 bg-primary-soft px-2 py-0.5 font-heading text-xs font-semibold text-primary-text"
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
				{#if showRequestsLink}
					{@const requestsActive = isNavRouteActive('/requests', url.pathname)}
					<a
						href="/requests"
						aria-current={requestsActive ? 'page' : undefined}
						data-testid="manage-sheet-requests-link"
						onclick={() => onOpenChange(false)}
						class={cn(
							'group flex min-h-[56px] items-center justify-between gap-3 rounded-lg px-3 py-2.5 transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
							requestsActive
								? 'bg-primary-soft text-fg-primary'
								: 'text-fg-primary hover:bg-surface/80'
						)}
					>
						<span class="flex min-w-0 items-center gap-3">
							<span
								class={cn(
									'flex h-9 w-9 shrink-0 items-center justify-center rounded-lg transition-colors duration-150 motion-reduce:transition-none',
									requestsActive ? 'bg-primary/15 text-primary-text' : 'bg-surface text-fg-secondary group-hover:text-fg-primary'
								)}
							>
								<Inbox aria-hidden="true" class="h-[18px] w-[18px]" />
							</span>
							<span class="flex min-w-0 flex-col gap-0.5">
								<span class="font-heading text-sm font-semibold text-fg-primary">
									Requests
								</span>
								<span class="truncate text-xs text-fg-secondary">
									{capabilitiesStore.mediaRequestTriageEnabled
										? 'Review & triage media requests'
										: 'Review media requests'}
								</span>
							</span>
						</span>
						<span class="flex shrink-0 items-center gap-2">
							{#if pendingRequestsBadge}
								<span
									data-testid="manage-sheet-requests-badge"
									class="rounded-full bg-accent px-2 py-0.5 font-mono text-xs font-semibold text-accent-fg tabular-nums"
								>
									{pendingRequestsBadge}
								</span>
							{/if}
							{#if requestsActive}
								<Check aria-hidden="true" class="h-4 w-4 shrink-0 text-primary-text" />
							{:else}
								<ChevronRight aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 group-hover:translate-x-0.5 motion-reduce:transition-none" />
							{/if}
						</span>
					</a>
				{/if}
				{#if showIssuesLink}
					{@const issuesActive = isNavRouteActive('/issues', url.pathname)}
					<a
						href="/issues"
						aria-current={issuesActive ? 'page' : undefined}
						data-testid="manage-sheet-issues-link"
						onclick={() => onOpenChange(false)}
						class={cn(
							'group flex min-h-[56px] items-center justify-between gap-3 rounded-lg px-3 py-2.5 transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
							issuesActive
								? 'bg-primary-soft text-fg-primary'
								: 'text-fg-primary hover:bg-surface/80'
						)}
					>
						<span class="flex min-w-0 items-center gap-3">
							<span
								class={cn(
									'flex h-9 w-9 shrink-0 items-center justify-center rounded-lg transition-colors duration-150 motion-reduce:transition-none',
									issuesActive ? 'bg-primary/15 text-primary-text' : 'bg-surface text-fg-secondary group-hover:text-fg-primary'
								)}
							>
								<Flag aria-hidden="true" class="h-[18px] w-[18px]" />
							</span>
							<span class="flex min-w-0 flex-col gap-0.5">
								<span class="font-heading text-sm font-semibold text-fg-primary">
									Issues
								</span>
								<span class="truncate text-xs text-fg-secondary">
									Review reported playback &amp; media issues
								</span>
							</span>
						</span>
						<span class="flex shrink-0 items-center gap-2">
							{#if openIssuesBadge}
								<span
									data-testid="manage-sheet-issues-badge"
									class="rounded-full border border-border-strong bg-elevated px-2 py-0.5 font-mono text-xs font-semibold text-fg-secondary tabular-nums"
								>
									{openIssuesBadge}
								</span>
							{/if}
							{#if issuesActive}
								<Check aria-hidden="true" class="h-4 w-4 shrink-0 text-primary-text" />
							{:else}
								<ChevronRight aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 group-hover:translate-x-0.5 motion-reduce:transition-none" />
							{/if}
						</span>
					</a>
				{/if}
				{#if showWrappedLink && wrappedSeasonYear}
					{@const wrappedActive = isNavRouteActive('/wrapped', url.pathname)}
					<a
						href="/wrapped"
						aria-current={wrappedActive ? 'page' : undefined}
						data-testid="manage-sheet-wrapped-link"
						onclick={() => onOpenChange(false)}
						class={cn(
							'group flex min-h-[56px] items-center justify-between gap-3 rounded-lg px-3 py-2.5 transition-[background-color,color,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100 [-webkit-tap-highlight-color:transparent]',
							wrappedActive
								? 'bg-primary-soft text-fg-primary'
								: 'text-fg-primary hover:bg-surface/80'
						)}
					>
						<span class="flex min-w-0 items-center gap-3">
							<span
								class={cn(
									'flex h-9 w-9 shrink-0 items-center justify-center rounded-lg transition-colors duration-150 motion-reduce:transition-none',
									wrappedActive
										? 'bg-primary/15 text-primary-text'
										: 'bg-primary-soft/70 text-primary-text'
								)}
							>
								<Sparkles aria-hidden="true" class="h-[18px] w-[18px]" />
							</span>
							<span class="flex min-w-0 flex-col gap-0.5">
								<span class="font-heading text-sm font-semibold text-fg-primary">
									Year in Review
								</span>
								<span class="truncate text-xs text-fg-secondary">
									{wrappedSeasonYear} recap across your servers
								</span>
							</span>
						</span>
						<span class="flex shrink-0 items-center gap-2">
							<span class="rounded-full border border-primary/25 bg-primary-soft px-2 py-0.5 font-mono text-xs font-semibold text-primary-text tabular-nums">
								{wrappedSeasonYear}
							</span>
							{#if wrappedActive}
								<Check aria-hidden="true" class="h-4 w-4 shrink-0 text-primary-text" />
							{:else}
								<ChevronRight aria-hidden="true" class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 group-hover:translate-x-0.5 motion-reduce:transition-none" />
							{/if}
						</span>
					</a>
				{/if}
			</div>

			<div class="flex flex-col gap-2">
				<p class="px-1 font-heading text-xs font-semibold text-fg-muted">
					Admin sections
				</p>
				<div class="grid grid-cols-2 gap-1.5" data-testid="manage-sheet-admin-shortcuts">
					{#each adminSectionShortcuts as section (section.id)}
						{@const SectionIcon = section.icon}
						{@const sectionActive = activeAdminSectionId === section.id}
						<a
							href={section.href}
							aria-current={sectionActive ? 'location' : undefined}
							onclick={() => onOpenChange(false)}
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

			<div class="flex items-center justify-between gap-3 rounded-xl border border-border bg-elevated/50 px-3 py-2">
				<span class="flex min-w-0 items-center gap-2.5">
					<span class="flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-surface text-fg-secondary">
						{#if themeStore.resolved === 'dark'}
							<Moon aria-hidden="true" class="h-4 w-4" />
						{:else}
							<Sun aria-hidden="true" class="h-4 w-4" />
						{/if}
					</span>
					<span class="flex min-w-0 flex-col">
						<span class="font-heading text-xs font-semibold text-fg-primary">Color theme</span>
						<span class="text-xs text-fg-secondary">
							{themeStore.resolved === 'dark' ? 'Dark mode' : 'Light mode'}
						</span>
					</span>
				</span>
				<button
					type="button"
					data-testid="manage-sheet-theme-toggle"
					aria-label={themeStore.resolved === 'dark' ? 'Switch to light theme' : 'Switch to dark theme'}
					onclick={(e) =>
						runThemeTransition(() => void preferencesStore.toggleTheme(), {
							origin: e.currentTarget
						})}
					class="inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 rounded-lg border border-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary transition-[border-color,background-color,color,scale] duration-150 hover:border-border-strong hover:bg-elevated active:scale-95 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none motion-reduce:active:scale-100"
				>
					{#if themeStore.resolved === 'dark'}
						<Sun aria-hidden="true" class="h-3.5 w-3.5 text-fg-secondary" />
						<span>Light</span>
					{:else}
						<Moon aria-hidden="true" class="h-3.5 w-3.5 text-fg-secondary" />
						<span>Dark</span>
					{/if}
				</button>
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
							onclick={() => onOpenChange(false)}
							class="font-heading font-semibold text-primary-text hover:underline"
						>
							v{availableUpdateVersion} available
						</a>
					{/if}
				</div>
			{/if}
		</nav>
	</ManageSheet>
{:else if open && manageSheetLoader.error}
	<LazyLoadFallback
		variant="floating"
		label="navigation menu"
		error={manageSheetLoader.error}
		onretry={() => void manageSheetLoader.retry()}
		ondismiss={() => {
			onOpenChange(false);
			manageSheetLoader.reset();
		}}
	/>
{/if}
