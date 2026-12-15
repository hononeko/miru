<script lang="ts">
	import Shield from '@lucide/svelte/icons/shield';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import User from '@lucide/svelte/icons/user';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import SettingsAccountPanel from '$components/miru/SettingsAccountPanel.svelte';
	import SettingsPreferencesPanel from '$components/miru/SettingsPreferencesPanel.svelte';
	import SettingsSecurityPanel from '$components/miru/SettingsSecurityPanel.svelte';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { authStore } from '$stores/auth.svelte';

	type SettingsSectionId = 'preferences' | 'account' | 'security';

	const VALID_SECTIONS = new Set<SettingsSectionId>(['preferences', 'account', 'security']);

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
	let prefsDirty = $state(false);
	let accountDirty = $state(false);
	let passwordDirty = $state(false);

	const sections = $derived.by<ReadonlyArray<SegmentOption<SettingsSectionId>>>(() => {
		const opts: SegmentOption<SettingsSectionId>[] = [
			{
				value: 'preferences',
				label: 'Preferences',
				icon: SlidersHorizontal,
				dot: prefsDirty
			}
		];
		if (showAccountTab) {
			opts.push({
				value: 'account',
				label: 'Account',
				icon: User,
				dot: accountDirty
			});
		}
		if (showSecurityTab) {
			opts.push({
				value: 'security',
				label: 'Security',
				icon: Shield,
				dot: passwordDirty
			});
		}
		return opts;
	});

	const otherDirtySections = $derived.by(() => {
		const list: string[] = [];
		if (prefsDirty) list.push('Display & Analytics');
		if (accountDirty) list.push('Display name');
		return list;
	});

	const hasAnyUnsavedChanges = $derived(prefsDirty || accountDirty || passwordDirty);

	const effectiveSection = $derived.by<SettingsSectionId>(() => {
		if (activeSection === 'account' && !showAccountTab) return 'preferences';
		if (activeSection === 'security' && !showSecurityTab) return 'preferences';
		return activeSection;
	});

	$effect(() => {
		if (!authStore.loading && activeSection !== effectiveSection) {
			activeSection = effectiveSection;
			if (typeof window !== 'undefined') {
				window.history.replaceState(
					window.history.state,
					'',
					`${window.location.pathname}#${effectiveSection}`
				);
			}
		}
	});

	function selectSection(section: SettingsSectionId) {
		if (section === 'account' && !showAccountTab) return;
		if (section === 'security' && !showSecurityTab) return;
		if (section !== activeSection) {
			animateTabPanel = true;
		}
		activeSection = section;
		if (typeof window === 'undefined') return;
		window.history.replaceState(window.history.state, '', `${window.location.pathname}#${section}`);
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

	const pageSubtitle = $derived(
		authStore.authMode === 'none'
			? 'Manage display preferences, identity, and media links.'
			: 'Manage display preferences, account identity, and security.'
	);
</script>

<svelte:window
	onhashchange={handleUrlSync}
	onpopstate={handleUrlSync}
	onbeforeunload={handleBeforeUnload}
/>

<svelte:head>
	<title>Settings · Miru</title>
</svelte:head>

<div class="flex max-w-3xl flex-col gap-5">
	<PageHeader
		back={{ href: '/profile', label: 'Profile' }}
		title="Settings"
		subtitle={pageSubtitle}
	/>

	{#if sections.length > 1}
		<div
			class="sticky top-14 z-20 -mx-4 -my-1 border-b border-border/60 bg-canvas/95 px-4 py-2 backdrop-blur-xs md:top-0 md:mx-0 md:px-0"
		>
			<SegmentedControl
				role="tablist"
				idPrefix="settings"
				label="Settings sections"
				options={sections}
				value={effectiveSection}
				onchange={selectSection}
				fullWidth={isMobile.current}
			/>
		</div>
	{/if}

	<div
		role={sections.length > 1 ? 'tabpanel' : undefined}
		id="settings-panel-preferences"
		aria-labelledby={sections.length > 1 ? 'settings-tab-preferences' : undefined}
		hidden={effectiveSection !== 'preferences'}
		class={animateTabPanel && effectiveSection === 'preferences' ? 'animate-panel-in' : undefined}
	>
		<SettingsPreferencesPanel bind:hasDirtyChanges={prefsDirty} />
	</div>

	{#if showAccountTab}
		<div
			role="tabpanel"
			id="settings-panel-account"
			aria-labelledby="settings-tab-account"
			hidden={effectiveSection !== 'account'}
			class={animateTabPanel && effectiveSection === 'account' ? 'animate-panel-in' : undefined}
		>
			<SettingsAccountPanel bind:hasDirtyChanges={accountDirty} />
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
