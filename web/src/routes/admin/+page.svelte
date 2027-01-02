<script lang="ts" module>
	const loadServersPanel = () => import('$components/miru/admin/AdminServersPanel.svelte');
	const loadApiKeysPanel = () => import('$components/miru/admin/AdminApiKeysPanel.svelte');
	const loadGuardrailsPanel = () => import('$components/miru/admin/AdminGuardrailsPanel.svelte');
	const loadImportRouterPanel = () =>
		import('$components/miru/admin/AdminImportRouterPanel.svelte');
	const loadNotificationsPanel = () => import('$components/miru/AdminNotificationsPanel.svelte');
	const loadWebhooksPanel = () => import('$components/miru/WebhooksPanel.svelte');
	const loadScheduledTasksPanel = () => import('$components/miru/ScheduledTasksPanel.svelte');
	const loadBackupsPanel = () => import('$components/miru/BackupsPanel.svelte');
	const loadIntegrationsPanel = () => import('$components/miru/IntegrationsPanel.svelte');
</script>

<script lang="ts">
	import { onMount, tick, untrack } from 'svelte';
	import { goto, pushState, replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import { api, unwrap } from '$api/client';
	import type {
		AdminServersResponse,
		ApiKeyResponse,
		GuardrailRuleDto,
		GuardrailRulesResponse,
		HealthResponse,
		ReadinessResponse,
		SystemUpdateStatusResponse
	} from '$api/types';
	import type { InboundWebhookComposerPreset } from '$components/miru/inboundWebhookCatalog';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import {
		buildAdminImportUrl,
		parseAdminImportSource,
		readAdminImportServerFromUrl,
		readAdminImportSourceFromUrl,
		type AdminImportSource
	} from '$lib/admin/importSource';
	import {
		getVisibleAdminSections,
		parseAdminSection,
		type AdminSectionId
	} from '$lib/admin/sections';
	import { createLazyRegistry } from '$lib/lazyComponent.svelte';
	import { modalBanner, prefersReducedMotion } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { ROUTE_CACHE_TTL_MS } from '$lib/routeCache';
	import { isHistoryExportEligible } from '$lib/serverHistoryImport';
	import { MOBILE_VIEWPORT_QUERY, useMediaQuery } from '$lib/viewport';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	interface AdminSystemHealthSnapshot {
		health: HealthResponse | null;
		readiness: ReadinessResponse | null;
	}

	function isLegacyAccountsUrl(): boolean {
		if (typeof window === 'undefined') return false;
		const params = new URLSearchParams(window.location.search);
		const fromQuery = params.get('section')?.trim().toLowerCase();
		if (fromQuery === 'accounts') return true;
		const fromHash = window.location.hash.replace(/^#/, '').trim().toLowerCase();
		return fromHash === 'accounts';
	}

	function readSectionFromUrl(): AdminSectionId {
		if (typeof window === 'undefined') return 'servers';
		const params = new URLSearchParams(window.location.search);
		const fromQuery = parseAdminSection(params.get('section'));
		if (fromQuery) return fromQuery;
		const fromHash = parseAdminSection(window.location.hash.replace(/^#/, ''));
		return fromHash ?? 'servers';
	}

	const legacyAccountsRedirect = isLegacyAccountsUrl();
	const initialSection = readSectionFromUrl();
	const initialUrlImportSource = readAdminImportSourceFromUrl();

	function parseWebhookDirection(raw: string | null | undefined): 'outbound' | 'inbound' | null {
		if (!raw) return null;
		const normalized = raw.trim().toLowerCase();
		return normalized === 'inbound' || normalized === 'outbound' ? normalized : null;
	}

	function readWebhookDirectionFromUrl(): 'outbound' | 'inbound' {
		if (typeof window === 'undefined') return 'outbound';
		const params = new URLSearchParams(window.location.search);
		return parseWebhookDirection(params.get('direction')) ?? 'outbound';
	}

	function buildAdminWebhooksUrl(direction: 'outbound' | 'inbound'): string {
		const path = typeof window !== 'undefined' ? window.location.pathname : '/admin';
		return direction === 'inbound' ? `${path}?direction=inbound#webhooks` : `${path}#webhooks`;
	}

	let activeSection = $state<AdminSectionId>(initialSection);
	let webhookDirection = $state<'outbound' | 'inbound'>(readWebhookDirectionFromUrl());
	let pendingFocusInboundTab = $state(false);
	let animateTabPanel = $state(false);
	let mountedSections = $state<Record<AdminSectionId, boolean>>({
		servers: initialSection === 'servers',
		'api-keys': initialSection === 'api-keys',
		guardrails: initialSection === 'guardrails',
		notifications:
			initialSection === 'notifications' && capabilitiesStore.notificationsEnabled,
		webhooks: initialSection === 'webhooks',
		integrations:
			initialSection === 'integrations' &&
			(capabilitiesStore.seerrIntegrationEnabled ||
				(capabilitiesStore.mediaRequestsEnabled && serversStore.hasMediaRequestServer) ||
				(capabilitiesStore.reportedIssuesEnabled && serversStore.hasReportedIssueServer)),
		tasks: initialSection === 'tasks',
		backups: initialSection === 'backups',
		import: initialSection === 'import'
	});

	let importSourceExplicit = $state(initialUrlImportSource !== null);
	let importSource = $state<AdminImportSource>(initialUrlImportSource ?? 'server');
	let importServerRef = $state<string | null>(readAdminImportServerFromUrl());
	let anyImportActivity = $state(false);

	const panels = createLazyRegistry({
		servers: loadServersPanel,
		'api-keys': loadApiKeysPanel,
		guardrails: loadGuardrailsPanel,
		import: loadImportRouterPanel,
		notifications: loadNotificationsPanel,
		webhooks: loadWebhooksPanel,
		integrations: loadIntegrationsPanel,
		tasks: loadScheduledTasksPanel,
		backups: loadBackupsPanel
	});
	const isMobile = useMediaQuery(MOBILE_VIEWPORT_QUERY);

	const adminSections = $derived.by((): ReadonlyArray<SegmentOption<AdminSectionId>> => {
		const visible = getVisibleAdminSections({
			seerrIntegrationEnabled: capabilitiesStore.seerrIntegrationEnabled,
			hasCapabilityIntegrationServer,
			notificationsEnabled: showNotificationsTab
		});
		return visible.map((section) => ({
			value: section.id,
			label: section.label,
			icon: section.icon,
			...(anyImportActivity && section.id === 'import'
				? { dot: true, dotLabel: '(active import or duplicate preview)' }
				: {})
		}));
	});

	const mobileSectionOptions = $derived<ReadonlyArray<SelectOption<AdminSectionId>>>(
		adminSections.map((section) => ({
			value: section.value,
			label: section.label
		}))
	);

	const activeSectionOption = $derived(
		adminSections.find((section) => section.value === activeSection) ?? adminSections[0]
	);

	const adminSystemHealthQuery = createMiruQuery<AdminSystemHealthSnapshot>(() => ({
		key: queryKeys.adminSystemHealth(),
		enabled: !legacyAccountsRedirect && mountedSections.servers,
		fallbackError: 'Failed to load system health',
		fetcher: async (signal) => {
			const [healthRes, readyRes] = await Promise.all([
				api.GET('/healthz', { signal }),
				api.GET('/readyz', { signal })
			]);
			return {
				health: healthRes.data ?? null,
				readiness: readyRes.data ?? null
			};
		}
	}));

	const adminApiKeysQuery = createMiruQuery<ApiKeyResponse[]>(() => ({
		key: queryKeys.adminApiKeys(),
		enabled: !legacyAccountsRedirect && mountedSections['api-keys'],
		fallbackError: 'Failed to load API keys',
		fetcher: (signal) =>
			api
				.GET('/api/v1/admin/api-keys', { signal })
				.then(unwrap)
				.then((res) => res.apiKeys)
	}));

	const adminGuardrailsQuery = createMiruQuery<GuardrailRulesResponse>(() => ({
		key: queryKeys.adminGuardrails(),
		enabled: !legacyAccountsRedirect && mountedSections.guardrails,
		fallbackError: 'Failed to load stream guardrails',
		fetcher: (signal) => api.GET('/api/v1/admin/guardrails', { signal }).then(unwrap)
	}));

	const adminServersQuery = createMiruQuery<AdminServersResponse>(() => ({
		key: queryKeys.adminServers(),
		enabled: !legacyAccountsRedirect,
		fallbackError: 'Failed to load media servers',
		fetcher: (signal) => api.GET('/api/v1/admin/servers', { signal }).then(unwrap)
	}));

	const systemUpdateQuery = createMiruQuery<SystemUpdateStatusResponse | null>(() => ({
		key: queryKeys.adminSystemUpdate(),
		enabled: !legacyAccountsRedirect && mountedSections.servers,
		staleTimeMs: ROUTE_CACHE_TTL_MS,
		fetcher: (signal) =>
			api.GET('/api/v1/admin/system/update', { signal }).then((res) => res.data ?? null)
	}));

	const activeTabError = $derived.by(() => {
		if (activeSection === 'api-keys') return adminApiKeysQuery.error;
		if (activeSection === 'servers') return adminSystemHealthQuery.error;
		return null;
	});

	const adminServersResponse = $derived(adminServersQuery.data ?? null);
	const adminServers = $derived(adminServersResponse?.servers ?? []);
	const showNotificationsTab = $derived(capabilitiesStore.notificationsEnabled);
	const hasServerPluginOrWebhookIntegration = $derived(
		serversStore.configuredServers.some((srv) => srv.serverType.toLowerCase() === 'silo') ||
			adminServers.some((srv) => srv.configured && srv.serverType.toLowerCase() === 'silo')
	);
	const hasCapabilityIntegrationServer = $derived(
		hasServerPluginOrWebhookIntegration ||
			(capabilitiesStore.mediaRequestsEnabled &&
				(serversStore.hasMediaRequestServer ||
					adminServers.some(
						(srv) => srv.configured && srv.capabilities?.supportsMediaRequests === true
					))) ||
			(capabilitiesStore.reportedIssuesEnabled &&
				(serversStore.hasReportedIssueServer ||
					adminServers.some(
						(srv) => srv.configured && srv.capabilities?.supportsReportedIssues === true
					)))
	);
	const hasIntegrationsTab = $derived(
		capabilitiesStore.seerrIntegrationEnabled || hasCapabilityIntegrationServer
	);
	const adminSubtitle = $derived.by(() => {
		const parts = ['media servers', 'API keys', 'guardrails'];
		if (showNotificationsTab) parts.push('notifications');
		parts.push('webhooks');
		if (hasIntegrationsTab) parts.push('integrations');
		parts.push('tasks', 'backups', 'and imports');
		return `Manage ${parts.join(', ')}`;
	});
	const hasEligibleHistoryExportServer = $derived(
		adminServers.some((srv) => isHistoryExportEligible(srv))
	);
	const importDefaultResolved = $derived(importSourceExplicit || adminServersQuery.hasLoaded);

	$effect(() => {
		if (!importSourceExplicit && adminServersQuery.hasLoaded) {
			importSource = hasEligibleHistoryExportServer ? 'server' : 'tautulli';
		}
	});

	let lastLiveServerSyncSignature = '';
	$effect(() => {
		if (
			!serversStore.loaded ||
			serversStore.stale ||
			!adminServersQuery.hasLoaded ||
			adminServersQuery.fetching
		) {
			return;
		}
		const liveServers = serversStore.servers;
		if (liveServers.length === 0) return;
		const liveSignature = liveServers
			.map((s) => `${s.id}:${s.configured}:${s.reachable}:${s.websocketState}`)
			.join('|');
		if (liveSignature === lastLiveServerSyncSignature) return;
		const adminById = new Map(adminServers.filter((s) => Boolean(s.id)).map((s) => [s.id!, s]));
		const drifted = liveServers.some((live) => {
			const current = adminById.get(live.id);
			if (!current) return false;
			return (
				current.configured !== live.configured ||
				current.reachable !== live.reachable ||
				current.websocketState !== live.websocketState
			);
		});
		if (drifted) {
			lastLiveServerSyncSignature = liveSignature;
			void adminServersQuery.refetch();
		}
	});

	function syncAdminUrl(nextUrl: string, mode: 'replace' | 'push' = 'replace') {
		if (typeof window === 'undefined') return;
		let state: App.PageState = {};
		try {
			state = page.state ?? {};
		} catch {
			// Router may be inactive in isolated unit tests
		}
		try {
			const nav = mode === 'push' ? pushState : replaceState;
			void Promise.resolve(nav(nextUrl, state)).catch(() => {});
		} catch {
			// Router may be inactive in isolated unit tests
		}
	}

	function mountAndLoadSection(section: AdminSectionId) {
		untrack(() => {
			if (!mountedSections[section]) {
				mountedSections[section] = true;
			}
		});
		void panels.load(section);
	}

	$effect(() => {
		if (legacyAccountsRedirect) return;
		if (activeSection === 'notifications' && !showNotificationsTab) {
			if (capabilitiesStore.loaded) {
				activeSection = 'servers';
				mountAndLoadSection('servers');
				if (typeof window !== 'undefined') {
					syncAdminUrl(`${window.location.pathname}#servers`);
				}
			}
			return;
		}
		if (activeSection === 'integrations' && !hasIntegrationsTab) {
			if (
				capabilitiesStore.loaded &&
				(adminServersQuery.hasLoaded || adminServersQuery.error != null)
			) {
				activeSection = 'servers';
				mountAndLoadSection('servers');
				if (typeof window !== 'undefined') {
					syncAdminUrl(`${window.location.pathname}#servers`);
				}
			}
			return;
		}
		mountAndLoadSection(activeSection);
	});

	$effect(() => {
		if (!showNotificationsTab && mountedSections.notifications) {
			mountedSections.notifications = false;
		}
		if (!hasIntegrationsTab && mountedSections.integrations) {
			mountedSections.integrations = false;
		}
	});

	$effect(() => {
		if (!pendingFocusInboundTab || activeSection !== 'webhooks' || !panels.webhooks.Component) return;
		pendingFocusInboundTab = false;
		void tick().then(() => {
			const inboundTab = document.getElementById('webhooks-tab-inbound');
			if (inboundTab && inboundTab.isConnected) {
				inboundTab.focus({ preventScroll: true });
			}
		});
	});

	let lastObservedAdminLocation = `${page.url.search}${page.url.hash}`;
	$effect(() => {
		const locationKey = `${page.url.search}${page.url.hash}`;
		if (locationKey === lastObservedAdminLocation) return;
		lastObservedAdminLocation = locationKey;
		const params = page.url.searchParams;
		const nextSection =
			parseAdminSection(params.get('section')) ??
			parseAdminSection(page.url.hash.replace(/^#/, ''));
		if (nextSection && nextSection !== activeSection) {
			animateTabPanel = true;
			activeSection = nextSection;
		}
		const nextSource = parseAdminImportSource(params.get('source'));
		if (nextSource) {
			importSourceExplicit = true;
			importSource = nextSource;
		}
		const nextServer = params.get('server')?.trim() || null;
		if (nextServer !== null) {
			importServerRef = nextServer;
		}
		const effectiveSection = nextSection ?? activeSection;
		if (effectiveSection === 'webhooks') {
			const nextDirection = parseWebhookDirection(params.get('direction')) ?? 'outbound';
			if (nextDirection !== webhookDirection) {
				webhookDirection = nextDirection;
			}
		} else {
			const nextDirection = parseWebhookDirection(params.get('direction'));
			if (nextDirection && nextDirection !== webhookDirection) {
				webhookDirection = nextDirection;
			}
		}
	});

	$effect(() => {
		if (activeSection === 'tasks') {
			return toastsStore.registerInlineScope('admin:tasks');
		}
		if (activeSection === 'backups') {
			return toastsStore.registerInlineScope('admin:backups');
		}
		if (activeSection === 'import') {
			return toastsStore.registerInlineScope(`import:${importSource}`);
		}
	});

	function selectSection(section: AdminSectionId, options: { history?: 'replace' | 'push' } = {}) {
		if (section !== activeSection) {
			animateTabPanel = true;
		}
		if (section !== 'webhooks') {
			pendingFocusInboundTab = false;
		}
		if (section === 'notifications' && !showNotificationsTab) {
			activeSection = 'servers';
			mountAndLoadSection('servers');
			return;
		}
		if (section === 'integrations' && !hasIntegrationsTab) {
			activeSection = 'servers';
			mountAndLoadSection('servers');
			return;
		}
		activeSection = section;
		mountAndLoadSection(section);
		if (typeof window === 'undefined') return;
		const nextUrl =
			section === 'import'
				? buildAdminImportUrl(importSource, importServerRef)
				: section === 'webhooks'
					? buildAdminWebhooksUrl(webhookDirection)
					: `${window.location.pathname}#${section}`;
		syncAdminUrl(nextUrl, options.history ?? 'replace');
	}

	function handleWebhookDirectionChange(next: 'outbound' | 'inbound') {
		webhookDirection = next;
		if (activeSection === 'webhooks') {
			syncAdminUrl(buildAdminWebhooksUrl(next));
		}
	}

	function focusInboundWebhooksTarget() {
		if (typeof document === 'undefined') return;
		const target =
			document.getElementById('webhooks-tab-inbound') ??
			document.getElementById('admin-tab-webhooks') ??
			document.getElementById('admin-mobile-section');
		if (target && target.isConnected) {
			target.focus({ preventScroll: true });
		}
	}

	function openInboundWebhooks(options?: InboundWebhookComposerPreset) {
		webhookDirection = 'inbound';
		const classifier = options?.presetClassifier?.trim() || undefined;
		pendingInboundPreset =
			classifier || options?.presetHmacScheme || options?.presetTopics?.length
				? {
						presetClassifier: classifier,
						presetHmacScheme: options?.presetHmacScheme,
						presetTopics: options?.presetTopics
					}
				: null;
		pendingFocusInboundTab = true;
		selectSection('webhooks', { history: 'push' });
		if (typeof window !== 'undefined' && typeof window.scrollTo === 'function') {
			window.scrollTo({ top: 0, behavior: prefersReducedMotion() ? 'auto' : 'smooth' });
		}
		void tick().then(() => {
			if (typeof document === 'undefined') return;
			const inboundTab = document.getElementById('webhooks-tab-inbound');
			if (inboundTab && inboundTab.isConnected) {
				pendingFocusInboundTab = false;
				inboundTab.focus({ preventScroll: true });
			} else {
				focusInboundWebhooksTarget();
			}
		});
	}

	let pendingServerAction = $state<{
		kind: 'edit' | 'reconnect';
		serverId: string;
		focusField?: 'externalUrl';
	} | null>(null);
	let pendingInboundPreset = $state<InboundWebhookComposerPreset | null>(null);

	function openIntegrationsTab() {
		selectSection('integrations', { history: 'push' });
	}

	function openServerEditFromIntegrations(serverId: string, focusField?: 'externalUrl') {
		pendingServerAction = { kind: 'edit', serverId, focusField };
		selectSection('servers', { history: 'push' });
	}

	function openServerReconnectFromIntegrations(serverId: string) {
		pendingServerAction = { kind: 'reconnect', serverId };
		selectSection('servers', { history: 'push' });
	}

	function openServerHistoryImport(serverRef: string) {
		importSourceExplicit = true;
		importSource = 'server';
		importServerRef = serverRef.trim() || null;
		selectSection('import', { history: 'push' });
	}

	async function invalidatePostImportQueries() {
		await Promise.all([
			invalidateMiruQueries(
				'history:',
				'stats:',
				'users:',
				'user:',
				'libraries:',
				'wrapped:',
				'highlights:',
				'live:recent:',
				'admin:console',
				'admin:guardrails',
				'admin:imports:sparse-count'
			),
			serversStore.refresh(true)
		]);
	}

	function handleGuardrailRuleUpdated(updated: GuardrailRuleDto) {
		adminGuardrailsQuery.setData((prev) =>
			prev
				? {
						...prev,
						rules: prev.rules.map((r) => (r.ruleType === updated.ruleType ? updated : r))
					}
				: prev
		);
	}

	onMount(() => {
		if (isLegacyAccountsUrl()) {
			void goto('/users', { replaceState: true });
			return;
		}
		const syncSection = () => {
			if (isLegacyAccountsUrl()) {
				void goto('/users', { replaceState: true });
				return;
			}
			activeSection = readSectionFromUrl();
			if (activeSection === 'webhooks') {
				webhookDirection = readWebhookDirectionFromUrl();
			}
			const urlSource = readAdminImportSourceFromUrl();
			if (urlSource) {
				importSourceExplicit = true;
				importSource = urlSource;
			}
			const urlServer = readAdminImportServerFromUrl();
			if (urlServer !== null) {
				importServerRef = urlServer;
			}
		};
		window.addEventListener('hashchange', syncSection);
		window.addEventListener('popstate', syncSection);
		return () => {
			window.removeEventListener('hashchange', syncSection);
			window.removeEventListener('popstate', syncSection);
		};
	});
</script>

{#snippet sectionSkeleton(srLabel: string)}
	<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
		<span class="sr-only">{srLabel}</span>
		<Skeleton class="h-4 w-40" />
		<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
		<Skeleton class="h-20 w-full rounded-lg" />
	</div>
{/snippet}

<svelte:head>
	<title>Admin · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader title="Admin" subtitle={adminSubtitle} />

	{#if activeTabError}
		<div
			transition:modalBanner={{ duration: 220 }}
			role="alert"
			class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			{activeTabError}
		</div>
	{/if}

	<div class="sticky top-14 z-20 -mx-4 bg-canvas px-4 py-2 md:top-0 md:mx-0 md:px-0">
		{#if isMobile.current}
			<div data-testid="admin-mobile-section-picker" class="flex items-center gap-2">
				<Select
					id="admin-mobile-section"
					ariaLabel="Admin sections"
					size="md"
					surface="surface"
					mobileTouchTarget
					icon={activeSectionOption?.icon}
					options={mobileSectionOptions}
					value={activeSection}
					onchange={selectSection}
				/>
			</div>
		{:else}
			<SegmentedControl
				role="tablist"
				idPrefix="admin"
				label="Admin sections"
				options={adminSections}
				value={activeSection}
				onchange={selectSection}
			/>
		{/if}
	</div>

	<div
		role={isMobile.current ? undefined : 'tabpanel'}
		id="admin-panel-servers"
		aria-labelledby={isMobile.current ? undefined : 'admin-tab-servers'}
		hidden={activeSection !== 'servers'}
		class={activeSection === 'servers'
			? animateTabPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if mountedSections.servers}
			{#if panels.servers.Component}
				{@const AdminServersPanel = panels.servers.Component}
				<AdminServersPanel
					serversResponse={adminServersResponse}
					serversLoading={adminServersQuery.loading}
					serversFetching={adminServersQuery.fetching}
					serversError={adminServersQuery.error}
					onRefetchServers={() => adminServersQuery.refetch()}
					health={adminSystemHealthQuery.data?.health ?? null}
					readiness={adminSystemHealthQuery.data?.readiness ?? null}
					systemUpdate={systemUpdateQuery.data ?? null}
					onOpenHistoryImport={openServerHistoryImport}
					onOpenIntegrations={hasIntegrationsTab ? openIntegrationsTab : undefined}
					{pendingServerAction}
					onConsumedServerAction={() => {
						pendingServerAction = null;
					}}
				/>
			{:else if panels.servers.error}
				<LazyLoadFallback
					variant="panel"
					label="Servers"
					error={panels.servers.error}
					onretry={() => void panels.servers.retry()}
				/>
			{:else}
				{@render sectionSkeleton('Loading Servers…')}
			{/if}
		{/if}
	</div>

	<div
		role={isMobile.current ? undefined : 'tabpanel'}
		id="admin-panel-api-keys"
		aria-labelledby={isMobile.current ? undefined : 'admin-tab-api-keys'}
		hidden={activeSection !== 'api-keys'}
		class={activeSection === 'api-keys'
			? animateTabPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if mountedSections['api-keys']}
			{#if panels['api-keys'].Component}
				{@const AdminApiKeysPanel = panels['api-keys'].Component}
				<AdminApiKeysPanel
					apiKeys={adminApiKeysQuery.data ?? []}
					loading={adminApiKeysQuery.loading}
					hasLoaded={adminApiKeysQuery.hasLoaded}
					onRefreshKeys={() => adminApiKeysQuery.refetch()}
				/>
			{:else if panels['api-keys'].error}
				<LazyLoadFallback
					variant="panel"
					label="API Keys"
					error={panels['api-keys'].error}
					onretry={() => void panels['api-keys'].retry()}
				/>
			{:else}
				{@render sectionSkeleton('Loading API Keys…')}
			{/if}
		{/if}
	</div>

	<div
		role={isMobile.current ? undefined : 'tabpanel'}
		id="admin-panel-guardrails"
		aria-labelledby={isMobile.current ? undefined : 'admin-tab-guardrails'}
		hidden={activeSection !== 'guardrails'}
		class={activeSection === 'guardrails'
			? animateTabPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if mountedSections.guardrails}
			{#if panels.guardrails.Component}
				{@const AdminGuardrailsPanel = panels.guardrails.Component}
				<AdminGuardrailsPanel
					guardrails={adminGuardrailsQuery.data?.rules ?? []}
					trackingIgnoredUserCount={adminGuardrailsQuery.data?.trackingIgnoredUserCount ?? 0}
					guardrailsError={adminGuardrailsQuery.error}
					loading={adminGuardrailsQuery.loading}
					enabled={!legacyAccountsRedirect && mountedSections.guardrails}
					onRuleUpdated={handleGuardrailRuleUpdated}
				/>
			{:else if panels.guardrails.error}
				<LazyLoadFallback
					variant="panel"
					label="Guardrails"
					error={panels.guardrails.error}
					onretry={() => void panels.guardrails.retry()}
				/>
			{:else}
				{@render sectionSkeleton('Loading Guardrails…')}
			{/if}
		{/if}
	</div>

	{#if mountedSections.import}
		{#if panels.import.Component}
			{@const AdminImportRouterPanel = panels.import.Component}
			<AdminImportRouterPanel
				active={activeSection === 'import'}
				{animateTabPanel}
				mobilePicker={isMobile.current}
				servers={adminServers}
				{importDefaultResolved}
				bind:importSource
				bind:importSourceExplicit
				bind:importServerRef
				onActivityChange={(active) => (anyImportActivity = active)}
				onNavigateToBackups={() => selectSection('backups')}
				onImportCompleted={invalidatePostImportQueries}
			/>
		{:else if panels.import.error}
			<div
				role={isMobile.current ? undefined : 'tabpanel'}
				id="admin-panel-import"
				aria-labelledby={isMobile.current ? undefined : 'admin-tab-import'}
				hidden={activeSection !== 'import'}
				class={activeSection === 'import' ? '' : 'hidden'}
			>
				<LazyLoadFallback
					variant="panel"
					label="Import & Cleanup"
					error={panels.import.error}
					onretry={() => void panels.import.retry()}
				/>
			</div>
		{:else}
			<div
				role={isMobile.current ? undefined : 'tabpanel'}
				id="admin-panel-import"
				aria-labelledby={isMobile.current ? undefined : 'admin-tab-import'}
				hidden={activeSection !== 'import'}
				class={activeSection === 'import' ? '' : 'hidden'}
			>
				{@render sectionSkeleton('Loading Import & Cleanup…')}
			</div>
		{/if}
	{:else}
		<div
			role={isMobile.current ? undefined : 'tabpanel'}
			id="admin-panel-import"
			aria-labelledby={isMobile.current ? undefined : 'admin-tab-import'}
			hidden
			class="hidden"
		></div>
	{/if}

	{#if activeSection === 'notifications' && !showNotificationsTab}
		{@render sectionSkeleton('Loading Notification Policy…')}
	{/if}

	{#if showNotificationsTab}
		<div
			role={isMobile.current ? undefined : 'tabpanel'}
			id="admin-panel-notifications"
			aria-labelledby={isMobile.current ? undefined : 'admin-tab-notifications'}
			hidden={activeSection !== 'notifications'}
			class={activeSection === 'notifications'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-5'
					: 'flex flex-col gap-5'
				: 'hidden'}
		>
			{#if mountedSections.notifications}
				{#if panels.notifications.Component}
					{@const AdminNotificationsPanel = panels.notifications.Component}
					<AdminNotificationsPanel />
				{:else if panels.notifications.error}
					<LazyLoadFallback
						variant="panel"
						label="Notifications"
						error={panels.notifications.error}
						onretry={() => void panels.notifications.retry()}
					/>
				{:else}
					{@render sectionSkeleton('Loading Notification Policy…')}
				{/if}
			{/if}
		</div>
	{/if}

	<div
		role={isMobile.current ? undefined : 'tabpanel'}
		id="admin-panel-webhooks"
		aria-labelledby={isMobile.current ? undefined : 'admin-tab-webhooks'}
		hidden={activeSection !== 'webhooks'}
		class={activeSection === 'webhooks'
			? animateTabPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if mountedSections.webhooks}
			{#if panels.webhooks.Component}
				{@const WebhooksPanel = panels.webhooks.Component}
				<WebhooksPanel
					servers={adminServers}
					direction={webhookDirection}
					onDirectionChange={handleWebhookDirectionChange}
					onOpenIntegrations={hasIntegrationsTab ? openIntegrationsTab : undefined}
					pendingInboundPreset={pendingInboundPreset}
					onConsumedInboundPreset={() => {
						pendingInboundPreset = null;
					}}
				/>
			{:else if panels.webhooks.error}
				<LazyLoadFallback
					variant="panel"
					label="Webhooks"
					error={panels.webhooks.error}
					onretry={() => void panels.webhooks.retry()}
				/>
			{:else}
				{@render sectionSkeleton('Loading Webhooks…')}
			{/if}
		{/if}
	</div>

	{#if activeSection === 'integrations' && !hasIntegrationsTab}
		{@render sectionSkeleton('Loading Integrations…')}
	{/if}

	{#if hasIntegrationsTab}
		<div
			role={isMobile.current ? undefined : 'tabpanel'}
			id="admin-panel-integrations"
			aria-labelledby={isMobile.current ? undefined : 'admin-tab-integrations'}
			hidden={activeSection !== 'integrations'}
			class={activeSection === 'integrations'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-5'
					: 'flex flex-col gap-5'
				: 'hidden'}
		>
			{#if mountedSections.integrations}
				{#if panels.integrations.Component}
					{@const IntegrationsPanel = panels.integrations.Component}
					<IntegrationsPanel
						seerrIntegrationEnabled={capabilitiesStore.seerrIntegrationEnabled}
						showMediaServerIntegrations={hasCapabilityIntegrationServer}
						onOpenTasks={() => selectSection('tasks', { history: 'push' })}
						onOpenServers={() => selectSection('servers', { history: 'push' })}
						onEditServer={openServerEditFromIntegrations}
						onReconnectServer={openServerReconnectFromIntegrations}
						onOpenInboundWebhooks={openInboundWebhooks}
					/>
				{:else if panels.integrations.error}
					<LazyLoadFallback
						variant="panel"
						label="Integrations"
						error={panels.integrations.error}
						onretry={() => void panels.integrations.retry()}
					/>
				{:else}
					{@render sectionSkeleton('Loading Integrations…')}
				{/if}
			{/if}
		</div>
	{/if}

	<div
		role={isMobile.current ? undefined : 'tabpanel'}
		id="admin-panel-tasks"
		aria-labelledby={isMobile.current ? undefined : 'admin-tab-tasks'}
		hidden={activeSection !== 'tasks'}
		class={activeSection === 'tasks'
			? animateTabPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if mountedSections.tasks}
			{#if panels.tasks.Component}
				{@const ScheduledTasksPanel = panels.tasks.Component}
				<ScheduledTasksPanel />
			{:else if panels.tasks.error}
				<LazyLoadFallback
					variant="panel"
					label="Scheduled Tasks"
					error={panels.tasks.error}
					onretry={() => void panels.tasks.retry()}
				/>
			{:else}
				{@render sectionSkeleton('Loading Scheduled Tasks…')}
			{/if}
		{/if}
	</div>

	<div
		role={isMobile.current ? undefined : 'tabpanel'}
		id="admin-panel-backups"
		aria-labelledby={isMobile.current ? undefined : 'admin-tab-backups'}
		hidden={activeSection !== 'backups'}
		class={activeSection === 'backups'
			? animateTabPanel
				? 'animate-panel-in flex flex-col gap-5'
				: 'flex flex-col gap-5'
			: 'hidden'}
	>
		{#if mountedSections.backups}
			{#if panels.backups.Component}
				{@const BackupsPanel = panels.backups.Component}
				<BackupsPanel />
			{:else if panels.backups.error}
				<LazyLoadFallback
					variant="panel"
					label="Database Backups"
					error={panels.backups.error}
					onretry={() => void panels.backups.retry()}
				/>
			{:else}
				{@render sectionSkeleton('Loading Database Backups…')}
			{/if}
		{/if}
	</div>
</div>
