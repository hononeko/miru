<script lang="ts">
	import { beforeNavigate, goto, replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Bell from '@lucide/svelte/icons/bell';
	import Shield from '@lucide/svelte/icons/shield';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import User from '@lucide/svelte/icons/user';
	import { buttonVariants } from '$components/ui/Button.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import SettingsAccountPanel from '$components/miru/SettingsAccountPanel.svelte';
	import SettingsNotificationsPanel from '$components/miru/SettingsNotificationsPanel.svelte';
	import SettingsPreferencesPanel from '$components/miru/SettingsPreferencesPanel.svelte';
	import SettingsSecurityPanel from '$components/miru/SettingsSecurityPanel.svelte';
	import { settingsDirty } from '$lib/settingsDirty.svelte';
	import { cn } from '$lib/utils';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';

	type SettingsSectionId = 'preferences' | 'notifications' | 'account' | 'security';

	const VALID_SECTIONS = new Set<SettingsSectionId>([
		'preferences',
		'notifications',
		'account',
		'security'
	]);

	function parseSection(raw: string | null | undefined): SettingsSectionId | null {
		if (!raw) return null;
		const normalized = raw.trim().toLowerCase() as SettingsSectionId;
		return VALID_SECTIONS.has(normalized) ? normalized : null;
	}

	function readSectionFromUrl(): SettingsSectionId {
		if (typeof window === 'undefined') return 'preferences';
		const params = new URLSearchParams(window.location.search);
		const fromQuery = parseSection(params.get('tab') ?? params.get('section'));
		if (fromQuery) return fromQuery;
		const fromHash = parseSection(window.location.hash.replace(/^#/, ''));
		return fromHash ?? 'preferences';
	}

	const showNotificationsTab = $derived(capabilitiesStore.notificationsEnabled);
	const showAccountTab = $derived(authStore.authenticated);

	const canChangePassword = $derived(
		authStore.authenticated &&
			authStore.localEnabled &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'LOCAL'
	);

	const isSsoAccount = $derived(
		authStore.authenticated &&
			authStore.authMode !== 'none' &&
			authStore.principal?.authSource !== 'API_KEY' &&
			authStore.principal?.authProvider === 'OIDC'
	);

	const canSignOut = $derived(authStore.authMode !== 'none' && authStore.authenticated);

	const showSecurityTab = $derived(canChangePassword || isSsoAccount || canSignOut);

	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	let activeSection = $state<SettingsSectionId>(readSectionFromUrl());
	let animateTabPanel = $state(false);
	let accountDirty = $state(false);
	let passwordDirty = $state(false);
	let pendingLeaveHref = $state<string | null>(null);
	let allowNextNavigation = false;
	let tabsSentinelEl = $state<HTMLDivElement | null>(null);
	let tabsStuck = $state(false);

	$effect(() => {
		const sentinel = tabsSentinelEl;
		if (!sentinel || typeof IntersectionObserver === 'undefined') {
			tabsStuck = false;
			return;
		}
		const stickyTop = isMobile.current ? 56 : 0;
		const observer = new IntersectionObserver(
			(entries) => {
				const entry = entries[0];
				if (!entry) return;
				tabsStuck = !entry.isIntersecting && entry.boundingClientRect.top <= stickyTop + 1;
			},
			{ rootMargin: `-${stickyTop}px 0px 0px 0px`, threshold: [0, 1] }
		);
		observer.observe(sentinel);
		return () => observer.disconnect();
	});

	const sections = $derived.by<ReadonlyArray<SegmentOption<SettingsSectionId>>>(() => {
		const opts: SegmentOption<SettingsSectionId>[] = [
			{
				value: 'preferences',
				label: 'Preferences',
				icon: SlidersHorizontal
			}
		];
		if (showNotificationsTab) {
			opts.push({
				value: 'notifications',
				label: 'Notifications',
				icon: Bell
			});
		}
		if (showAccountTab) {
			opts.push({
				value: 'account',
				label: 'Account',
				icon: User,
				dot: accountDirty,
				title: accountDirty ? 'Unsaved changes' : undefined
			});
		}
		if (showSecurityTab) {
			opts.push({
				value: 'security',
				label: 'Security',
				icon: Shield,
				dot: passwordDirty,
				title: passwordDirty ? 'Unsaved changes' : undefined
			});
		}
		return opts;
	});

	const otherDirtySections = $derived.by(() => {
		const list: string[] = [];
		if (accountDirty) list.push('Account (display name)');
		return list;
	});

	const hasAnyUnsavedChanges = $derived(accountDirty || passwordDirty);

	const allDirtySections = $derived.by(() => {
		const list: string[] = [];
		if (accountDirty) list.push('Account (display name)');
		if (passwordDirty) list.push('Security (password)');
		return list;
	});

	$effect(() => {
		settingsDirty.set(allDirtySections);
		return () => {
			settingsDirty.clear();
		};
	});

	const leaveDirtyDescription = $derived.by(() => {
		if (allDirtySections.length === 0) {
			return 'Your unsaved changes will be lost if you leave Settings.';
		}
		if (allDirtySections.length === 1) {
			return `Your unsaved changes in ${allDirtySections[0]} will be lost if you leave Settings.`;
		}
		const head = allDirtySections.slice(0, -1).join(', ');
		const tail = allDirtySections[allDirtySections.length - 1];
		return `Your unsaved changes in ${head} and ${tail} will be lost if you leave Settings.`;
	});

	beforeNavigate((navigation) => {
		if (allowNextNavigation) {
			allowNextNavigation = false;
			return;
		}
		if (!hasAnyUnsavedChanges || !authStore.authenticated) return;
		if (navigation.type === 'leave') return;
		if (
			navigation.to?.url.pathname &&
			navigation.from?.url.pathname &&
			navigation.to.url.pathname === navigation.from.url.pathname
		) {
			return;
		}
		navigation.cancel();
		pendingLeaveHref = navigation.to
			? `${navigation.to.url.pathname}${navigation.to.url.search}${navigation.to.url.hash}`
			: '/profile';
	});

	async function confirmLeaveSettings(): Promise<string | null> {
		const target = pendingLeaveHref;
		pendingLeaveHref = null;
		if (!target) return null;
		allowNextNavigation = true;
		await goto(target);
		return null;
	}

	const effectiveSection = $derived.by<SettingsSectionId>(() => {
		if (activeSection === 'notifications' && capabilitiesStore.loaded && !showNotificationsTab) {
			return 'preferences';
		}
		if (activeSection === 'account' && !showAccountTab) return 'preferences';
		if (activeSection === 'security' && !showSecurityTab) return 'preferences';
		return activeSection;
	});

	function syncSettingsUrl(nextUrl: string) {
		if (typeof window === 'undefined') return;
		let state: App.PageState = {};
		try {
			state = page.state ?? {};
		} catch {
			// Router may be inactive in isolated unit tests
		}
		try {
			void Promise.resolve(replaceState(nextUrl, state)).catch(() => {});
		} catch {
			// Router may be inactive in isolated unit tests
		}
	}

	$effect(() => {
		if (!authStore.loading && activeSection !== effectiveSection) {
			activeSection = effectiveSection;
			if (typeof window !== 'undefined') {
				syncSettingsUrl(`${window.location.pathname}#${effectiveSection}`);
			}
		}
	});

	let lastObservedSettingsLocation = `${page.url.search}${page.url.hash}`;
	$effect(() => {
		const locationKey = `${page.url.search}${page.url.hash}`;
		if (locationKey === lastObservedSettingsLocation) return;
		lastObservedSettingsLocation = locationKey;
		const params = page.url.searchParams;
		const next =
			parseSection(params.get('tab') ?? params.get('section')) ??
			parseSection(page.url.hash.replace(/^#/, ''));
		if (next && next !== activeSection) {
			animateTabPanel = true;
			activeSection = next;
		}
	});

	function selectSection(section: SettingsSectionId) {
		if (section === 'notifications' && !showNotificationsTab) return;
		if (section === 'account' && !showAccountTab) return;
		if (section === 'security' && !showSecurityTab) return;
		if (section !== activeSection) {
			animateTabPanel = true;
		}
		activeSection = section;
		if (typeof window === 'undefined') return;
		syncSettingsUrl(`${window.location.pathname}#${section}`);
	}

	function handleUrlSync() {
		const next = readSectionFromUrl();
		if (next !== activeSection) {
			animateTabPanel = true;
			activeSection = next;
		}
	}

	function handleBeforeUnload(e: BeforeUnloadEvent) {
		if (!hasAnyUnsavedChanges) return;
		e.preventDefault();
		e.returnValue = '';
	}

	const pageSubtitle = $derived.by(() => {
		const parts = ['appearance', 'display'];
		if (showNotificationsTab) parts.push('notification');
		parts.push('profile');
		if (authStore.authMode !== 'none') parts.push('security');
		const last = parts.pop()!;
		return `Personal ${parts.join(', ')}, and ${last} settings.`;
	});
</script>

<svelte:window
	onhashchange={handleUrlSync}
	onpopstate={handleUrlSync}
	onbeforeunload={handleBeforeUnload}
/>

<svelte:head>
	<title>Settings · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		back={{ href: '/profile', label: 'Profile', mobileOnly: true }}
		title="Settings"
		subtitle={pageSubtitle}
	>
		{#snippet actions()}
			{#if authStore.isAdmin}
				<a
					href="/admin"
					class={cn(buttonVariants({ variant: 'ghost', size: 'sm' }), '-ml-3 min-h-11 sm:ml-0 sm:min-h-8')}
				>
					Server &amp; system settings
					<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
				</a>
			{/if}
		{/snippet}
	</PageHeader>

	{#if sections.length > 1}
		<div
			bind:this={tabsSentinelEl}
			aria-hidden="true"
			class="pointer-events-none -mb-5 h-px w-full"
		></div>
		<div
			data-testid="settings-tabs-bar"
			data-stuck={tabsStuck ? 'true' : 'false'}
			class={cn(
				'sticky top-14 z-20 -mx-4 -my-1.5 border-b px-4 py-1.5 transition-[background-color,border-color] duration-150 ease-[var(--ease-out-quart)] motion-reduce:transition-none md:top-0 md:mx-0 md:px-0',
				tabsStuck
					? 'border-border/70 bg-canvas/95 backdrop-blur-xs'
					: 'border-transparent bg-transparent'
			)}
		>
			<SegmentedControl
				role="tablist"
				idPrefix="settings"
				label="Settings sections"
				size="md"
				mobileTouchTarget
				options={sections}
				value={effectiveSection === 'notifications' && !showNotificationsTab
					? 'preferences'
					: effectiveSection}
				onchange={selectSection}
			/>
		</div>
	{/if}

	{#if effectiveSection === 'notifications' && !showNotificationsTab}
		<div
			role="status"
			aria-busy="true"
			class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4"
		>
			<span class="sr-only">Loading Notifications settings…</span>
			<Skeleton class="h-4 w-40" />
			<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
			<Skeleton class="h-20 w-full rounded-lg" />
		</div>
	{/if}

	<div
		role={sections.length > 1 ? 'tabpanel' : undefined}
		id="settings-panel-preferences"
		aria-labelledby={sections.length > 1 ? 'settings-tab-preferences' : undefined}
		hidden={effectiveSection !== 'preferences'}
		class={animateTabPanel && effectiveSection === 'preferences' ? 'animate-panel-in' : undefined}
	>
		<SettingsPreferencesPanel active={effectiveSection === 'preferences'} />
	</div>

	{#if showNotificationsTab}
		<div
			role="tabpanel"
			id="settings-panel-notifications"
			aria-labelledby="settings-tab-notifications"
			hidden={effectiveSection !== 'notifications'}
			class={animateTabPanel && effectiveSection === 'notifications' ? 'animate-panel-in' : undefined}
		>
			<SettingsNotificationsPanel active={effectiveSection === 'notifications'} />
		</div>
	{/if}

	{#if showAccountTab}
		<div
			role="tabpanel"
			id="settings-panel-account"
			aria-labelledby="settings-tab-account"
			hidden={effectiveSection !== 'account'}
			class={animateTabPanel && effectiveSection === 'account' ? 'animate-panel-in' : undefined}
		>
			<SettingsAccountPanel
				active={effectiveSection === 'account'}
				bind:hasDirtyChanges={accountDirty}
			/>
		</div>
	{/if}

	{#if showSecurityTab}
		<div
			role="tabpanel"
			id="settings-panel-security"
			aria-labelledby="settings-tab-security"
			hidden={effectiveSection !== 'security'}
			class={animateTabPanel && effectiveSection === 'security' ? 'animate-panel-in' : undefined}
		>
			<SettingsSecurityPanel
				dirtySections={otherDirtySections}
				bind:hasDirtyChanges={passwordDirty}
			/>
		</div>
	{/if}
</div>

<ConfirmDialog
	open={pendingLeaveHref !== null}
	onOpenChange={(open) => {
		if (!open) pendingLeaveHref = null;
	}}
	id="settings-leave-unsaved"
	title="Discard unsaved changes?"
	description={leaveDirtyDescription}
	confirmLabel="Discard & leave"
	busyLabel="Leaving…"
	onconfirm={confirmLeaveSettings}
/>
