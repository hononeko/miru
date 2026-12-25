<script lang="ts" module>
	const loadAddServerModal = () => import('$components/miru/AddServerModal.svelte');
</script>

<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowUpCircle from '@lucide/svelte/icons/arrow-up-circle';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import FolderCog from '@lucide/svelte/icons/folder-cog';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Pencil from '@lucide/svelte/icons/pencil';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Unplug from '@lucide/svelte/icons/unplug';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServersResponse,
		AdminServerStatusDto,
		DisconnectServerResponse,
		HealthResponse,
		PlexCredentialSource,
		ReadinessResponse,
		RemoveServerResponse,
		SystemUpdateStatusResponse,
		UpdateExcludedLibrariesResponse
	} from '$api/types';
	import type { AddServerMode } from '$components/miru/AddServerModal.svelte';
	import ExcludedLibrariesModal from '$components/miru/ExcludedLibrariesModal.svelte';
	import LibraryBundlesPanel from '$components/miru/LibraryBundlesPanel.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { formatTimestamp } from '$lib/format/datetime';
	import { formatCount } from '$lib/format/numbers';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { modalBanner } from '$lib/motion';
	import {
		getProviderConnectLabel,
		getProviderDisconnectNote,
		getProviderPlaceholders,
		isBuiltInProvider,
		normalizeProviderType,
		type ServerOnboardingMethod,
		type ServerProviderType
	} from '$lib/providers/registry';
	import { invalidateMiruQueries } from '$lib/query/createMiruQuery.svelte';
	import { parseReleaseNotes, type ReleaseNoteInline } from '$lib/releaseNotes';
	import { clearRouteCache } from '$lib/routeCache';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn, safeHttpUrl } from '$lib/utils';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';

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
		onOpenHistoryImport
	}: Props = $props();

	const addServerModal = createLazyComponent(loadAddServerModal);

	let releaseNotesOpen = $state(false);
	let serverNotice = $state<string | null>(null);
	let pendingServerNotice = $state<string | null>(null);
	let copiedTautulliServerId = $state<string | null>(null);

	let addServerOpen = $state(false);
	let addServerMode = $state<AddServerMode>({ kind: 'add' });

	let editServerTarget = $state<AdminServerStatusDto | null>(null);
	let editServerOpen = $state(false);
	let editServerNameInput = $state('');
	let editServerExternalUrlInput = $state('');
	let editServerSlugInput = $state('');
	let editServerSubmitting = $state(false);
	let editServerError = $state<string | null>(null);

	let disconnectTarget = $state<AdminServerStatusDto | null>(null);
	let disconnectOpen = $state(false);
	let disconnectSubmitting = $state(false);
	let disconnectError = $state<string | null>(null);

	let removeTarget = $state<AdminServerStatusDto | null>(null);
	let removeOpen = $state(false);
	let removeConfirmName = $state('');
	let removeSubmitting = $state(false);
	let removeError = $state<string | null>(null);

	let librariesTarget = $state<AdminServerStatusDto | null>(null);
	let librariesModalOpen = $state(false);

	$effect(() => {
		if (addServerOpen) {
			void addServerModal.load();
		}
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
	const availableProviders = $derived(serversResponse?.availableProviders ?? []);
	const hasExtraProviders = $derived(
		availableProviders.some((p) => !isBuiltInProvider(p.serverType))
	);

	const highlightBundlesPanel = $derived(
		typeof window !== 'undefined' &&
			new URLSearchParams(window.location.search).get('manage') === 'bundles'
	);

	const latestRelease = $derived(
		systemUpdate?.updateAvailable ? (systemUpdate.latestRelease ?? null) : null
	);
	const releaseNotesBlocks = $derived(
		releaseNotesOpen && latestRelease ? parseReleaseNotes(latestRelease.body) : []
	);
	const releaseSheetDescription = $derived.by(() => {
		if (!latestRelease) return undefined;
		const installed = health?.version ?? systemUpdate?.currentVersion;
		const parts: string[] = [];
		if (installed) parts.push(`Installed v${installed}`);
		if (latestRelease.publishedAtMs != null) {
			parts.push(`Released ${formatTimestamp(latestRelease.publishedAtMs, preferencesStore.prefs)}`);
		}
		return parts.length > 0 ? parts.join(' · ') : undefined;
	});
	const releaseGitHubHref = $derived(
		safeHttpUrl(latestRelease?.htmlUrl) ?? 'https://github.com/hononeko/miru/releases'
	);

	const editServerSiblingSlugs = $derived.by(() => {
		const targetId = editServerTarget?.id ?? null;
		const slugs = new Set<string>();
		for (const srv of adminServers) {
			if (srv.slug && srv.id !== targetId) {
				slugs.add(srv.slug.trim().toLowerCase());
			}
		}
		return slugs;
	});

	const editServerNameValidationError = $derived.by(() => {
		if (!editServerTarget) return null;
		const raw = editServerNameInput;
		const trimmed = raw.trim();
		if (trimmed.length === 0) return 'Server name is required.';
		if (trimmed.length > 128) return 'Server name must be 128 characters or fewer.';
		for (let i = 0; i < raw.length; i += 1) {
			const code = raw.charCodeAt(i);
			if (code < 0x20 || code === 0x7f) {
				return 'Server name cannot contain control characters.';
			}
		}
		return null;
	});

	const editServerSlugValidationError = $derived(
		editServerTarget
			? validateServerSlug(editServerSlugInput, {
					required: Boolean(editServerTarget.slug),
					existingSlugs: editServerSiblingSlugs
				})
			: null
	);

	const canConfirmRemove = $derived(
		removeTarget !== null && removeConfirmName.trim() === removeTarget.name
	);

	function isEnvManagedServer(server: AdminServerStatusDto): boolean {
		return server.envManaged || server.credentialSource === 'ENV_OVERRIDE';
	}

	function canReconnectServer(srv: AdminServerStatusDto): boolean {
		const type = normalizeProviderType(srv.serverType);
		if (isBuiltInProvider(type)) return true;
		return availableProviders.some((p) => normalizeProviderType(p.serverType) === type);
	}

	function reconnectButtonLabel(srv: AdminServerStatusDto): string {
		return getProviderConnectLabel(srv.serverType, srv.configured, availableProviders);
	}

	function credentialSourceLabel(source: PlexCredentialSource): string {
		switch (source) {
			case 'ENV_OVERRIDE':
				return 'Managed by config';
			case 'STORED_ENCRYPTED':
				return 'Encrypted';
			case 'NOT_CONFIGURED':
				return 'Not configured';
		}
	}

	function formatCheckLabel(name: string, status: string): string {
		const titleName = name.charAt(0).toUpperCase() + name.slice(1).toLowerCase();
		const titleStatus = status.charAt(0).toUpperCase() + status.slice(1).toLowerCase();
		return `${titleName} · ${titleStatus}`;
	}

	function websocketReadinessBadge(server: AdminServerStatusDto): {
		tone: 'success' | 'warning' | 'danger' | 'accent' | 'neutral';
		label: string;
	} | null {
		if (!server.configured) return null;
		if (server.capabilities?.supportsRealtime === false) {
			return { tone: 'neutral', label: 'Polling only' };
		}
		if (!server.websocketEnabled) return { tone: 'neutral', label: 'Polling only' };
		const st = server.websocketState.toUpperCase();
		if (st === 'CONNECTED') return { tone: 'success', label: 'Live updates' };
		if (st === 'CONNECTING' || st === 'RECONNECTING') {
			const isInitialOrHealthyHandshake =
				(!server.reachable && server.lastCheckedAtMs == null) ||
				(server.reachable && st === 'CONNECTING');
			return {
				tone: isInitialOrHealthyHandshake ? 'accent' : 'warning',
				label: st === 'CONNECTING' ? 'Connecting live' : 'Reconnecting live'
			};
		}
		if (st === 'BACKOFF') return { tone: 'danger', label: 'Retry paused' };
		return { tone: 'neutral', label: 'Live paused' };
	}

	function serverConnectionBadge(server: AdminServerStatusDto): {
		tone: 'success' | 'warning' | 'accent' | 'neutral';
		label: string;
	} {
		if (server.reachable) return { tone: 'success', label: 'Connected' };
		if (server.configured && server.lastCheckedAtMs == null) {
			return { tone: 'accent', label: 'Checking…' };
		}
		if (server.configured) return { tone: 'warning', label: 'Unreachable' };
		if (server.id !== null && server.id !== undefined) {
			return { tone: 'neutral', label: 'Disconnected' };
		}
		return { tone: 'neutral', label: 'Not configured' };
	}

	function serverConnectingState(server: AdminServerStatusDto): {
		label: string;
		ariaLabel: string;
		barTone: 'accent' | 'warning';
	} | null {
		if (!server.configured) return null;
		if (!server.reachable && server.lastCheckedAtMs == null) {
			return {
				label: server.statusMessage?.trim() || 'Checking connectivity…',
				ariaLabel: `Checking connection to ${server.name}`,
				barTone: 'accent'
			};
		}
		const ws = server.websocketState.toUpperCase();
		if (
			server.capabilities?.supportsRealtime !== false &&
			server.websocketEnabled &&
			(ws === 'CONNECTING' || ws === 'RECONNECTING')
		) {
			return {
				label: server.reachable
					? 'Connecting live updates…'
					: server.statusMessage?.trim() || 'Attempting to reconnect…',
				ariaLabel: server.reachable
					? `Connecting live updates for ${server.name}`
					: `Reconnecting to ${server.name}`,
				barTone: server.reachable ? 'accent' : 'warning'
			};
		}
		return null;
	}

	function serverOverflowItems(
		srv: AdminServerStatusDto,
		envManaged: boolean,
		excludeRemove = false
	): ActionMenuItem[] {
		if (!srv.id) return [];
		const items: ActionMenuItem[] = [];
		if (srv.capabilities?.supportsLibraries !== false) {
			items.push({
				id: 'manage-libraries',
				label: 'Manage libraries…',
				icon: FolderCog,
				opensDialog: true,
				onselect: () => openManageLibrariesModal(srv)
			});
		}
		if (envManaged) return items;
		items.push({
			id: 'edit-server',
			label: 'Edit server',
			icon: Pencil,
			separatorBefore: items.length > 0,
			opensDialog: true,
			onselect: () => openEditServerSheet(srv)
		});
		if (srv.canDisconnect) {
			items.push({
				id: 'disconnect',
				label: 'Disconnect',
				icon: Unplug,
				separatorBefore: true,
				opensDialog: true,
				onselect: () => openDisconnectSheet(srv)
			});
		}
		if (srv.canRemove && !excludeRemove) {
			items.push({
				id: 'remove',
				label: 'Remove',
				icon: Trash2,
				tone: 'danger',
				separatorBefore: true,
				opensDialog: true,
				onselect: () => openRemoveSheet(srv)
			});
		}
		return items;
	}

	function openAddServerModal(
		initialProvider?: ServerProviderType,
		initialMethod?: ServerOnboardingMethod
	) {
		serverNotice = null;
		pendingServerNotice = null;
		addServerMode = { kind: 'add', initialProvider, initialMethod };
		addServerOpen = true;
	}

	function openReconnectServerModal(srv: AdminServerStatusDto) {
		serverNotice = null;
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
				'admin:bundles',
				'admin:server-libraries:'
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
				'admin:bundles',
				'admin:server-libraries:'
			)
		]);
	}

	function openEditServerSheet(srv: AdminServerStatusDto) {
		editServerTarget = srv;
		editServerNameInput = srv.name;
		editServerExternalUrlInput = srv.externalUrl ?? '';
		editServerSlugInput = srv.slug ?? '';
		editServerError = null;
		editServerOpen = true;
	}

	async function submitServerUpdate(options: {
		name?: string;
		externalUrl?: string | null;
		slug?: string;
	}) {
		const target = editServerTarget;
		const serverId = target?.id;
		if (!target || !serverId || editServerSubmitting) return;
		editServerSubmitting = true;
		editServerError = null;
		try {
			const body: { name?: string; externalUrl?: string | null; slug?: string } = {};
			if (options.name !== undefined) body.name = options.name;
			if ('externalUrl' in options) body.externalUrl = options.externalUrl ?? null;
			if (options.slug !== undefined) body.slug = options.slug;

			const updated = unwrap(
				await api.PATCH('/api/v1/admin/servers/{id}', {
					params: { path: { id: serverId } },
					body
				})
			);
			const changes: string[] = [];
			if (options.name !== undefined && updated.name !== target.name) {
				changes.push(`renamed from '${target.name}'`);
			}
			if (options.slug !== undefined && updated.slug && updated.slug !== target.slug) {
				changes.push(`slug '${updated.slug}'`);
			}
			if ('externalUrl' in options && updated.externalUrl !== target.externalUrl) {
				changes.push(
					updated.externalUrl ? `external URL ${updated.externalUrl}` : 'cleared external URL'
				);
			}
			serverNotice =
				changes.length > 0
					? `Updated '${updated.name}' (${changes.join(', ')}).`
					: `Saved settings for '${updated.name}'.`;
			editServerOpen = false;
			editServerTarget = null;
			await Promise.all([
				serversStore.refresh(true),
				invalidateMiruQueries(
					'admin:console',
					'admin:bundles',
					'libraries:',
					'history:',
					'live:recent:'
				)
			]);
		} catch (err) {
			editServerError =
				err instanceof MiruApiError ? err.detail : 'Failed to update server settings';
		} finally {
			editServerSubmitting = false;
		}
	}

	async function handleSaveServerSettings(e: SubmitEvent) {
		e.preventDefault();
		const target = editServerTarget;
		if (!target) return;
		if (editServerNameValidationError) {
			editServerError = editServerNameValidationError;
			return;
		}
		const normalizedSlug = normalizeServerSlug(editServerSlugInput);
		if (editServerSlugValidationError) {
			editServerError = editServerSlugValidationError;
			return;
		}
		const trimmedName = editServerNameInput.trim();
		const nameChanged = trimmedName !== target.name;
		const trimmedUrl = editServerExternalUrlInput.trim();
		const nextExternalUrl = trimmedUrl.length > 0 ? trimmedUrl : null;
		const slugChanged = normalizedSlug !== (target.slug ?? '');
		await submitServerUpdate({
			...(nameChanged ? { name: trimmedName } : {}),
			externalUrl: nextExternalUrl,
			...(slugChanged ? { slug: normalizedSlug } : {})
		});
	}

	function openDisconnectSheet(srv: AdminServerStatusDto) {
		disconnectTarget = srv;
		disconnectError = null;
		disconnectOpen = true;
	}

	async function handleConfirmDisconnect() {
		const target = disconnectTarget;
		const serverId = target?.id;
		if (!target || !serverId || disconnectSubmitting) return;
		disconnectSubmitting = true;
		disconnectError = null;
		try {
			const res: DisconnectServerResponse = unwrap(
				await api.POST('/api/v1/admin/servers/{id}/disconnect', {
					params: { path: { id: serverId } }
				})
			);
			const closedText =
				res.closedSessions > 0
					? ` Closed ${res.closedSessions} active stream${res.closedSessions === 1 ? '' : 's'} into history.`
					: '';
			const noticeText = res.revocationNotice ? ` ${res.revocationNotice}` : '';
			serverNotice = `Disconnected '${res.serverName}'. Playback history, users, and libraries are kept.${closedText}${noticeText}`;
			disconnectOpen = false;
			disconnectTarget = null;
			clearRouteCache();
			await Promise.all([
				serversStore.refresh(true),
				streamsStore.refresh(),
				invalidateMiruQueries('libraries:', 'admin:console', 'admin:bundles', 'admin:audit:')
			]);
		} catch (err) {
			disconnectError = err instanceof MiruApiError ? err.detail : 'Failed to disconnect server';
		} finally {
			disconnectSubmitting = false;
		}
	}

	function openRemoveSheet(srv: AdminServerStatusDto) {
		removeTarget = srv;
		removeConfirmName = '';
		removeError = null;
		removeOpen = true;
	}

	async function handleConfirmRemove(e: SubmitEvent) {
		e.preventDefault();
		const target = removeTarget;
		const serverId = target?.id;
		if (!target || !serverId || removeSubmitting || removeConfirmName.trim() !== target.name) {
			return;
		}
		removeSubmitting = true;
		removeError = null;
		try {
			const res: RemoveServerResponse = unwrap(
				await api.DELETE('/api/v1/admin/servers/{id}', {
					params: { path: { id: serverId } }
				})
			);
			serverNotice =
				`Removed '${res.serverName}' and deleted ` +
				`${res.deletedPlays.toLocaleString()} plays, ` +
				`${res.deletedUsers.toLocaleString()} users, and ` +
				`${res.deletedLibraries.toLocaleString()} libraries.`;
			removeOpen = false;
			removeTarget = null;
			removeConfirmName = '';
			clearRouteCache();
			await Promise.all([
				serversStore.refresh(true),
				streamsStore.refresh(),
				invalidateMiruQueries('libraries:', 'admin:console', 'admin:bundles', 'admin:audit:')
			]);
		} catch (err) {
			removeError = err instanceof MiruApiError ? err.detail : 'Failed to remove server';
		} finally {
			removeSubmitting = false;
		}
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
		<Button
			variant="primary"
			size="sm"
			disabled={!serversResponse || !encryptionKeyConfigured || atServerLimit}
			title={serversLoading
				? 'Loading media server configuration'
				: !serversResponse
					? 'Media server configuration unavailable'
					: !encryptionKeyConfigured
						? 'MIRU_ENCRYPTION_KEY must be configured (>= 32 characters)'
						: atServerLimit
							? `Miru monitors up to ${maxServers} servers`
							: undefined}
			onclick={() => openAddServerModal()}
		>
			<Plus class="h-3.5 w-3.5" />
			Add Server
		</Button>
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
				class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success"
			>
				<X class="h-3.5 w-3.5" />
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
			<div class="flex items-start gap-2.5 border-b border-border bg-accent-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-accent-hi" />
				<div>
					<p class="font-heading font-semibold text-accent-hi">
						Environment-managed server configuration active (MEDIA_SERVER_*)
					</p>
					<p class="mt-0.5 text-xs text-pretty">
						Connection settings declared via <code class="font-mono text-fg-primary">MEDIA_SERVER_&lt;KEY&gt;_*</code> are managed by config. Monitoring policies (such as excluded libraries) can still be configured in the Admin UI.
					</p>
				</div>
			</div>
		{/if}

		{#if !encryptionKeyConfigured}
			<div class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary">
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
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
				{@const wsBadge = websocketReadinessBadge(srv)}
				{@const connBadge = serverConnectionBadge(srv)}
				{@const connectingState = serverConnectingState(srv)}
				{@const envManaged = isEnvManagedServer(srv)}
				{@const showInlineRemove =
					!envManaged && !srv.configured && !canReconnectServer(srv) && Boolean(srv.canRemove && srv.id)}
				{@const overflowItems = serverOverflowItems(srv, envManaged, showInlineRemove)}
				{@const reconnectBlockedByLimit = !srv.configured && atServerLimit}
				{@const tautulliCopyKey = srv.id ?? srv.slug ?? srv.name}
				<div
					data-testid="admin-server-row"
					data-server-id={srv.id ?? undefined}
					class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between"
				>
					<div class="min-w-0 flex-1">
						<div class="flex flex-wrap items-center gap-1.5">
							<p class="font-heading text-sm font-semibold text-fg-primary">
								{srv.name}
							</p>
							{#if srv.slug}
								<Tag tone="neutral" mono>
									<span data-testid="server-slug">{srv.slug}</span>
								</Tag>
							{/if}
							<ServerBadge serverType={srv.serverType} compact />
							<StatusBadge tone={connBadge.tone}>
								{connBadge.label}
							</StatusBadge>
							{#if wsBadge}
								<StatusBadge tone={wsBadge.tone}>{wsBadge.label}</StatusBadge>
							{/if}
							{#if envManaged}
								<Tag tone="accent">
									{srv.envKey ? `Managed by config · ${srv.envKey}` : 'Managed by config'}
								</Tag>
							{:else}
								<Tag tone="neutral">
									{credentialSourceLabel(srv.credentialSource)}
								</Tag>
							{/if}
						</div>
						{#if srv.baseUrl}
							<p
								class="mt-1 truncate font-mono text-xs text-fg-muted"
								title={srv.machineId ? `${srv.baseUrl} · ID ${srv.machineId}` : srv.baseUrl}
							>
								{#if srv.externalUrl}
									<span class="font-sans font-medium text-fg-secondary">Internal:</span>
								{/if}
								{srv.baseUrl}
							</p>
							{#if srv.externalUrl}
								<p class="mt-0.5 truncate font-mono text-xs text-fg-muted" title={srv.externalUrl}>
									<span class="font-sans font-medium text-fg-secondary">External:</span>
									{srv.externalUrl}
								</p>
							{/if}
						{:else if srv.externalUrl}
							<p class="mt-1 truncate font-mono text-xs text-fg-muted" title={srv.externalUrl}>
								<span class="font-sans font-medium text-fg-secondary">External:</span>
								{srv.externalUrl}
							</p>
						{/if}
						{#if srv.tautulliBasePath}
							<div class="mt-1.5 flex flex-wrap items-center gap-1.5 text-xs text-fg-muted">
								<span class="font-sans font-medium text-fg-secondary">Tautulli base path:</span>
								<code
									data-testid="server-tautulli-base-path"
									class="rounded bg-elevated px-1.5 py-0.5 font-mono text-xs text-fg-primary"
								>
									{srv.tautulliBasePath}
								</code>
								<button
									type="button"
									onclick={() => void copyTautulliBasePath(srv)}
									aria-label={`Copy Tautulli base path for ${srv.name}`}
									class="inline-flex min-h-6 cursor-pointer items-center gap-1 rounded-md border border-border px-2 py-0.5 font-heading text-xs font-medium text-fg-secondary transition-colors hover:border-border-strong hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									<span aria-hidden="true" class="miru-icon-swap h-3 w-3">
										<span
											class="miru-icon-swap-layer"
											data-active={copiedTautulliServerId === tautulliCopyKey ? 'true' : 'false'}
										>
											<Check class="h-3 w-3 text-success" />
										</span>
										<span
											class="miru-icon-swap-layer"
											data-active={copiedTautulliServerId !== tautulliCopyKey ? 'true' : 'false'}
										>
											<Copy class="h-3 w-3" />
										</span>
									</span>
									<span class={copiedTautulliServerId === tautulliCopyKey ? 'text-success' : ''}>
										{copiedTautulliServerId === tautulliCopyKey ? 'Copied' : 'Copy'}
									</span>
								</button>
							</div>
						{/if}
						{#if srv.id && srv.capabilities?.supportsLibraries !== false && (srv.excludedLibraryCount ?? 0) > 0}
							<p class="mt-1 flex flex-wrap items-center gap-1.5 text-xs text-fg-secondary">
								<span class="font-mono tabular-nums">
									{formatCount(srv.excludedLibraryCount ?? 0, 'library excluded', 'libraries excluded')}
								</span>
								<span aria-hidden="true" class="text-fg-muted">·</span>
								<button
									type="button"
									onclick={() => openManageLibrariesModal(srv)}
									class="cursor-pointer font-heading text-xs font-semibold text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									Manage
								</button>
							</p>
						{/if}
						{#if connectingState}
							<div
								data-testid="server-connecting-indicator"
								class="mt-2.5 flex flex-col gap-1.5"
							>
								<p class="text-xs leading-snug text-pretty break-words text-fg-secondary">
									{connectingState.label}
								</p>
								<div
									role="progressbar"
									aria-label={connectingState.ariaLabel}
									class="relative h-1.5 w-full max-w-xs overflow-hidden rounded-full bg-elevated ring-1 ring-inset ring-border/70"
								>
									<div
										class={cn(
											'h-full w-2/5 rounded-full animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65',
											connectingState.barTone === 'warning' ? 'bg-warning' : 'bg-accent'
										)}
									></div>
								</div>
							</div>
						{:else if srv.statusMessage && !srv.reachable}
							<p class="mt-1.5 text-xs leading-snug text-pretty break-words text-fg-secondary">
								{srv.statusMessage}
							</p>
						{/if}
					</div>
					<div class="flex shrink-0 items-center gap-1.5">
						{#if envManaged}
							<Tag tone="accent">Environment</Tag>
						{:else if canReconnectServer(srv)}
							<Button
								variant={srv.configured ? 'outline' : 'secondary'}
								size="sm"
								disabled={!encryptionKeyConfigured || reconnectBlockedByLimit}
								title={!encryptionKeyConfigured
									? 'MIRU_ENCRYPTION_KEY must be configured (>= 32 characters)'
									: reconnectBlockedByLimit
										? `Miru monitors up to ${maxServers} servers`
										: undefined}
								onclick={() => openReconnectServerModal(srv)}
							>
								<Link2 class="h-3.5 w-3.5" />
								{reconnectButtonLabel(srv)}
							</Button>
						{:else if srv.canRemove && srv.id}
							<Button
								variant="destructive"
								size="sm"
								onclick={() => openRemoveSheet(srv)}
							>
								<Trash2 class="h-3.5 w-3.5" />
								Remove
							</Button>
						{/if}
						{#if overflowItems.length > 0}
							<ActionMenu
								label={`More actions for ${srv.name}`}
								items={overflowItems}
							/>
						{/if}
					</div>
				</div>
			{/each}
		</div>
	{:else if serversResponse}
		<div class="flex flex-col items-center gap-3 p-4">
			<EmptyState
				compact
				icon={Server}
				title="No media servers connected yet"
				description={hasExtraProviders
					? 'Connect a Plex, Jellyfin, Silo, music, or live TV server to start monitoring streams and playback history.'
					: 'Connect a Plex, Jellyfin, or Silo server using OAuth, Quick Connect, or an API key / token.'}
				class="pb-1"
			/>
			<div class="flex flex-wrap items-center justify-center gap-2 pb-2">
				<Button
					variant="primary"
					size="sm"
					disabled={!encryptionKeyConfigured || atServerLimit}
					onclick={() => openAddServerModal('plex', 'oauth')}
				>
					<Link2 class="h-3.5 w-3.5" />
					Connect with Plex
				</Button>
				<Button
					variant="secondary"
					size="sm"
					disabled={!encryptionKeyConfigured || atServerLimit}
					onclick={() => openAddServerModal('jellyfin', 'quick-connect')}
				>
					<Link2 class="h-3.5 w-3.5" />
					Connect Jellyfin
				</Button>
				<Button
					variant="secondary"
					size="sm"
					disabled={!encryptionKeyConfigured || atServerLimit}
					onclick={() => openAddServerModal('silo', 'manual')}
				>
					<Link2 class="h-3.5 w-3.5" />
					Connect Silo
				</Button>
				{#if hasExtraProviders}
					<Button
						variant="outline"
						size="sm"
						disabled={!encryptionKeyConfigured || atServerLimit}
						onclick={() => openAddServerModal()}
					>
						<Plus class="h-3.5 w-3.5" />
						Other Servers
					</Button>
				{/if}
			</div>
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

<!-- System Health (/readyz & /healthz) -->
{#if readiness || health}
	<section class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-surface px-4 py-3 shadow-xs dark:shadow-none">
		<div class="flex flex-wrap items-center gap-2">
			<span class="font-heading text-xs font-semibold text-fg-primary">System Status</span>
			{#if health?.version}
				<Tag tone="accent" mono>v{health.version}</Tag>
			{/if}
			{#if latestRelease}
				<button
					type="button"
					onclick={() => (releaseNotesOpen = true)}
					class="inline-flex min-h-6 cursor-pointer items-center gap-1.5 rounded-full border border-primary/50 bg-primary-soft px-2.5 py-0.5 font-mono text-xs font-semibold text-primary-text transition-[background-color,border-color,transform,translate,scale] duration-150 hover:border-primary hover:bg-primary/20 active:scale-[0.97] motion-reduce:active:scale-100"
				>
					<ArrowUpCircle class="h-3.5 w-3.5 shrink-0" />
					v{latestRelease.version} available
				</button>
			{/if}
		</div>
		{#if readiness?.checks}
			<div class="flex flex-wrap items-center gap-2">
				{#each Object.entries(readiness.checks) as [name, check] (name)}
					<StatusBadge tone={check.status === 'healthy' ? 'success' : 'danger'}>
						{formatCheckLabel(name, check.status)}
					</StatusBadge>
				{/each}
			</div>
		{/if}
	</section>
{/if}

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

<!-- Edit Server Settings Modal (Name + Slug + External URL) -->
<Modal
	bind:open={editServerOpen}
	onOpenChange={(v) => {
		if (editServerSubmitting) return;
		editServerOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !editServerOpen) {
			editServerError = null;
			editServerTarget = null;
		}
	}}
	size="md"
	busy={editServerSubmitting}
	onsubmit={handleSaveServerSettings}
	autoFocusSelector="#edit-server-name-input"
	title={`Edit Server · ${editServerTarget?.name ?? ''}`}
	description="Configure this server's display name, persistent slug, and optional browser-reachable external URL"
>
	{#snippet banner()}
		{#if editServerError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{editServerError}
			</div>
		{/if}
	{/snippet}

	{#if editServerTarget}
		{@const previewSlug = normalizeServerSlug(editServerSlugInput)}
		{@const editPlaceholders = getProviderPlaceholders(editServerTarget.serverType)}
		<div class="flex flex-col gap-4">
			{#if editServerTarget.baseUrl}
				<div class="rounded-xl bg-elevated px-3.5 py-2.5 text-xs">
					<span class="font-heading font-semibold text-fg-secondary">Internal URL</span>
					<p class="mt-0.5 truncate font-mono text-fg-muted" title={editServerTarget.baseUrl}>
						{editServerTarget.baseUrl}
					</p>
				</div>
			{/if}

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Server Name</span>
				<input
					id="edit-server-name-input"
					type="text"
					required
					maxlength={128}
					placeholder={editPlaceholders.name}
					bind:value={editServerNameInput}
					aria-invalid={editServerNameValidationError ? 'true' : undefined}
					class={cn(
						'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary focus:outline-none focus:ring-2',
						editServerNameValidationError
							? 'border-danger focus:border-danger focus:ring-danger/40'
							: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
					)}
				/>
				{#if editServerNameValidationError}
					<span class="text-xs text-danger">{editServerNameValidationError}</span>
				{:else}
					<span class="text-xs text-fg-muted text-pretty">
						Display name shown across Miru (sidebar, dashboard, history, webhooks, and metrics).
					</span>
				{/if}
			</label>

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Server Slug</span>
				<input
					id="edit-server-slug-input"
					type="text"
					required={Boolean(editServerTarget.slug)}
					placeholder={`e.g. ${editServerTarget.serverType.toLowerCase()}-main`}
					bind:value={editServerSlugInput}
					aria-invalid={editServerSlugValidationError ? 'true' : undefined}
					class={cn(
						'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:outline-none focus:ring-2',
						editServerSlugValidationError
							? 'border-danger focus:border-danger focus:ring-danger/40'
							: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
					)}
				/>
				{#if editServerSlugValidationError}
					<span class="text-xs text-danger">{editServerSlugValidationError}</span>
				{:else}
					<span class="text-xs text-fg-muted text-pretty">
						Lowercase letters, digits, and internal hyphens.
						{#if editServerTarget.tautulliBasePath && previewSlug}
							Tautulli base path: <code class="font-mono text-fg-primary">/tautulli/{previewSlug}</code>
						{/if}
					</span>
				{/if}
			</label>

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					id="edit-external-url-input"
					type="url"
					placeholder={editPlaceholders.externalUrl}
					bind:value={editServerExternalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					Browser-reachable URL (e.g. {#each editPlaceholders.externalUrlExamples as exampleUrl, idx (exampleUrl)}{#if idx > 0} or {/if}<code class="font-mono">{exampleUrl}</code>{/each}). Leave blank to clear.
				</span>
			</label>
		</div>
	{/if}

	{#snippet footer()}
		{#if editServerTarget?.externalUrl}
			<Button
				type="button"
				variant="outline"
				size="sm"
				disabled={editServerSubmitting}
				onclick={() => submitServerUpdate({ externalUrl: null })}
			>
				Clear URL
			</Button>
		{/if}
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={editServerSubmitting}
				onclick={() => (editServerOpen = false)}
			>
				Cancel
			</Button>
			<Button
				type="submit"
				variant="primary"
				size="sm"
				disabled={editServerSubmitting ||
					Boolean(editServerNameValidationError) ||
					Boolean(editServerSlugValidationError)}
			>
				{editServerSubmitting ? 'Saving…' : 'Save Changes'}
			</Button>
		</div>
	{/snippet}
</Modal>

<!-- Disconnect Server Confirmation Modal -->
<Modal
	bind:open={disconnectOpen}
	onOpenChange={(v) => {
		if (disconnectSubmitting) return;
		disconnectOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !disconnectOpen) disconnectError = null;
	}}
	size="sm"
	busy={disconnectSubmitting}
	title={`Disconnect · ${disconnectTarget?.name ?? ''}`}
	description="Stop live monitoring while keeping playback history, users, and libraries"
>
	{#snippet banner()}
		{#if disconnectError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{disconnectError}
			</div>
		{/if}
	{/snippet}

	{#if disconnectTarget}
		<div class="rounded-xl bg-elevated p-4 text-xs leading-relaxed text-fg-secondary">
			<p class="font-heading font-semibold text-fg-primary">What happens when you disconnect:</p>
			<ul class="mt-2 list-disc space-y-1.5 pl-4">
				<li>
					Miru stops live updates, polling, library/user sync, and guardrails for this server immediately.
				</li>
				<li>
					Any active streams close into playback history if they meet the minimum play duration.
				</li>
				<li>
					<strong class="text-fg-primary">Playback history, users, and libraries are kept</strong> and remain visible as disconnected. Reconnecting this server later continues its history.
				</li>
				<li>
					{getProviderDisconnectNote(disconnectTarget.serverType)}
				</li>
			</ul>
		</div>
	{/if}

	{#snippet footer()}
		<span></span>
		<div class="flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={disconnectSubmitting}
				onclick={() => (disconnectOpen = false)}
			>
				Cancel
			</Button>
			<Button
				type="button"
				variant="destructive"
				size="sm"
				disabled={disconnectSubmitting}
				onclick={handleConfirmDisconnect}
			>
				<Unplug class="h-3.5 w-3.5" />
				{disconnectSubmitting ? 'Disconnecting…' : 'Disconnect Server'}
			</Button>
		</div>
	{/snippet}
</Modal>

<!-- Remove Disconnected Server Confirmation Modal -->
<Modal
	bind:open={removeOpen}
	onOpenChange={(v) => {
		if (removeSubmitting) return;
		removeOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !removeOpen) {
			removeError = null;
			removeConfirmName = '';
		}
	}}
	size="sm"
	busy={removeSubmitting}
	onsubmit={handleConfirmRemove}
	autoFocusSelector="#remove-server-confirm-input"
	title={`Remove Server & Data · ${removeTarget?.name ?? ''}`}
	description="Permanently delete this disconnected server and all of its stored history"
>
	{#snippet banner()}
		{#if removeError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{removeError}
			</div>
		{/if}
	{/snippet}

	{#if removeTarget}
		{@const summary = removeTarget.dataSummary}
		<div class="flex flex-col gap-4 text-xs text-fg-secondary">
			<div class="rounded-xl border border-danger/30 bg-danger-soft/75 p-4 leading-relaxed">
				<p class="font-heading font-semibold text-danger">
					This permanently deletes all data for {removeTarget.name}:
				</p>
				<ul class="mt-2 list-disc space-y-1 pl-4 text-fg-primary">
					<li>
						<strong class="font-mono tabular-nums">{(summary?.plays ?? 0).toLocaleString()}</strong> playback history plays
					</li>
					<li>
						<strong class="font-mono tabular-nums">{(summary?.users ?? 0).toLocaleString()}</strong> synced media users &amp; account links
					</li>
					<li>
						<strong class="font-mono tabular-nums">{(summary?.libraries ?? 0).toLocaleString()}</strong> library sections, snapshots, and cached items
					</li>
				</ul>
			</div>

			<label class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Type <code class="rounded bg-elevated px-1.5 py-0.5 font-mono text-danger">{removeTarget.name}</code> to confirm
				</span>
				<input
					id="remove-server-confirm-input"
					type="text"
					autocomplete="off"
					placeholder={removeTarget.name}
					bind:value={removeConfirmName}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
		</div>
	{/if}

	{#snippet footer()}
		<span></span>
		<div class="flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={removeSubmitting}
				onclick={() => (removeOpen = false)}
			>
				Cancel
			</Button>
			<Button
				type="submit"
				variant="destructive"
				size="sm"
				disabled={!canConfirmRemove || removeSubmitting}
			>
				<Trash2 class="h-3.5 w-3.5" />
				{removeSubmitting ? 'Removing…' : 'Remove Server & Data'}
			</Button>
		</div>
	{/snippet}
</Modal>

{#snippet renderReleaseInline(spans: ReleaseNoteInline[])}
	{#each spans as span, idx (idx)}
		{#if span.type === 'bold'}
			<strong class="font-semibold text-fg-primary">{span.text}</strong>
		{:else if span.type === 'code'}
			<code class="rounded bg-elevated px-1 py-0.5 font-mono text-xs text-fg-primary">{span.text}</code>
		{:else if span.type === 'link'}
			<a
				href={span.href}
				target="_blank"
				rel="noopener noreferrer"
				class="text-primary-text underline decoration-primary/40 underline-offset-2 hover:text-accent-hi"
			>
				{span.label}
			</a>
		{:else}
			{span.text}
		{/if}
	{/each}
{/snippet}

<!-- Release Notes Sheet -->
<Sheet
	bind:open={releaseNotesOpen}
	onOpenChange={(v) => {
		releaseNotesOpen = v;
	}}
	title={latestRelease ? `Miru v${latestRelease.version}` : 'Release Notes'}
	description={releaseSheetDescription}
>
	{#if latestRelease}
		<div class="flex flex-col gap-4">
			{#if releaseNotesBlocks.length === 0}
				<p class="text-xs text-fg-muted">No release notes provided for this release.</p>
			{:else}
				<div class="flex flex-col gap-3">
					{#each releaseNotesBlocks as block, idx (idx)}
						{#if block.type === 'heading'}
							{#if block.level === 2}
								<h3 class="font-heading text-sm font-semibold text-fg-primary">
									{@render renderReleaseInline(block.spans)}
								</h3>
							{:else if block.level === 3}
								<h4 class="font-heading text-xs font-semibold text-fg-primary">
									{@render renderReleaseInline(block.spans)}
								</h4>
							{:else}
								<h5 class="font-heading text-xs font-medium text-fg-secondary">
									{@render renderReleaseInline(block.spans)}
								</h5>
							{/if}
						{:else if block.type === 'list'}
							<ul class="list-disc space-y-1.5 pl-4 text-xs leading-relaxed text-fg-secondary">
								{#each block.items as item, itemIdx (itemIdx)}
									<li>{@render renderReleaseInline(item)}</li>
								{/each}
							</ul>
						{:else}
							<p class="text-xs leading-relaxed text-fg-secondary">
								{@render renderReleaseInline(block.spans)}
							</p>
						{/if}
					{/each}
				</div>
			{/if}

			<div class="border-t border-border pt-3">
				<a
					href={releaseGitHubHref}
					target="_blank"
					rel="noopener noreferrer"
					class={buttonVariants({ variant: 'outline', size: 'md', class: 'w-full justify-center' })}
				>
					<ExternalLink class="h-3.5 w-3.5" />
					View release on GitHub
				</a>
			</div>
		</div>
	{/if}
</Sheet>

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
