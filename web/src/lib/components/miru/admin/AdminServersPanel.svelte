<script lang="ts" module>
	const loadAddServerModal = () => import('$components/miru/AddServerModal.svelte');
</script>

<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Info from '@lucide/svelte/icons/info';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import X from '@lucide/svelte/icons/x';
	import type {
		AdminServersResponse,
		AdminServerStatusDto,
		HealthResponse,
		ReadinessResponse,
		SystemUpdateStatusResponse,
		UpdateExcludedLibrariesResponse
	} from '$api/types';
	import type { AddServerMode } from '$components/miru/AddServerModal.svelte';
	import ExcludedLibrariesModal from '$components/miru/ExcludedLibrariesModal.svelte';
	import LibraryBundlesPanel from '$components/miru/LibraryBundlesPanel.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { formatCount } from '$lib/format/numbers';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { modalBanner } from '$lib/motion';
	import { isBuiltInProvider } from '$lib/providers/registry';
	import { invalidateMiruQueries } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import AdminServerEditModal from './AdminServerEditModal.svelte';
	import AdminServerLifecycleModals from './AdminServerLifecycleModals.svelte';
	import AdminServerRow, { isEnvManagedServer } from './AdminServerRow.svelte';
	import AdminSystemStatusCard from './AdminSystemStatusCard.svelte';

	export type PendingAdminServerAction = {
		kind: 'edit' | 'reconnect';
		serverId: string;
		focusField?: 'externalUrl';
	};

	type Props = {
		serversResponse: AdminServersResponse | null;
		serversLoading: boolean;
		serversFetching: boolean;
		serversError: string | null;
		onRefetchServers: () => Promise<unknown>;
		health: HealthResponse | null;
		readiness: ReadinessResponse | null;
		systemUpdate: SystemUpdateStatusResponse | null;
		onOpenHistoryImport: (serverRef: string) => void;
		onOpenIntegrations?: () => void;
		pendingServerAction?: PendingAdminServerAction | null;
		onConsumedServerAction?: () => void;
	};

	let {
		serversResponse,
		serversLoading,
		serversFetching,
		serversError,
		onRefetchServers,
		health,
		readiness,
		systemUpdate,
		onOpenHistoryImport,
		onOpenIntegrations,
		pendingServerAction = null,
		onConsumedServerAction
	}: Props = $props();

	const addServerModal = createLazyComponent(loadAddServerModal);

	let serverNotice = $state<string | null>(null);
	let selfLinkingWarning = $state<string | null>(null);
	let pendingServerNotice = $state<string | null>(null);
	let copiedTautulliServerId = $state<string | null>(null);

	let addServerOpen = $state(false);
	let addServerMode = $state<AddServerMode>({ kind: 'add' });

	let editServerTarget = $state<AdminServerStatusDto | null>(null);
	let editServerFocusSelector = $state<string>('#edit-server-name-input');
	let editServerOpen = $state(false);

	let disconnectTarget = $state<AdminServerStatusDto | null>(null);
	let disconnectOpen = $state(false);

	let removeTarget = $state<AdminServerStatusDto | null>(null);
	let removeOpen = $state(false);

	let librariesTarget = $state<AdminServerStatusDto | null>(null);
	let librariesModalOpen = $state(false);

	$effect(() => {
		if (addServerOpen) {
			void addServerModal.load();
		}
	});

	$effect(() => {
		const action = pendingServerAction;
		if (!action || adminServers.length === 0) return;
		const matched = adminServers.find((srv) => srv.id === action.serverId);
		if (!matched) return;
		if (action.kind === 'edit') {
			editServerTarget = matched;
			editServerFocusSelector =
				action.focusField === 'externalUrl'
					? '#edit-external-url-input'
					: '#edit-server-name-input';
			editServerOpen = true;
		} else {
			openReconnectServerModal(matched);
		}
		onConsumedServerAction?.();
	});

	const adminServers = $derived(serversResponse?.servers ?? []);
	const libraryCapableAdminServers = $derived(
		adminServers.filter((s) => s.capabilities?.supportsLibraries !== false)
	);
	const maxServers = $derived(serversResponse?.maxServers ?? 10);
	const activeServerCount = $derived(
		serversResponse?.activeCount ?? adminServers.filter((srv) => srv.configured).length
	);
	const atServerLimit = $derived(activeServerCount >= maxServers);
	const encryptionKeyConfigured = $derived(serversResponse?.encryptionKeyConfigured ?? true);
	const envManagedServers = $derived(adminServers.filter((srv) => isEnvManagedServer(srv)));
	const hasConfiguredUiServer = $derived(
		adminServers.some((srv) => srv.configured && !isEnvManagedServer(srv))
	);
	const availableProviders = $derived(serversResponse?.availableProviders ?? []);
	const hasExtraProviders = $derived(
		availableProviders.some((p) => !isBuiltInProvider(p.serverType))
	);
	const showEmptyServersState = $derived(Boolean(serversResponse && adminServers.length === 0));
	const addServerDisabledReason = $derived(
		serversLoading
			? 'Loading media server configuration'
			: !serversResponse
				? 'Media server configuration unavailable'
				: !encryptionKeyConfigured
					? 'MIRU_ENCRYPTION_KEY must be configured (>= 32 characters)'
					: atServerLimit
						? `Miru monitors up to ${maxServers} servers`
						: undefined
	);
	const highlightBundlesPanel = $derived(
		typeof window !== 'undefined' &&
			new URLSearchParams(window.location.search).get('manage') === 'bundles'
	);

	function openAddServerModal() {
		serverNotice = null;
		selfLinkingWarning = null;
		pendingServerNotice = null;
		addServerMode = { kind: 'add' };
		addServerOpen = true;
	}

	function openReconnectServerModal(srv: AdminServerStatusDto) {
		serverNotice = null;
		selfLinkingWarning = null;
		pendingServerNotice = null;
		addServerMode = { kind: 'reconnect', server: srv };
		addServerOpen = true;
	}

	async function handleServerConnected(notice: string) {
		if (addServerOpen) {
			pendingServerNotice = notice;
		} else {
			serverNotice = notice;
		}
		void streamsStore.refresh();
		await Promise.all([
			serversStore.refresh(true),
			invalidateMiruQueries(
				'libraries:',
				'admin:console',
				'admin:guardrails',
				'admin:bundles',
				'admin:server-libraries:',
				'admin:integrations:servers',
				'admin:requests:',
				'admin:issues:'
			)
		]);
	}

	async function copyTautulliBasePath(srv: AdminServerStatusDto) {
		if (!srv.tautulliBasePath) return;
		const ok = await copyToClipboard(srv.tautulliBasePath);
		if (ok) {
			copiedTautulliServerId = srv.id ?? srv.slug ?? srv.name;
		}
	}

	function openManageLibrariesModal(srv: AdminServerStatusDto) {
		librariesTarget = srv;
		librariesModalOpen = true;
	}

	async function handleExcludedLibrariesSaved(result: UpdateExcludedLibrariesResponse) {
		const excludedCount = result.libraries.filter((lib) => lib.excluded).length;
		const details: string[] = [];
		details.push(
			excludedCount === 0
				? 'all libraries monitored'
				: formatCount(excludedCount, 'library excluded', 'libraries excluded')
		);
		if (result.discardedStreamCount > 0) {
			details.push(
				`stopped tracking ${formatCount(result.discardedStreamCount, 'active stream', 'active streams')}`
			);
		}
		if (result.reEnabledSectionKeys.length > 0) {
			const reEnabledTitles = result.reEnabledSectionKeys
				.map((key) => result.libraries.find((lib) => lib.sectionKey === key)?.title ?? key)
				.slice(0, 3)
				.join(', ');
			details.push(`syncing re-enabled ${reEnabledTitles} in background`);
		}
		serverNotice = `Updated libraries for '${result.serverName}' (${details.join(' · ')}).`;
		await Promise.all([
			serversStore.refresh(true),
			streamsStore.refresh(),
			invalidateMiruQueries(
				'libraries:',
				'admin:console',
				'admin:guardrails',
				'admin:bundles',
				'admin:server-libraries:',
				'admin:integrations:servers',
				'admin:requests:',
				'admin:issues:'
			)
		]);
	}
</script>

<!-- Media Servers & Readiness -->
<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
	<div class="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-3.5">
		<div class="flex flex-wrap items-center gap-2">
			<Server class="h-4 w-4 shrink-0 text-fg-secondary" />
			<h2 class="font-heading text-sm font-semibold text-fg-primary">
				Media Servers &amp; Readiness
			</h2>
			{#if serversResponse}
				<Tag tone={atServerLimit ? 'warning' : 'neutral'} mono>
					{activeServerCount}/{maxServers} active
				</Tag>
			{:else if serversLoading}
				<Skeleton inline rounded="md" class="h-5 w-20" />
			{/if}
		</div>
		{#if !showEmptyServersState}
			<Button
				variant="primary"
				size="sm"
				disabled={!serversResponse || !encryptionKeyConfigured || atServerLimit}
				title={addServerDisabledReason}
				onclick={openAddServerModal}
			>
				<Plus class="h-3.5 w-3.5" />
				Add Server
			</Button>
		{/if}
	</div>

	{#if serversError && adminServers.length > 0}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="admin-servers-error"
			class="flex flex-wrap items-center justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
		>
			<div class="flex min-w-0 items-start gap-2">
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
				<p class="min-w-0 leading-relaxed break-words">{serversError}</p>
			</div>
			<Button
				variant="outline"
				size="sm"
				disabled={serversFetching}
				onclick={() => void onRefetchServers()}
			>
				<RefreshCw class={cn('h-3.5 w-3.5', serversFetching && 'animate-spin')} />
				Retry
			</Button>
		</div>
	{/if}

	{#if serverNotice}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="status"
			class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
		>
			<p class="leading-relaxed">{serverNotice}</p>
			<button
				type="button"
				aria-label="Dismiss server notice"
				onclick={() => (serverNotice = null)}
				class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if selfLinkingWarning}
		<div
			transition:modalBanner={{ duration: 220, slideY: 0 }}
			role="alert"
			data-testid="self-linking-warning-banner"
			class="flex items-start justify-between gap-3 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary"
		>
			<div class="flex min-w-0 items-start gap-2">
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<p class="leading-relaxed text-pretty">{selfLinkingWarning}</p>
			</div>
			<button
				type="button"
				aria-label="Dismiss self-linking warning"
				onclick={() => (selfLinkingWarning = null)}
				class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded text-warning/80 hover:text-warning focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-focus-ring sm:h-7 sm:w-7"
			>
				<X class="h-3.5 w-3.5" aria-hidden="true" />
			</button>
		</div>
	{/if}

	{#if serversResponse}
		{#if atServerLimit}
			<div
				role="note"
				data-testid="server-limit-banner"
				class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
				<div>
					<p class="font-heading font-semibold text-warning">
						Server limit reached — Miru monitors up to {maxServers} {maxServers === 1 ? 'server' : 'servers'}
					</p>
					<p class="mt-0.5 text-xs text-pretty">
						Disconnect an active server or raise <code class="font-mono text-fg-primary">MIRU_MAX_MEDIA_SERVERS</code> before adding another.
					</p>
				</div>
			</div>
		{/if}

		{#if envManagedServers.length > 0}
			<div
				role="note"
				data-testid="env-managed-servers-banner"
				class="flex items-start gap-2.5 border-b border-border bg-elevated/50 px-4 py-2.5 text-xs text-fg-secondary"
			>
				<Info class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted" aria-hidden="true" />
				<div class="space-y-1">
					<p class="font-heading font-semibold text-fg-primary">
						Environment-managed server configuration active (MEDIA_SERVER_*)
					</p>
					<p class="text-xs text-pretty">
						Connection settings declared via <code class="font-mono text-fg-primary">MEDIA_SERVER_&lt;KEY&gt;_*</code> are env-managed and read-only in the Admin UI. Monitoring policies (such as excluded libraries) can still be configured here.
					</p>
					{#if !encryptionKeyConfigured && (!atServerLimit || hasConfiguredUiServer)}
						<p data-testid="encryption-key-note" class="text-xs text-pretty text-fg-muted">
							<code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> is not configured — declarative servers do not require one; set it (at least 32 characters) only if you want to
							{#if !atServerLimit}
								connect additional servers from the Admin UI.
							{:else}
								reconnect UI-managed servers.
							{/if}
						</p>
					{/if}
				</div>
			</div>
		{:else if !encryptionKeyConfigured}
			<div
				role="note"
				data-testid="encryption-key-banner"
				class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<div>
					<p class="font-heading font-semibold text-warning">MIRU_ENCRYPTION_KEY is not configured</p>
					<p class="mt-0.5 text-xs text-pretty">
						Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (at least 32 characters) in your environment to save media server credentials encrypted at rest.
					</p>
				</div>
			</div>
		{/if}
	{/if}

	{#if adminServers.length > 0}
		<div class="divide-y divide-border">
			{#each adminServers as srv (srv.id ?? `${srv.serverType}:${srv.envKey ?? srv.name}`)}
				<AdminServerRow
					server={srv}
					{availableProviders}
					{encryptionKeyConfigured}
					{atServerLimit}
					{maxServers}
					{copiedTautulliServerId}
					onCopyTautulliBasePath={(target) => void copyTautulliBasePath(target)}
					onReconnect={openReconnectServerModal}
					onManageLibraries={openManageLibrariesModal}
					onOpenIntegrations={onOpenIntegrations ? () => onOpenIntegrations() : undefined}
					onEdit={(target) => {
						editServerTarget = target;
						editServerFocusSelector = '#edit-server-name-input';
						editServerOpen = true;
					}}
					onDisconnect={(target) => {
						disconnectTarget = target;
						disconnectOpen = true;
					}}
					onRemove={(target) => {
						removeTarget = target;
						removeOpen = true;
					}}
				/>
			{/each}
		</div>
	{:else if serversResponse}
		<div class="p-4">
			<EmptyState
				compact
				icon={Server}
				title="No media servers connected yet"
				description={hasExtraProviders
					? 'Connect a Plex, Jellyfin, Silo, music, or live TV server to start monitoring streams and playback history.'
					: 'Connect a Plex, Jellyfin, or Silo server using OAuth, Quick Connect, or an API key / token.'}
			>
				<div class="mt-2">
					<Button
						variant="primary"
						size="sm"
						disabled={!encryptionKeyConfigured || atServerLimit}
						title={addServerDisabledReason}
						onclick={openAddServerModal}
					>
						<Plus class="h-3.5 w-3.5" />
						Add Server
					</Button>
				</div>
			</EmptyState>
		</div>
	{:else if serversLoading}
		{@const skeletonRowCount = Math.min(Math.max(serversStore.servers.length, 2), 4)}
		<div role="status" aria-busy="true" data-testid="admin-servers-skeleton">
			<span class="sr-only">Checking media server connections…</span>
			<div aria-hidden="true" class="relative h-0.5 w-full overflow-hidden bg-elevated">
				<div
					class="h-full w-2/5 rounded-full bg-accent/80 animate-indeterminate motion-reduce:w-full motion-reduce:opacity-55"
				></div>
			</div>
			<div class="divide-y divide-border" aria-hidden="true">
				{#each Array.from({ length: skeletonRowCount }, (_, idx) => idx) as idx (idx)}
					{@const nameWidthClass = idx % 3 === 0 ? 'w-28' : idx % 3 === 1 ? 'w-36' : 'w-24'}
					{@const slugWidthClass = idx % 3 === 0 ? 'w-20' : idx % 3 === 1 ? 'w-16' : 'w-24'}
					{@const urlWidthClass = idx % 3 === 0 ? 'w-60' : idx % 3 === 1 ? 'w-44' : 'w-52'}
					<div
						data-testid="admin-server-skeleton-row"
						class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between"
					>
						<div class="min-w-0 flex-1 space-y-2">
							<div class="flex flex-wrap items-center gap-1.5">
								<Skeleton class={cn('h-4', nameWidthClass)} />
								<Skeleton tone="muted" rounded="md" class={cn('h-5', slugWidthClass)} />
								<Skeleton tone="muted" rounded="md" class="h-5 w-14" />
								<Skeleton rounded="full" class="h-5 w-20 opacity-80" />
								<Skeleton rounded="full" class="h-5 w-24 opacity-80" />
							</div>
							<Skeleton tone="muted" class={cn('h-3.5 max-w-full', urlWidthClass)} />
						</div>
						<div class="flex shrink-0 items-center gap-1.5">
							<Skeleton tone="muted" rounded="lg" class="h-8 w-28" />
							<Skeleton tone="muted" rounded="lg" class="h-8 w-8" />
						</div>
					</div>
				{/each}
			</div>
		</div>
	{:else if serversError}
		<div
			role="alert"
			data-testid="admin-servers-error"
			class="flex flex-col items-start justify-between gap-3 px-4 py-4 sm:flex-row sm:items-center"
		>
			<div class="flex min-w-0 items-start gap-2.5">
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0 text-danger" />
				<div class="min-w-0">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						Unable to load media servers
					</p>
					<p class="mt-0.5 text-xs leading-relaxed text-pretty break-words text-fg-secondary">
						{serversError}
					</p>
				</div>
			</div>
			<Button
				variant="outline"
				size="sm"
				disabled={serversFetching}
				onclick={() => void onRefetchServers()}
			>
				<RefreshCw class={cn('h-3.5 w-3.5', serversFetching && 'animate-spin')} />
				Retry
			</Button>
		</div>
	{/if}
</section>

<!-- Cross-Server Library Bundles -->
{#if libraryCapableAdminServers.length >= 2}
	<LibraryBundlesPanel servers={adminServers} highlighted={highlightBundlesPanel} />
{/if}

<!-- System Health (/readyz & /healthz) & Release Notes -->
<AdminSystemStatusCard {health} {readiness} {systemUpdate} />

<!-- Add / Reconnect Media Server Modal -->
{#if addServerModal.Component}
	{@const AddServerModal = addServerModal.Component}
	<AddServerModal
		bind:open={addServerOpen}
		mode={addServerMode}
		existingServers={adminServers}
		availableProviders={serversResponse?.availableProviders}
		{maxServers}
		activeCount={activeServerCount}
		onOpenChange={(nextOpen) => {
			addServerOpen = nextOpen;
			if (!nextOpen && pendingServerNotice) {
				serverNotice = pendingServerNotice;
				pendingServerNotice = null;
			}
		}}
		onConnected={handleServerConnected}
		{onOpenHistoryImport}
		{onOpenIntegrations}
	/>
{:else if addServerOpen && addServerModal.error}
	<LazyLoadFallback
		variant="floating"
		label="server setup modal"
		error={addServerModal.error}
		onretry={() => void addServerModal.retry()}
		ondismiss={() => {
			addServerOpen = false;
			addServerModal.reset();
		}}
	/>
{/if}

<AdminServerEditModal
	open={editServerOpen}
	target={editServerTarget}
	allServers={adminServers}
	initialFocusSelector={editServerFocusSelector}
	onOpenChange={(v) => (editServerOpen = v)}
	onClosed={() => {
		editServerTarget = null;
		editServerFocusSelector = '#edit-server-name-input';
	}}
	onSaved={(notice, warning) => {
		serverNotice = notice;
		selfLinkingWarning = warning ?? null;
	}}
/>

<AdminServerLifecycleModals
	{disconnectOpen}
	{disconnectTarget}
	onDisconnectOpenChange={(v) => (disconnectOpen = v)}
	onDisconnectClosed={() => (disconnectTarget = null)}
	{removeOpen}
	{removeTarget}
	onRemoveOpenChange={(v) => (removeOpen = v)}
	onRemoveClosed={() => (removeTarget = null)}
	onCompleted={(notice) => (serverNotice = notice)}
/>

<ExcludedLibrariesModal
	open={librariesModalOpen}
	server={librariesTarget}
	onOpenChange={(next) => {
		librariesModalOpen = next;
	}}
	onOpenChangeComplete={(next) => {
		if (!next && !librariesModalOpen) librariesTarget = null;
	}}
	onSaved={handleExcludedLibrariesSaved}
/>
