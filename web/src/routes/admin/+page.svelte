<script lang="ts" module>
	const loadAddServerModal = () => import('$components/miru/AddServerModal.svelte');
	const loadWebhooksPanel = () => import('$components/miru/WebhooksPanel.svelte');
	const loadScheduledTasksPanel = () => import('$components/miru/ScheduledTasksPanel.svelte');
	const loadBackupsPanel = () => import('$components/miru/BackupsPanel.svelte');
	const loadIntegrationsPanel = () => import('$components/miru/IntegrationsPanel.svelte');
	const loadServerHistoryImportPanel = () =>
		import('$components/miru/ServerHistoryImportPanel.svelte');
	const loadTautulliImportPanel = () => import('$components/miru/TautulliImportPanel.svelte');
	const loadTracearrImportPanel = () => import('$components/miru/TracearrImportPanel.svelte');
	const loadDuplicateReconciliationPanel = () =>
		import('$components/miru/DuplicateReconciliationPanel.svelte');
</script>

<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import { flip } from 'svelte/animate';
	import { goto, pushState } from '$app/navigation';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowUpCircle from '@lucide/svelte/icons/arrow-up-circle';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
	import DatabaseBackup from '@lucide/svelte/icons/database-backup';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import FolderCog from '@lucide/svelte/icons/folder-cog';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Layers from '@lucide/svelte/icons/layers';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Pencil from '@lucide/svelte/icons/pencil';
	import Plug from '@lucide/svelte/icons/plug';
	import Plus from '@lucide/svelte/icons/plus';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import ShieldAlert from '@lucide/svelte/icons/shield-alert';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Unplug from '@lucide/svelte/icons/unplug';
	import Upload from '@lucide/svelte/icons/upload';
	import Webhook from '@lucide/svelte/icons/webhook';
	import X from '@lucide/svelte/icons/x';
	import {
		api,
		MiruApiError,
		unwrap
	} from '$api/client';
	import type {
		AdminServersResponse,
		AdminServerStatusDto,
		ApiKeyResponse,
		DisconnectServerResponse,
		GuardrailMode,
		GuardrailRuleDto,
		GuardrailRuleType,
		HealthResponse,
		MiruRole,
		PlexCredentialSource,
		ReadinessResponse,
		RemoveServerResponse,
		SystemUpdateStatusResponse,
		TerminationAuditAction,
		TerminationAuditEntryDto,
		TerminationAuditSource,
		UpdateExcludedLibrariesResponse
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Select from '$components/ui/Select.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import { createBadgePulseTracker } from '$lib/badgePulse.svelte';
	import { copyToClipboard } from '$lib/clipboard';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { createLogArrivalsTracker } from '$lib/logArrivals.svelte';
	import { easeOutQuart, logEventIn, logEventOut, modalBanner, motionDuration, prefersReducedMotion } from '$lib/motion';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { clearRouteCache } from '$lib/routeCache';
	import { parseReleaseNotes, type ReleaseNoteInline } from '$lib/releaseNotes';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import type { AddServerMode, ServerOnboardingMethod, ServerProviderType } from '$components/miru/AddServerModal.svelte';
	import ExcludedLibrariesModal from '$components/miru/ExcludedLibrariesModal.svelte';
	import LibraryBundlesPanel from '$components/miru/LibraryBundlesPanel.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { isHistoryExportEligible } from '$lib/serverHistoryImport';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import {
		API_KEY_EXPIRY_PRESETS,
		cn,
		formatApiKeyExpiry,
		formatCount,
		formatStreamDecision,
		formatTimestamp,
		getApiKeyStatus,
		resolveApiKeyExpiresAtMs,
		safeHttpUrl,
		type ApiKeyExpiryPreset
	} from '$lib/utils';

	type AdminSectionId =
		| 'servers'
		| 'api-keys'
		| 'guardrails'
		| 'webhooks'
		| 'integrations'
		| 'tasks'
		| 'backups'
		| 'import';

	const BASE_ADMIN_SECTIONS: ReadonlyArray<SegmentOption<AdminSectionId>> = [
		{ value: 'servers', label: 'Servers', icon: Server },
		{ value: 'api-keys', label: 'API Keys', icon: KeyRound },
		{ value: 'guardrails', label: 'Guardrails', icon: ShieldAlert },
		{ value: 'webhooks', label: 'Webhooks', icon: Webhook },
		{ value: 'tasks', label: 'Tasks', icon: CalendarClock },
		{ value: 'backups', label: 'Backups', icon: DatabaseBackup },
		{ value: 'import', label: 'Import', icon: Upload }
	];

	const INTEGRATIONS_SECTION_OPTION: SegmentOption<AdminSectionId> = {
		value: 'integrations',
		label: 'Integrations',
		icon: Plug
	};

	const VALID_SECTIONS = new Set<AdminSectionId>([
		...BASE_ADMIN_SECTIONS.map((section) => section.value),
		'integrations'
	]);

	const adminSections = $derived.by((): ReadonlyArray<SegmentOption<AdminSectionId>> => {
		const base = capabilitiesStore.seerrIntegrationEnabled
			? [
					...BASE_ADMIN_SECTIONS.slice(0, 4),
					INTEGRATIONS_SECTION_OPTION,
					...BASE_ADMIN_SECTIONS.slice(4)
				]
			: BASE_ADMIN_SECTIONS;
		if (!anyImportActivity) return base;
		return base.map((section) =>
			section.value === 'import'
				? { ...section, dot: true, dotLabel: '(active import or duplicate preview)' }
				: section
		);
	});

	function isLegacyAccountsUrl(): boolean {
		if (typeof window === 'undefined') return false;
		const params = new URLSearchParams(window.location.search);
		const fromQuery = params.get('section')?.trim().toLowerCase();
		if (fromQuery === 'accounts') return true;
		const fromHash = window.location.hash.replace(/^#/, '').trim().toLowerCase();
		return fromHash === 'accounts';
	}

	function parseAdminSection(raw: string | null | undefined): AdminSectionId | null {
		if (!raw) return null;
		const normalized = raw.trim().toLowerCase() as AdminSectionId;
		return VALID_SECTIONS.has(normalized) ? normalized : null;
	}

	function readSectionFromUrl(): AdminSectionId {
		if (typeof window === 'undefined') return 'servers';
		const params = new URLSearchParams(window.location.search);
		const fromQuery = parseAdminSection(params.get('section'));
		if (fromQuery) return fromQuery;
		const fromHash = parseAdminSection(window.location.hash.replace(/^#/, ''));
		return fromHash ?? 'servers';
	}

	const badgePulses = createBadgePulseTracker();
	const initialSection = readSectionFromUrl();
	let activeSection = $state<AdminSectionId>(initialSection);
	let animateTabPanel = $state(false);
	let guardrailsMounted = $state(initialSection === 'guardrails');
	let webhooksMounted = $state(initialSection === 'webhooks');
	let integrationsMounted = $state(
		initialSection === 'integrations' && capabilitiesStore.seerrIntegrationEnabled
	);
	let tasksMounted = $state(initialSection === 'tasks');
	let backupsMounted = $state(initialSection === 'backups');
	let importMounted = $state(initialSection === 'import');
	const addServerModal = createLazyComponent(loadAddServerModal);
	const webhooksPanel = createLazyComponent(loadWebhooksPanel);
	const integrationsPanel = createLazyComponent(loadIntegrationsPanel);
	const scheduledTasksPanel = createLazyComponent(loadScheduledTasksPanel);
	const backupsPanel = createLazyComponent(loadBackupsPanel);
	const serverHistoryImportPanel = createLazyComponent(loadServerHistoryImportPanel);
	const tautulliImportPanel = createLazyComponent(loadTautulliImportPanel);
	const tracearrImportPanel = createLazyComponent(loadTracearrImportPanel);
	const duplicateReconciliationPanel = createLazyComponent(loadDuplicateReconciliationPanel);

	$effect(() => {
		if (activeSection === 'guardrails') {
			guardrailsMounted = true;
		} else if (activeSection === 'webhooks') {
			webhooksMounted = true;
		} else if (activeSection === 'integrations') {
			if (capabilitiesStore.seerrIntegrationEnabled) {
				integrationsMounted = true;
			} else if (capabilitiesStore.loaded) {
				activeSection = 'servers';
				if (typeof window !== 'undefined') {
					window.history.replaceState(window.history.state, '', `${window.location.pathname}#servers`);
				}
			}
		} else if (activeSection === 'tasks') {
			tasksMounted = true;
		} else if (activeSection === 'backups') {
			backupsMounted = true;
		} else if (activeSection === 'import') {
			importMounted = true;
		}
	});

	$effect(() => {
		if (!capabilitiesStore.seerrIntegrationEnabled && integrationsMounted) {
			integrationsMounted = false;
		}
	});

	$effect(() => {
		if (integrationsMounted) {
			void integrationsPanel.load();
		}
	});

	$effect(() => {
		if (addServerOpen) {
			void addServerModal.load();
		}
	});

	$effect(() => {
		if (webhooksMounted) {
			void webhooksPanel.load();
		}
	});

	$effect(() => {
		if (tasksMounted) {
			void scheduledTasksPanel.load();
		}
	});

	$effect(() => {
		if (backupsMounted) {
			void backupsPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.server) {
			void serverHistoryImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.tautulli) {
			void tautulliImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.tracearr) {
			void tracearrImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.reconcile) {
			void duplicateReconciliationPanel.load();
		}
	});

	function buildImportUrl(source: ImportSource, serverRef: string | null): string {
		const params = new URLSearchParams();
		params.set('section', 'import');
		params.set('source', source);
		if (source === 'server' && serverRef?.trim()) {
			params.set('server', serverRef.trim());
		}
		return `${window.location.pathname}?${params.toString()}`;
	}

	function selectSection(section: AdminSectionId) {
		if (section !== activeSection) {
			animateTabPanel = true;
		}
		activeSection = section;
		if (section === 'guardrails') {
			guardrailsMounted = true;
		} else if (section === 'webhooks') {
			webhooksMounted = true;
		} else if (section === 'integrations') {
			if (!capabilitiesStore.seerrIntegrationEnabled) {
				activeSection = 'servers';
				return;
			}
			integrationsMounted = true;
		} else if (section === 'tasks') {
			tasksMounted = true;
		} else if (section === 'backups') {
			backupsMounted = true;
		} else if (section === 'import') {
			importMounted = true;
		}
		if (typeof window === 'undefined') return;
		const nextUrl =
			section === 'import'
				? buildImportUrl(importSource, importServerRef)
				: `${window.location.pathname}#${section}`;
		window.history.replaceState(window.history.state, '', nextUrl);
	}

	interface AdminConsoleSnapshot {
		apiKeys: ApiKeyResponse[];
		health: HealthResponse | null;
		readiness: ReadinessResponse | null;
		guardrails: GuardrailRuleDto[];
		guardrailError: string | null;
	}

	interface AdminAuditSnapshot {
		items: TerminationAuditEntryDto[];
		totalCount: number;
		sourceFilter: 'ALL' | TerminationAuditSource;
	}

	const legacyAccountsRedirect = isLegacyAccountsUrl();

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
	let auditSourceFilter = $state<'ALL' | TerminationAuditSource>('ALL');
	let loadedAuditSourceFilter = $state<'ALL' | TerminationAuditSource>('ALL');
	const AUDIT_PAGE_SIZE = 20;
	const AUDIT_SOURCE_OPTIONS: ReadonlyArray<SegmentOption<'ALL' | TerminationAuditSource>> = [
		{ value: 'ALL', label: 'All' },
		{ value: 'MANUAL', label: 'Manual' },
		{ value: 'GUARDRAIL', label: 'Guardrail' }
	];
	const GUARDRAIL_MODE_OPTIONS: ReadonlyArray<SegmentOption<GuardrailMode>> = [
		{ value: 'DISABLED', label: 'Disabled' },
		{ value: 'WARN', label: 'Dry-run warn' },
		{ value: 'ENFORCE', label: 'Enforce' }
	];
	const ROLE_OPTIONS: ReadonlyArray<SegmentOption<MiruRole>> = [
		{ value: 'USER', label: 'User' },
		{ value: 'ADMIN', label: 'Admin' }
	];
	let auditOffset = $state(0);
	const auditArrivals = createLogArrivalsTracker();
	let nextAuditAnimate = false;

	const adminConsoleQuery = createMiruQuery<AdminConsoleSnapshot>(() => ({
		key: queryKeys.adminConsole(),
		enabled: !legacyAccountsRedirect,
		fallbackError: 'Failed to load admin console',
		fetcher: async (signal) => {
			const [keyRes, healthRes, readyRes, guardrailsRes] =
				await Promise.all([
					api.GET('/api/v1/admin/api-keys', { signal }),
					api.GET('/healthz', { signal }),
					api.GET('/readyz', { signal }),
					api.GET('/api/v1/admin/guardrails', { signal })
				]);
			let nextGuardrailError: string | null = null;
			let nextGuardrails: GuardrailRuleDto[] = [];
			if (guardrailsRes.data) {
				nextGuardrails = guardrailsRes.data.rules;
			} else if (guardrailsRes.error) {
				nextGuardrailError = new MiruApiError(guardrailsRes.response.status, guardrailsRes.error).detail;
			}
			return {
				apiKeys: unwrap(keyRes).apiKeys,
				health: healthRes.data ?? null,
				readiness: readyRes.data ?? null,
				guardrails: nextGuardrails,
				guardrailError: nextGuardrailError
			};
		}
	}));

	const adminServersQuery = createMiruQuery<AdminServersResponse>(() => ({
		key: queryKeys.adminServers(),
		enabled: !legacyAccountsRedirect,
		fallbackError: 'Failed to load media servers',
		fetcher: (signal) =>
			api.GET('/api/v1/admin/servers', { signal }).then(unwrap)
	}));

	const auditQuery = createMiruQuery<AdminAuditSnapshot>(() => {
		const sourceFilter = auditSourceFilter;
		const offset = auditOffset;
		const isDefault = sourceFilter === 'ALL' && offset === 0;
		return {
			key: queryKeys.adminAudit(sourceFilter, offset),
			enabled: !legacyAccountsRedirect && guardrailsMounted,
			cache: isDefault,
			keepPreviousData: true,
			fallbackError: 'Failed to load termination audit log',
			fetcher: (signal) =>
				api
					.GET('/api/v1/admin/guardrails/audit', {
						params: {
							query: {
								source: sourceFilter === 'ALL' ? undefined : sourceFilter,
								limit: AUDIT_PAGE_SIZE,
								offset
							}
						},
						signal
					})
					.then(unwrap)
					.then((data) => ({
						items: data.items,
						totalCount: data.totalCount,
						sourceFilter
					})),
			onSuccess: (data) => {
				const animate = nextAuditAnimate;
				nextAuditAnimate = false;
				auditArrivals.commit(data.items, {
					scopeKey: data.sourceFilter,
					offset,
					getId: (entry) => entry.id,
					animate
				});
				loadedAuditSourceFilter = data.sourceFilter;
			}
		};
	});

	if (auditQuery.data !== null) {
		loadedAuditSourceFilter = auditQuery.data.sourceFilter;
		auditArrivals.commit(auditQuery.data.items, {
			scopeKey: auditQuery.data.sourceFilter,
			offset: 0,
			getId: (entry) => entry.id,
			animate: false
		});
	}

	const systemUpdateQuery = createMiruQuery<SystemUpdateStatusResponse | null>(() => ({
		key: queryKeys.adminSystemUpdate(),
		enabled: !legacyAccountsRedirect,
		fetcher: (signal) =>
			api.GET('/api/v1/admin/system/update', { signal }).then((res) => res.data ?? null)
	}));

	/** Grace period before a freshly revoked API key glides down into the revoked group at the bottom. */
	const API_KEY_REVOKE_SETTLE_MS = 1100;
	let pinnedRevokedKeyIds = $state<Record<string, true>>({});
	let revokedKeysExpanded = $state(false);
	let revokedKeysToggleEl: HTMLButtonElement | undefined = $state();
	let cancelRevokedRevealScroll: (() => void) | null = null;
	const revokeSettleTimers = new Map<string, ReturnType<typeof setTimeout>>();

	function scrollToRevealRevokedKeys() {
		cancelRevokedRevealScroll?.();
		cancelRevokedRevealScroll = null;
		if (!revokedKeysToggleEl || typeof window === 'undefined' || typeof window.scrollTo !== 'function') return;

		const toggleRect = revokedKeysToggleEl.getBoundingClientRect();
		const rowCount = settledRevokedApiKeys.length;
		const rowHeightPx = 71;
		const bottomInset = window.innerWidth < 768 ? 90 : 0;
		const visibleViewportBottom = window.innerHeight - bottomInset;
		const estimatedRevealPx = rowCount > 5 ? 5.5 * rowHeightPx : rowCount * rowHeightPx + 16;
		const neededScroll = Math.max(0, toggleRect.bottom + estimatedRevealPx - visibleViewportBottom);
		const maxScrollKeepingHeader = Math.max(0, toggleRect.top - 72);
		const delta = Math.min(neededScroll, maxScrollKeepingHeader);
		if (delta < 4) return;

		const startY = window.scrollY;
		if (prefersReducedMotion() || typeof requestAnimationFrame !== 'function') {
			window.scrollTo(0, startY + delta);
			return;
		}

		const duration = 260;
		const startTime = performance.now();
		let rafId: number | null = null;
		let stopped = false;

		const stop = () => {
			if (stopped) return;
			stopped = true;
			if (rafId !== null && typeof cancelAnimationFrame === 'function') {
				cancelAnimationFrame(rafId);
				rafId = null;
			}
			window.removeEventListener('wheel', stop);
			window.removeEventListener('touchstart', stop);
			if (cancelRevokedRevealScroll === stop) cancelRevokedRevealScroll = null;
		};

		window.addEventListener('wheel', stop, { passive: true });
		window.addEventListener('touchstart', stop, { passive: true });
		cancelRevokedRevealScroll = stop;

		const step = (now: number) => {
			if (stopped) return;
			const progress = Math.min(1, Math.max(0, (now - startTime) / duration));
			window.scrollTo(0, startY + delta * easeOutQuart(progress));
			if (progress < 1) {
				rafId = requestAnimationFrame(step);
			} else {
				stop();
			}
		};

		rafId = requestAnimationFrame(step);
	}

	function toggleRevokedKeys() {
		const next = !revokedKeysExpanded;
		revokedKeysExpanded = next;
		if (next) {
			scrollToRevealRevokedKeys();
		} else {
			cancelRevokedRevealScroll?.();
		}
	}

	function clearRevokeSettleTimers() {
		for (const timer of revokeSettleTimers.values()) clearTimeout(timer);
		revokeSettleTimers.clear();
		pinnedRevokedKeyIds = {};
	}

	function pinRevokedKey(id: string) {
		const existing = revokeSettleTimers.get(id);
		if (existing) {
			clearTimeout(existing);
			revokeSettleTimers.delete(id);
		}
		pinnedRevokedKeyIds = { ...pinnedRevokedKeyIds, [id]: true };
	}

	function scheduleRevokedKeySettle(id: string) {
		const existing = revokeSettleTimers.get(id);
		if (existing) clearTimeout(existing);
		const timer = setTimeout(() => {
			revokeSettleTimers.delete(id);
			if (!(id in pinnedRevokedKeyIds)) return;
			const next = { ...pinnedRevokedKeyIds };
			delete next[id];
			pinnedRevokedKeyIds = next;
		}, API_KEY_REVOKE_SETTLE_MS);
		revokeSettleTimers.set(id, timer);
	}

	const apiKeys = $derived.by(() =>
		[...(adminConsoleQuery.data?.apiKeys ?? [])].sort((a, b) => {
			const aRevoked = a.revokedAtMs != null && !pinnedRevokedKeyIds[a.id] ? 1 : 0;
			const bRevoked = b.revokedAtMs != null && !pinnedRevokedKeyIds[b.id] ? 1 : 0;
			if (aRevoked !== bRevoked) return aRevoked - bRevoked;
			if (a.createdAtMs !== b.createdAtMs) return b.createdAtMs - a.createdAtMs;
			return b.id.localeCompare(a.id);
		})
	);
	const primaryApiKeys = $derived(
		apiKeys.filter((k) => k.revokedAtMs == null || Boolean(pinnedRevokedKeyIds[k.id]))
	);
	const settledRevokedApiKeys = $derived(
		apiKeys.filter((k) => k.revokedAtMs != null && !pinnedRevokedKeyIds[k.id])
	);
	const apiKeySummaryParts = $derived.by(() => {
		if (!hasLoaded || apiKeys.length === 0) return null;
		let active = 0;
		let expired = 0;
		let revoked = 0;
		for (const key of apiKeys) {
			const status = getApiKeyStatus(key);
			if (status === 'REVOKED') revoked += 1;
			else if (status === 'EXPIRED') expired += 1;
			else active += 1;
		}
		const parts: Array<{ count: number; label: string }> = [{ count: active, label: 'active' }];
		if (expired > 0) parts.push({ count: expired, label: 'expired' });
		if (revoked > 0) parts.push({ count: revoked, label: 'revoked' });
		return parts;
	});
	const health = $derived(adminConsoleQuery.data?.health ?? null);
	const readiness = $derived(adminConsoleQuery.data?.readiness ?? null);
	const systemUpdate = $derived(systemUpdateQuery.data ?? null);
	const latestRelease = $derived(systemUpdate?.updateAvailable ? (systemUpdate.latestRelease ?? null) : null);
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
	const adminServersResponse = $derived(adminServersQuery.data ?? null);
	const adminServers = $derived(adminServersResponse?.servers ?? []);
	const libraryCapableAdminServers = $derived(
		adminServers.filter((s) => s.capabilities?.supportsLibraries !== false)
	);
	const adminServersLoading = $derived(adminServersQuery.loading);
	const adminServersError = $derived(adminServersQuery.error);
	let lastLiveServerSyncSignature = '';

	$effect(() => {
		if (!serversStore.loaded || serversStore.stale || !adminServersQuery.hasLoaded || adminServersQuery.fetching) {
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
	const maxServers = $derived(adminServersResponse?.maxServers ?? 10);
	const activeServerCount = $derived(
		adminServersResponse?.activeCount ?? adminServers.filter((srv) => srv.configured).length
	);
	const atServerLimit = $derived(activeServerCount >= maxServers);
	const encryptionKeyConfigured = $derived(adminServersResponse?.encryptionKeyConfigured ?? true);
	const envManagedServers = $derived(adminServers.filter((srv) => isEnvManagedServer(srv)));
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
	const guardrails = $derived(adminConsoleQuery.data?.guardrails ?? []);
	const auditEntries = $derived(auditQuery.data?.items ?? []);
	const auditTotalCount = $derived(auditQuery.data?.totalCount ?? 0);
	const auditLoading = $derived(auditQuery.fetching);
	const auditRefreshing = $derived(auditQuery.refreshing);
	const guardrailError = $derived(auditQuery.error ?? adminConsoleQuery.data?.guardrailError ?? null);
	const loading = $derived(adminConsoleQuery.loading);
	const hasLoaded = $derived(adminConsoleQuery.hasLoaded);
	const error = $derived(adminConsoleQuery.error);
	const canPrevAuditPage = $derived(auditOffset > 0);
	const canNextAuditPage = $derived(auditOffset + AUDIT_PAGE_SIZE < auditTotalCount);

	// Inline Guardrail Editor
	let editRuleTarget = $state<GuardrailRuleDto | null>(null);
	let editRuleMode = $state<GuardrailMode>('DISABLED');
	let editRuleThreshold = $state<number>(30);
	let editRuleMessage = $state('');
	let editRuleSubmitting = $state(false);
	let editRuleError = $state<string | null>(null);
	let guardrailNotice = $state<string | null>(null);

	const editRuleDirty = $derived.by(() => {
		if (!editRuleTarget) return false;
		const thresholdChanged =
			editRuleTarget.ruleType !== 'TRANSCODE_4K' &&
			Number(editRuleThreshold) !==
				(editRuleTarget.threshold ??
					(editRuleTarget.ruleType === 'PAUSED_TIMEOUT' ? 30 : 2));
		return (
			editRuleMode !== editRuleTarget.mode ||
			thresholdChanged ||
			editRuleMessage.trim() !== editRuleTarget.message.trim()
		);
	});

	// Newly created API key one-time reveal
	let createdRawKey = $state<string | null>(null);
	let copied = $state(false);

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

	const highlightBundlesPanel = $derived(
		typeof window !== 'undefined' && new URLSearchParams(window.location.search).get('manage') === 'bundles'
	);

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
			invalidateMiruQueries('libraries:', 'admin:console', 'admin:bundles', 'admin:server-libraries:')
		]);
	}

	// Create API Key Modal
	let createKeyOpen = $state(false);
	let newKeyName = $state('');
	let newKeyRole = $state<MiruRole>('USER');
	let newKeyExpiryPreset = $state<ApiKeyExpiryPreset>('never');
	let newKeyCustomDate = $state('');
	let createKeyError = $state<string | null>(null);
	let keySubmitting = $state(false);
	let createdRawKeyMode = $state<'created' | 'rotated'>('created');

	// Rotate API Key Modal
	let rotateKeyOpen = $state(false);
	let rotateKeyTarget = $state<ApiKeyResponse | null>(null);
	let rotateKeyExpiryPreset = $state<ApiKeyExpiryPreset>('never');
	let rotateKeyCustomDate = $state('');
	let rotateKeyError = $state<string | null>(null);
	let rotateKeySubmitting = $state(false);

	function inferApiKeyExpiryPreset(key: ApiKeyResponse): ApiKeyExpiryPreset {
		if (key.expiresAtMs == null) return 'never';
		const lifetimeDays = Math.round((key.expiresAtMs - key.createdAtMs) / 86_400_000);
		if (Math.abs(lifetimeDays - 7) <= 1) return '7d';
		if (Math.abs(lifetimeDays - 30) <= 2) return '30d';
		if (Math.abs(lifetimeDays - 90) <= 2) return '90d';
		if (Math.abs(lifetimeDays - 365) <= 3) return '365d';
		return '90d';
	}

	function openRotateKeyModal(key: ApiKeyResponse) {
		rotateKeyTarget = key;
		rotateKeyExpiryPreset = inferApiKeyExpiryPreset(key);
		rotateKeyCustomDate = '';
		rotateKeyError = null;
		rotateKeyOpen = true;
	}

	const rotateKeyExpiryPreview = $derived.by(() => {
		if (rotateKeyExpiryPreset === 'never') {
			return { text: 'Never expires — revoke manually at any time.', timestamp: null as string | null };
		}
		if (rotateKeyExpiryPreset === 'custom' && !rotateKeyCustomDate) {
			return { text: 'Pick a future calendar date in your configured time zone.', timestamp: null as string | null };
		}
		const resolved = resolveApiKeyExpiresAtMs(
			rotateKeyExpiryPreset,
			rotateKeyCustomDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (resolved === null || Number.isNaN(resolved)) {
			return { text: 'Choose a future date.', timestamp: null as string | null };
		}
		return { text: 'Expires', timestamp: formatTimestamp(resolved, preferencesStore.prefs) };
	});

	const newKeyRoleDescription = $derived(
		newKeyRole === 'ADMIN'
			? 'Full administrative access including server settings, guardrails, webhooks, and accounts.'
			: 'Read-only access to playback history, library stats, and user endpoints.'
	);

	const newKeyExpiryPreview = $derived.by(() => {
		if (newKeyExpiryPreset === 'never') {
			return { text: 'Never expires — revoke manually at any time.', timestamp: null as string | null };
		}
		if (newKeyExpiryPreset === 'custom' && !newKeyCustomDate) {
			return { text: 'Pick a future calendar date in your configured time zone.', timestamp: null as string | null };
		}
		const resolved = resolveApiKeyExpiresAtMs(
			newKeyExpiryPreset,
			newKeyCustomDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (resolved === null || Number.isNaN(resolved)) {
			return { text: 'Choose a future date.', timestamp: null as string | null };
		}
		return { text: 'Expires', timestamp: formatTimestamp(resolved, preferencesStore.prefs) };
	});

	// Data Import
	type ImportSource = 'server' | 'tautulli' | 'tracearr' | 'reconcile';
	const IMPORT_SOURCE_TABS: ReadonlyArray<{ value: ImportSource; label: string }> = [
		{ value: 'server', label: 'Media Server' },
		{ value: 'tautulli', label: 'Tautulli' },
		{ value: 'tracearr', label: 'Tracearr' }
	];
	const ALL_IMPORT_TABS: ReadonlyArray<ImportSource> = ['server', 'tautulli', 'tracearr', 'reconcile'];

	function parseImportSource(raw: string | null | undefined): ImportSource | null {
		if (!raw) return null;
		const normalized = raw.trim().toLowerCase();
		if (
			normalized === 'server' ||
			normalized === 'tautulli' ||
			normalized === 'tracearr' ||
			normalized === 'reconcile'
		) {
			return normalized;
		}
		return null;
	}

	function readImportSourceFromUrl(): ImportSource | null {
		if (typeof window === 'undefined') return null;
		return parseImportSource(new URLSearchParams(window.location.search).get('source'));
	}

	function readImportServerFromUrl(): string | null {
		if (typeof window === 'undefined') return null;
		const value = new URLSearchParams(window.location.search).get('server')?.trim();
		return value ? value : null;
	}

	const initialUrlImportSource = readImportSourceFromUrl();
	let importSourceExplicit = $state(initialUrlImportSource !== null);
	let importSource = $state<ImportSource>(initialUrlImportSource ?? 'server');
	let importServerRef = $state<string | null>(readImportServerFromUrl());
	let importTabButtons = $state<(HTMLButtonElement | null)[]>([]);
	let visitedImportSources = $state<Record<ImportSource, boolean>>({
		server: initialUrlImportSource === 'server',
		tautulli: initialUrlImportSource === 'tautulli',
		tracearr: initialUrlImportSource === 'tracearr',
		reconcile: initialUrlImportSource === 'reconcile'
	});
	let importActivityBySource = $state<Record<ImportSource, boolean>>({
		server: false,
		tautulli: false,
		tracearr: false,
		reconcile: false
	});

	const anyImportActivity = $derived(
		importActivityBySource.server ||
			importActivityBySource.tautulli ||
			importActivityBySource.tracearr ||
			importActivityBySource.reconcile
	);

	const hasEligibleHistoryExportServer = $derived(
		adminServers.some((srv) => isHistoryExportEligible(srv))
	);

	const importDefaultResolved = $derived(importSourceExplicit || adminServersQuery.hasLoaded);

	$effect(() => {
		if (!importSourceExplicit && adminServersQuery.hasLoaded) {
			const resolved: ImportSource = hasEligibleHistoryExportServer ? 'server' : 'tautulli';
			importSource = resolved;
			if (importMounted && !visitedImportSources[resolved]) {
				visitedImportSources = { ...visitedImportSources, [resolved]: true };
			}
		}
	});

	$effect(() => {
		if (importMounted && importDefaultResolved && !visitedImportSources[importSource]) {
			visitedImportSources = { ...visitedImportSources, [importSource]: true };
		}
	});

	function setImportSourceActivity(source: ImportSource, active: boolean) {
		if (importActivityBySource[source] === active) return;
		importActivityBySource = { ...importActivityBySource, [source]: active };
	}

	function selectImportSource(next: ImportSource) {
		const changed = next !== importSource;
		importSourceExplicit = true;
		importSource = next;
		if (!visitedImportSources[next]) {
			visitedImportSources = { ...visitedImportSources, [next]: true };
		}
		if (typeof window !== 'undefined' && activeSection === 'import') {
			const targetUrl = buildImportUrl(next, next === 'server' ? importServerRef : null);
			if (changed) {
				if (typeof pushState === 'function') {
					void Promise.resolve(pushState(targetUrl, {})).catch(() => {});
				}
			} else {
				window.history.replaceState(window.history.state, '', targetUrl);
			}
		}
	}

	function handleImportTabKeydown(event: KeyboardEvent, current: ImportSource) {
		const index = ALL_IMPORT_TABS.indexOf(current);
		if (index < 0) return;
		const last = ALL_IMPORT_TABS.length - 1;
		const nextIndex =
			event.key === 'ArrowRight' || event.key === 'ArrowDown'
				? (index + 1) % ALL_IMPORT_TABS.length
				: event.key === 'ArrowLeft' || event.key === 'ArrowUp'
					? (index - 1 + ALL_IMPORT_TABS.length) % ALL_IMPORT_TABS.length
					: event.key === 'Home'
						? 0
						: event.key === 'End'
							? last
							: -1;
		if (nextIndex < 0) return;
		event.preventDefault();
		const target = ALL_IMPORT_TABS[nextIndex];
		selectImportSource(target);
		importTabButtons[nextIndex]?.focus();
	}

	function handleImportServerRefChange(nextRef: string) {
		const trimmed = nextRef.trim() || null;
		if (trimmed === importServerRef) return;
		importServerRef = trimmed;
		if (typeof window !== 'undefined' && activeSection === 'import' && importSource === 'server') {
			window.history.replaceState(
				window.history.state,
				'',
				buildImportUrl('server', trimmed)
			);
		}
	}

	function openServerHistoryImport(serverRef: string) {
		importSourceExplicit = true;
		importSource = 'server';
		importServerRef = serverRef.trim() || null;
		selectSection('import');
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
				'admin:console'
			),
			serversStore.refresh(true)
		]);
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

	const BUILTIN_SERVER_TYPES = new Set(['plex', 'jellyfin', 'silo']);
	const availableProviders = $derived(adminServersResponse?.availableProviders ?? []);
	const hasExtraProviders = $derived(
		availableProviders.some((p) => !BUILTIN_SERVER_TYPES.has(p.serverType.toLowerCase()))
	);

	function canReconnectServer(srv: AdminServerStatusDto): boolean {
		const type = srv.serverType.toLowerCase();
		if (BUILTIN_SERVER_TYPES.has(type)) return true;
		return availableProviders.some((p) => p.serverType.toLowerCase() === type);
	}

	function reconnectButtonLabel(srv: AdminServerStatusDto): string {
		const type = srv.serverType.toLowerCase();
		if (type === 'plex') return srv.configured ? 'Reconnect Plex' : 'Connect with Plex';
		if (type === 'jellyfin') return srv.configured ? 'Reconnect Jellyfin' : 'Connect Jellyfin';
		if (type === 'silo') return srv.configured ? 'Reconnect Silo' : 'Connect Silo';
		const displayName =
			availableProviders.find((p) => p.serverType.toLowerCase() === type)?.displayName ??
			(type === 'navidrome'
				? 'Navidrome'
				: type === 'opensubsonic'
					? 'OpenSubsonic'
					: type === 'dispatcharr'
						? 'Dispatcharr'
						: type === 'nodecasttv'
							? 'NodeCast TV'
							: srv.serverType);
		return srv.configured ? `Reconnect ${displayName}` : `Connect ${displayName}`;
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
			invalidateMiruQueries('libraries:', 'admin:console', 'admin:bundles', 'admin:server-libraries:')
		]);
	}

	async function copyTautulliBasePath(srv: AdminServerStatusDto) {
		if (!srv.tautulliBasePath) return;
		const ok = await copyToClipboard(srv.tautulliBasePath);
		if (ok) {
			copiedTautulliServerId = srv.id ?? srv.slug ?? srv.name;
		}
	}

	$effect(() => {
		if (activeSection !== 'api-keys' && Object.keys(pinnedRevokedKeyIds).length > 0) {
			clearRevokeSettleTimers();
		}
	});

	onDestroy(() => {
		auditArrivals.dispose();
		clearRevokeSettleTimers();
		cancelRevokedRevealScroll?.();
		cancelRevokedRevealScroll = null;
	});

	async function loadAll() {
		await Promise.all([
			adminConsoleQuery.refetch(),
			adminServersQuery.refetch(),
			auditQuery.refetch()
		]);
	}

	function loadAudit(
		sourceFilter: 'ALL' | TerminationAuditSource = auditSourceFilter,
		offset: number = 0,
		options: { animate?: boolean } = {}
	) {
		const { animate = false } = options;
		const sameKey = sourceFilter === auditSourceFilter && offset === auditOffset;
		if (!animate || !sameKey) {
			auditArrivals.clear();
		}
		nextAuditAnimate = animate;
		if (sameKey) {
			return auditQuery.refetch();
		}
		auditSourceFilter = sourceFilter;
		auditOffset = offset;
		return Promise.resolve(null);
	}

	function guardrailTitle(ruleType: GuardrailRuleType): string {
		switch (ruleType) {
			case 'TRANSCODE_4K':
				return '4K Video Transcode';
			case 'PAUSED_TIMEOUT':
				return 'Paused Stream Timeout';
			case 'CONCURRENT_STREAMS':
				return 'Per-User Concurrent Stream Cap';
		}
	}

	function guardrailModeLabel(mode: GuardrailMode): string {
		switch (mode) {
			case 'DISABLED':
				return 'Disabled';
			case 'WARN':
				return 'Dry-run warn';
			case 'ENFORCE':
				return 'Enforce';
		}
	}

	function guardrailModeDescription(mode: GuardrailMode): string {
		switch (mode) {
			case 'DISABLED':
				return 'Rule is off and will not evaluate streams.';
			case 'WARN':
				return 'Record matches in the audit log without stopping streams.';
			case 'ENFORCE':
				return 'Stop matching live streams and show the viewer message below.';
		}
	}

	function guardrailModeTone(mode: GuardrailMode): 'neutral' | 'warning' | 'danger' {
		switch (mode) {
			case 'DISABLED':
				return 'neutral';
			case 'WARN':
				return 'warning';
			case 'ENFORCE':
				return 'danger';
		}
	}

	function guardrailThresholdLabel(rule: GuardrailRuleDto): string {
		switch (rule.ruleType) {
			case 'TRANSCODE_4K':
				return 'Any 4K / UHD video transcode';
			case 'PAUSED_TIMEOUT':
				return `${rule.threshold ?? 30}m paused`;
			case 'CONCURRENT_STREAMS':
				return `Max ${rule.threshold ?? 2} streams / user`;
		}
	}

	function auditActionLabel(action: TerminationAuditAction): string {
		switch (action) {
			case 'TERMINATED':
				return 'Terminated';
			case 'WARNED':
				return 'Dry-run warn';
			case 'TERMINATE_FAILED':
				return 'Failed';
		}
	}

	function auditActionTone(action: TerminationAuditAction): 'neutral' | 'warning' | 'danger' {
		switch (action) {
			case 'TERMINATED':
				return 'neutral';
			case 'WARNED':
				return 'warning';
			case 'TERMINATE_FAILED':
				return 'danger';
		}
	}

	function openEditGuardrail(rule: GuardrailRuleDto) {
		if (editRuleTarget?.ruleType === rule.ruleType) {
			closeEditGuardrail();
			return;
		}
		editRuleTarget = rule;
		editRuleMode = rule.mode;
		editRuleThreshold =
			rule.threshold ?? (rule.ruleType === 'PAUSED_TIMEOUT' ? 30 : rule.ruleType === 'CONCURRENT_STREAMS' ? 2 : 0);
		editRuleMessage = rule.message;
		editRuleError = null;
	}

	function closeEditGuardrail(restoreFocus = false) {
		if (editRuleSubmitting) return;
		const closingRuleType = editRuleTarget?.ruleType ?? null;
		editRuleTarget = null;
		editRuleError = null;
		if (restoreFocus && closingRuleType && typeof document !== 'undefined') {
			document.getElementById(`guardrail-toggle-${closingRuleType}`)?.focus();
		}
	}

	function guardrailShortcuts(node: HTMLFormElement) {
		function onKeydown(e: KeyboardEvent) {
			if (e.key === 'Escape' && !editRuleSubmitting) {
				e.preventDefault();
				closeEditGuardrail(true);
			} else if ((e.metaKey || e.ctrlKey) && e.key === 'Enter' && !editRuleSubmitting) {
				e.preventDefault();
				node.requestSubmit();
			}
		}
		node.addEventListener('keydown', onKeydown);
		return {
			destroy() {
				node.removeEventListener('keydown', onKeydown);
			}
		};
	}

	async function handleSaveGuardrail(e: SubmitEvent) {
		e.preventDefault();
		if (!editRuleTarget || editRuleSubmitting) return;
		editRuleSubmitting = true;
		editRuleError = null;
		try {
			const updated = unwrap(
				await api.PUT('/api/v1/admin/guardrails/{ruleType}', {
					params: { path: { ruleType: editRuleTarget.ruleType } },
					body: {
						mode: editRuleMode,
						threshold: editRuleTarget.ruleType === 'TRANSCODE_4K' ? null : Number(editRuleThreshold),
						message: editRuleMessage.trim() || null
					}
				})
			);
			adminConsoleQuery.setData((prev) =>
				prev
					? {
							...prev,
							guardrails: prev.guardrails.map((r) => (r.ruleType === updated.ruleType ? updated : r))
						}
					: prev
			);
			guardrailNotice = `Updated ${guardrailTitle(updated.ruleType)} (${guardrailModeLabel(updated.mode)}).`;
			if (updated.mode === 'ENFORCE') {
				badgePulses.trigger(`guardrail:${updated.ruleType}`);
			}
			editRuleTarget = null;
		} catch (err) {
			editRuleError = err instanceof MiruApiError ? err.detail : 'Failed to update guardrail rule';
		} finally {
			editRuleSubmitting = false;
		}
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
			const urlSource = readImportSourceFromUrl();
			if (urlSource) {
				importSourceExplicit = true;
				importSource = urlSource;
			}
			const urlServer = readImportServerFromUrl();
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

	function apiKeyStatusLabel(status: ReturnType<typeof getApiKeyStatus>): string {
		switch (status) {
			case 'ACTIVE':
				return 'Active';
			case 'EXPIRED':
				return 'Expired';
			case 'REVOKED':
				return 'Revoked';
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
		if (server.capabilities?.supportsRealtime === false) return { tone: 'neutral', label: 'Polling only' };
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
		if (server.configured && server.lastCheckedAtMs == null) return { tone: 'accent', label: 'Checking…' };
		if (server.configured) return { tone: 'warning', label: 'Unreachable' };
		if (server.id !== null && server.id !== undefined) return { tone: 'neutral', label: 'Disconnected' };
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

	function isEnvManagedServer(server: AdminServerStatusDto): boolean {
		return server.envManaged || server.credentialSource === 'ENV_OVERRIDE';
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
			if (options.name !== undefined) {
				body.name = options.name;
			}
			if ('externalUrl' in options) {
				body.externalUrl = options.externalUrl ?? null;
			}
			if (options.slug !== undefined) {
				body.slug = options.slug;
			}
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
			editServerError = err instanceof MiruApiError ? err.detail : 'Failed to update server settings';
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

	const canConfirmRemove = $derived(
		removeTarget !== null && removeConfirmName.trim() === removeTarget.name
	);

	async function handleConfirmRemove(e: SubmitEvent) {
		e.preventDefault();
		const target = removeTarget;
		const serverId = target?.id;
		if (!target || !serverId || removeSubmitting || removeConfirmName.trim() !== target.name) return;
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

	async function handleCreateKey(e: SubmitEvent) {
		e.preventDefault();
		createKeyError = null;
		const expiresAtMs = resolveApiKeyExpiresAtMs(
			newKeyExpiryPreset,
			newKeyCustomDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (Number.isNaN(expiresAtMs)) {
			createKeyError = 'Expiration date must be a valid future date.';
			return;
		}
		keySubmitting = true;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/api-keys', {
					body: {
						name: newKeyName.trim(),
						role: newKeyRole,
						expiresAtMs
					}
				})
			);
			createdRawKey = res.rawKey;
			createdRawKeyMode = 'created';
			copied = false;
			createKeyOpen = false;
			newKeyName = '';
			newKeyRole = 'USER';
			newKeyExpiryPreset = 'never';
			newKeyCustomDate = '';
			badgePulses.trigger(`api-key:${res.apiKey.id}`);
			await loadAll();
		} catch (err) {
			createKeyError = err instanceof MiruApiError ? err.detail : 'Failed to create API key';
		} finally {
			keySubmitting = false;
		}
	}

	async function handleRotateKey(e: SubmitEvent) {
		e.preventDefault();
		const target = rotateKeyTarget;
		if (!target || rotateKeySubmitting) return;
		rotateKeyError = null;
		const expiresAtMs = resolveApiKeyExpiresAtMs(
			rotateKeyExpiryPreset,
			rotateKeyCustomDate,
			Date.now(),
			preferencesStore.prefs.timeZone
		);
		if (Number.isNaN(expiresAtMs)) {
			rotateKeyError = 'Expiration date must be a valid future date.';
			return;
		}
		rotateKeySubmitting = true;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/api-keys/{id}/rotate', {
					params: { path: { id: target.id } },
					body: { expiresAtMs }
				})
			);
			createdRawKey = res.rawKey;
			createdRawKeyMode = 'rotated';
			copied = false;
			rotateKeyOpen = false;
			pinRevokedKey(target.id);
			badgePulses.trigger(`api-key:${res.apiKey.id}`);
			badgePulses.trigger(`api-key:${target.id}`);
			await loadAll();
			scheduleRevokedKeySettle(target.id);
		} catch (err) {
			rotateKeyError = err instanceof MiruApiError ? err.detail : 'Failed to rotate API key';
		} finally {
			rotateKeySubmitting = false;
		}
	}

	/** Revokes the key. Resolves to the reason when that did not work, which keeps the confirmation open. */
	async function handleRevokeKey(id: string): Promise<string | null> {
		try {
			const res = await api.DELETE('/api/v1/admin/api-keys/{id}', {
				params: { path: { id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
			pinRevokedKey(id);
			badgePulses.trigger(`api-key:${id}`);
			await loadAll();
			scheduleRevokedKeySettle(id);
			return null;
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to revoke API key';
		}
	}

	function revokeKeyDescription(key: ApiKeyResponse): string {
		const lastUsed = key.lastUsedAtMs
			? `It was last used ${formatTimestamp(key.lastUsedAtMs, preferencesStore.prefs)}.`
			: 'It has not been used yet.';
		const expired = Boolean(key.expiresAtMs && key.expiresAtMs <= Date.now());
		if (expired) {
			return `This ${key.role.toLowerCase()} key is already expired, and revoking marks it permanently inactive. ${lastUsed} This can't be undone.`;
		}
		return `Anything that signs in with this ${key.role.toLowerCase()} key stops working at once. ${lastUsed} This can't be undone: to reconnect, create a new key.`;
	}

	async function copyKey() {
		if (!createdRawKey) return;
		try {
			await navigator.clipboard.writeText(createdRawKey);
			copied = true;
		} catch {
			// ignore clipboard permission issues
		}
	}

</script>

<svelte:head>
	<title>Admin · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		title="Admin"
		subtitle={capabilitiesStore.seerrIntegrationEnabled
			? 'Manage media servers, API keys, guardrails, webhooks, integrations, tasks, backups, and imports'
			: 'Manage media servers, API keys, guardrails, webhooks, tasks, backups, and imports'}
	/>

	{#if error}
		<div
			transition:modalBanner={{ duration: 220 }}
			role="alert"
			class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger"
		>
			{error}
		</div>
	{/if}

	<div class="sticky top-14 z-20 -mx-4 bg-canvas px-4 py-2 md:top-0 md:mx-0 md:px-0">
		<SegmentedControl
			role="tablist"
			idPrefix="admin"
			label="Admin sections"
			options={adminSections}
			value={activeSection}
			onchange={selectSection}
		/>
	</div>

	{#if activeSection !== 'webhooks' && activeSection !== 'integrations' && activeSection !== 'tasks' && activeSection !== 'backups' && activeSection !== 'import'}
	{#key activeSection}
	<div
		role="tabpanel"
		id={`admin-panel-${activeSection}`}
		aria-labelledby={`admin-tab-${activeSection}`}
		class={animateTabPanel ? 'animate-panel-in flex flex-col gap-5' : 'flex flex-col gap-5'}
	>
		{#if activeSection === 'servers'}
			<!-- Media Servers & Readiness -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
				<div class="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-3.5">
					<div class="flex flex-wrap items-center gap-2">
						<Server class="h-4 w-4 shrink-0 text-fg-secondary" />
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Media Servers &amp; Readiness
						</h2>
						{#if adminServersResponse}
							<Tag tone={atServerLimit ? 'warning' : 'neutral'} mono>
								{activeServerCount}/{maxServers} active
							</Tag>
						{:else if adminServersLoading}
							<Skeleton inline rounded="md" class="h-5 w-20" />
						{/if}
					</div>
					<Button
						variant="primary"
						size="sm"
						disabled={!adminServersResponse || !encryptionKeyConfigured || atServerLimit}
						title={adminServersLoading
							? 'Loading media server configuration'
							: !adminServersResponse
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

				{#if adminServersError && adminServers.length > 0}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						role="alert"
						data-testid="admin-servers-error"
						class="flex flex-wrap items-center justify-between gap-2.5 border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
					>
						<div class="flex min-w-0 items-start gap-2">
							<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0" />
							<p class="min-w-0 leading-relaxed break-words">{adminServersError}</p>
						</div>
						<Button
							variant="outline"
							size="sm"
							disabled={adminServersQuery.fetching}
							onclick={() => void adminServersQuery.refetch()}
						>
							<RefreshCw class={cn('h-3.5 w-3.5', adminServersQuery.fetching && 'animate-spin')} />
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

				{#if adminServersResponse}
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
								<p class="font-heading font-semibold text-accent-hi">Environment-managed server configuration active (MEDIA_SERVER_*)</p>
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
							{@const showInlineRemove = !envManaged && !srv.configured && !canReconnectServer(srv) && Boolean(srv.canRemove && srv.id)}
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
													<span class="miru-icon-swap-layer" data-active={copiedTautulliServerId === tautulliCopyKey ? 'true' : 'false'}>
														<Check class="h-3 w-3 text-success" />
													</span>
													<span class="miru-icon-swap-layer" data-active={copiedTautulliServerId !== tautulliCopyKey ? 'true' : 'false'}>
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
				{:else if adminServersResponse}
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
				{:else if adminServersLoading}
					{@const skeletonRowCount = Math.min(Math.max(serversStore.servers.length, 2), 4)}
					<div
						role="status"
						aria-busy="true"
						data-testid="admin-servers-skeleton"
					>
						<span class="sr-only">Checking media server connections…</span>
						<div
							aria-hidden="true"
							class="relative h-0.5 w-full overflow-hidden bg-elevated"
						>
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
				{:else if adminServersError}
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
									{adminServersError}
								</p>
							</div>
						</div>
						<Button
							variant="outline"
							size="sm"
							disabled={adminServersQuery.fetching}
							onclick={() => void adminServersQuery.refetch()}
						>
							<RefreshCw class={cn('h-3.5 w-3.5', adminServersQuery.fetching && 'animate-spin')} />
							Retry
						</Button>
					</div>
				{/if}
			</section>

			<!-- Cross-Server Library Bundles -->
			{#if libraryCapableAdminServers.length >= 2}
				<LibraryBundlesPanel
					servers={adminServers}
					highlighted={highlightBundlesPanel}
				/>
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
							{#each Object.entries(readiness.checks) as [name, check]}
								<StatusBadge tone={check.status === 'healthy' ? 'success' : 'danger'}>
									{formatCheckLabel(name, check.status)}
								</StatusBadge>
							{/each}
						</div>
					{/if}
				</section>
			{/if}
		{:else if activeSection === 'api-keys'}
			<!-- API Keys -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
				<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
					<div class="min-w-0 flex-1">
						<div class="flex flex-wrap items-center gap-2">
							<KeyRound class="h-4 w-4 shrink-0 text-fg-secondary" />
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								API Keys
							</h2>
							{#if apiKeySummaryParts}
								<span
									data-testid="api-keys-summary"
									class="rounded-md bg-elevated px-2 py-0.5 text-xs text-fg-muted"
								>
									{#each apiKeySummaryParts as part, idx (part.label)}{#if idx > 0}{' · '}{/if}<span class="font-mono font-medium text-fg-secondary tabular-nums">{part.count}</span>{' '}{part.label}{/each}
								</span>
							{/if}
						</div>
						<p class="mt-1 text-xs text-fg-muted text-pretty">
							Authenticate scripts, widgets, or integrations via the <code class="font-mono">X-Api-Key</code> or <code class="font-mono">Authorization: Bearer</code> header. Keys are hashed at rest and shown once.
						</p>
					</div>
					<Button
						variant="primary"
						size="sm"
						onclick={() => {
							createKeyError = null;
							createKeyOpen = true;
						}}
						class="self-start shrink-0"
					>
						<KeyRound class="h-3.5 w-3.5" />
						New API Key
					</Button>
				</div>

				{#if createdRawKey}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						class="flex flex-col gap-3 border-b border-border bg-success-soft px-4 py-3.5 sm:flex-row sm:items-end sm:justify-between"
					>
						<div class="min-w-0 flex-1">
							<p class="font-heading text-xs font-semibold text-success text-pretty">
								{createdRawKeyMode === 'rotated'
									? "API key rotated — copy the new secret now, it won't be shown again"
									: "API key created — copy it now, it won't be shown again"}
							</p>
							<p class="mt-2 break-all select-all rounded-lg border border-success/25 bg-surface/85 px-3 py-2 font-mono text-xs font-semibold text-fg-primary">
								{createdRawKey}
							</p>
						</div>
						<div class="flex shrink-0 items-center gap-2">
							<Button variant="outline" size="sm" onclick={copyKey} class="min-h-11 flex-1 sm:flex-none md:min-h-8">
								<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
									<span class="miru-icon-swap-layer" data-active={copied ? 'true' : 'false'}>
										<Check class="h-3.5 w-3.5 text-success" />
									</span>
									<span class="miru-icon-swap-layer" data-active={!copied ? 'true' : 'false'}>
										<Copy class="h-3.5 w-3.5" />
									</span>
								</span>
								<span>{copied ? 'Copied' : 'Copy Key'}</span>
							</Button>
							<Button
								variant="ghost"
								size="sm"
								onclick={() => {
									createdRawKey = null;
									copied = false;
								}}
								aria-label="Dismiss API key banner"
								class="min-h-11 md:min-h-8"
							>
								<X class="h-3.5 w-3.5" />
								Dismiss
							</Button>
						</div>
					</div>
				{/if}

				{#if loading && !hasLoaded}
					<div role="status" aria-busy="true" class="divide-y divide-border">
						<span class="sr-only">Loading API keys…</span>
						{#each [0, 1, 2] as idx (idx)}
							<div class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
								<div class="flex min-w-0 flex-1 flex-col gap-2">
									<div class="flex flex-wrap items-center gap-2">
										<Skeleton class="h-4 w-32" />
										<Skeleton tone="muted" rounded="md" class="h-5 w-14" />
									</div>
									<Skeleton tone="muted" class="h-3.5 w-56 max-w-full" />
								</div>
								<div class="flex items-center gap-2">
									<Skeleton rounded="full" class="h-6 w-16" />
									<Skeleton tone="muted" rounded="lg" class="h-8 w-20 shrink-0" />
									<Skeleton tone="muted" rounded="lg" class="h-8 w-16 shrink-0" />
								</div>
							</div>
						{/each}
					</div>
				{:else if apiKeys.length === 0}
					<div class="p-4">
						<EmptyState compact title="No API keys yet" description="Tools like Kometa, Seerr, or Grafana authenticate with an API key." />
					</div>
				{:else}
					{#if primaryApiKeys.length > 0}
						<div class="divide-y divide-border">
							{#each primaryApiKeys as key (key.id)}
								{@const status = getApiKeyStatus(key)}
								{@const revoked = status === 'REVOKED'}
								{@const expired = status === 'EXPIRED'}
								<div
									animate:flip={{
										duration: (d) => motionDuration(Math.min(380, Math.max(240, Math.sqrt(d) * 16))),
										easing: easeOutQuart
									}}
									out:modalBanner={{ duration: 220, slideY: 0 }}
									class="flex flex-col gap-3 bg-surface px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between"
								>
									<div class="min-w-0 flex-1">
										<div class="flex flex-wrap items-center gap-1.5">
											<p class={cn('font-heading text-sm font-semibold text-pretty', revoked || expired ? 'text-fg-muted line-through' : 'text-fg-primary')}>
												{key.name}
											</p>
											<Tag tone={key.role === 'ADMIN' ? 'primary' : 'neutral'}>
												{key.role === 'ADMIN' ? 'Admin' : 'User'}
											</Tag>
										</div>
										<p class="mt-1 text-xs text-fg-muted text-pretty">
											<span class="font-mono">{key.keyPrefix}…</span>{#if revoked} · Revoked <Timestamp at={key.revokedAtMs} />{#if key.lastUsedAtMs} · Last used <Timestamp at={key.lastUsedAtMs} />{/if}{:else} · {#if key.lastUsedAtMs}Last used <Timestamp at={key.lastUsedAtMs} />{:else}Never used{/if} · {formatApiKeyExpiry(key.expiresAtMs, Date.now(), preferencesStore.prefs)}{/if}
										</p>
									</div>
									<div class="flex flex-wrap items-center justify-between gap-2 sm:shrink-0 sm:justify-end">
										<StatusBadge
											tone={revoked ? 'danger' : expired ? 'warning' : 'success'}
											confirmPulse={badgePulses.get(`api-key:${key.id}`)}
										>
											{apiKeyStatusLabel(status)}
										</StatusBadge>
										{#if !revoked}
											<div class="flex items-center gap-2">
												<Button
													type="button"
													variant="outline"
													size="sm"
													aria-label={`Rotate API key ${key.name}`}
													onclick={() => openRotateKeyModal(key)}
													class="min-h-11 md:min-h-8"
												>
													<RefreshCw class="h-3.5 w-3.5" aria-hidden="true" />
													Rotate
												</Button>
												<ConfirmDestructiveButton
													id={`revoke-key-${key.id}`}
													title={`Revoke API key '${key.name}'?`}
													target={`${key.keyPrefix}…`}
													description={revokeKeyDescription(key)}
													confirmLabel="Revoke API key"
													busyLabel="Revoking…"
													triggerLabel={`Revoke API key ${key.name}`}
													holdToConfirm
													onconfirm={() => handleRevokeKey(key.id)}
												>
													Revoke
												</ConfirmDestructiveButton>
											</div>
										{/if}
									</div>
								</div>
							{/each}
						</div>
					{:else if settledRevokedApiKeys.length > 0}
						<div class="px-4 py-4 text-xs text-fg-muted">
							No active API keys. Create a new key above, or inspect previously revoked keys below.
						</div>
					{/if}

					{#if settledRevokedApiKeys.length > 0}
						<div class="border-t border-border">
							<button
								bind:this={revokedKeysToggleEl}
								type="button"
								data-testid="revoked-api-keys-toggle"
								aria-expanded={revokedKeysExpanded}
								aria-controls="admin-revoked-api-keys"
								onclick={toggleRevokedKeys}
								class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-3 bg-elevated/40 px-4 py-2.5 text-left transition-colors hover:bg-elevated/75 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring md:min-h-9"
							>
								<span class="flex items-center gap-2">
									<span class="font-heading text-xs font-semibold text-fg-secondary">
										Revoked keys
									</span>
									<span class="rounded-md bg-subtle px-1.5 py-0.5 font-mono text-xs text-fg-muted tabular-nums">
										{settledRevokedApiKeys.length}
									</span>
								</span>
								<span class="inline-flex items-center gap-1.5 text-xs font-medium text-fg-muted">
									<span>{revokedKeysExpanded ? 'Hide' : 'Show'}</span>
									<ChevronDown
										aria-hidden="true"
										class={cn(
											'h-3.5 w-3.5 transition-transform duration-200 ease-[var(--ease-in-out)] motion-reduce:transition-none',
											revokedKeysExpanded && 'rotate-180'
										)}
									/>
								</span>
							</button>

							{#if revokedKeysExpanded}
								<div
									id="admin-revoked-api-keys"
									transition:modalBanner={{ duration: 220, slideY: 0 }}
									class="divide-y divide-border border-t border-border"
								>
									{#each settledRevokedApiKeys as key (key.id)}
										<div
											in:modalBanner={{ duration: 220, slideY: 0 }}
											class="flex flex-col gap-2.5 bg-elevated/20 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between sm:gap-3"
										>
											<div class="min-w-0 flex-1">
												<div class="flex flex-wrap items-center gap-1.5">
													<p class="font-heading text-sm font-semibold text-fg-muted line-through text-pretty">
														{key.name}
													</p>
													<Tag tone={key.role === 'ADMIN' ? 'primary' : 'neutral'}>
														{key.role === 'ADMIN' ? 'Admin' : 'User'}
													</Tag>
												</div>
												<p class="mt-1 text-xs text-fg-muted text-pretty">
													<span class="font-mono">{key.keyPrefix}…</span> · Revoked <Timestamp at={key.revokedAtMs} />{#if key.lastUsedAtMs} · Last used <Timestamp at={key.lastUsedAtMs} />{/if}
												</p>
											</div>
											<div class="flex shrink-0 items-center gap-2">
												<StatusBadge tone="danger">
													{apiKeyStatusLabel('REVOKED')}
												</StatusBadge>
											</div>
										</div>
									{/each}
								</div>
							{/if}
						</div>
					{/if}
				{/if}
			</section>
		{:else if activeSection === 'guardrails'}
			<!-- Stream Guardrails -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
				<div class="border-b border-border px-4 py-3.5">
					<div class="flex items-center gap-2">
						<ShieldAlert class="h-4 w-4 shrink-0 text-fg-secondary" />
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Stream Guardrails
						</h2>
					</div>
					<p class="mt-0.5 text-xs text-fg-muted text-pretty">
						Automatically warn or stop streams that break a rule. Every rule starts disabled so you can test with Dry-Run Warn before enforcing.
					</p>
				</div>

				{#if guardrailNotice}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						role="status"
						class="flex items-start justify-between gap-3 border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success"
					>
						<p class="leading-relaxed">{guardrailNotice}</p>
						<button
							type="button"
							aria-label="Dismiss guardrail notice"
							onclick={() => (guardrailNotice = null)}
							class="inline-flex h-6 w-6 shrink-0 cursor-pointer items-center justify-center rounded text-success/80 hover:text-success focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-3.5 w-3.5" />
						</button>
					</div>
				{/if}

				{#if guardrailError}
					<div
						transition:modalBanner={{ duration: 220, slideY: 0 }}
						role="alert"
						class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
					>
						{guardrailError}
					</div>
				{/if}

				{#if guardrails.length > 0}
					<div class="divide-y divide-border">
						{#each guardrails as rule (rule.ruleType)}
							{@const isEditing = editRuleTarget?.ruleType === rule.ruleType}
							{@const hasThreshold = rule.ruleType !== 'TRANSCODE_4K'}
							<div
								class={cn(
									'px-4 py-3.5 transition-colors duration-150 motion-reduce:transition-none',
									isEditing && 'bg-elevated/40'
								)}
							>
								<div class="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
									<div class="min-w-0 flex-1 space-y-1.5">
										<div class="flex flex-wrap items-center gap-1.5">
											<h3 class="font-heading text-sm font-semibold text-fg-primary">
												{guardrailTitle(rule.ruleType)}
											</h3>
											<StatusBadge
												tone={guardrailModeTone(rule.mode)}
												confirmPulse={badgePulses.get(`guardrail:${rule.ruleType}`)}
											>
												{guardrailModeLabel(rule.mode)}
											</StatusBadge>
											<Tag tone="neutral">{guardrailThresholdLabel(rule)}</Tag>
											{#if rule.isOverridden}
												<Tag tone="neutral">Configured</Tag>
											{/if}
										</div>
										<p class="text-xs text-fg-secondary text-pretty" title={rule.message}>
											&ldquo;{rule.message}&rdquo;
										</p>
										<p class="text-xs text-fg-muted">
											{#if rule.updatedAtMs}
												Updated <Timestamp at={rule.updatedAtMs} />{rule.updatedBy ? ` · ${rule.updatedBy}` : ''}
											{:else}
												Environment default
											{/if}
										</p>
									</div>

									<div class="flex shrink-0 items-center">
										<Button
											id={`guardrail-toggle-${rule.ruleType}`}
											variant={isEditing ? 'secondary' : 'outline'}
											size="sm"
											aria-expanded={isEditing}
											aria-controls={`guardrail-editor-${rule.ruleType}`}
											disabled={editRuleSubmitting && !isEditing}
											onclick={() => openEditGuardrail(rule)}
										>
											{#if isEditing}
												<X class="h-3.5 w-3.5" />
												Close
											{:else}
												<SlidersHorizontal class="h-3.5 w-3.5" />
												Configure
											{/if}
										</Button>
									</div>
								</div>

								{#if isEditing && editRuleTarget}
									<div
										id={`guardrail-editor-${rule.ruleType}`}
										transition:modalBanner={{ duration: 220, slideY: 0 }}
										class="mt-3.5 border-t border-border/80 pt-3.5"
									>
										<form
											aria-label={`Configure ${guardrailTitle(rule.ruleType)}`}
											onsubmit={handleSaveGuardrail}
											use:guardrailShortcuts
											class="flex flex-col gap-3.5"
										>
											{#if editRuleError}
												<div
													transition:modalBanner={{ duration: 200 }}
													role="alert"
													class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger"
												>
													{editRuleError}
												</div>
											{/if}

											<div
												class={cn(
													'grid grid-cols-1 gap-4',
													hasThreshold && 'md:grid-cols-[minmax(0,1.15fr)_minmax(0,0.85fr)]'
												)}
											>
												<div class="flex flex-col gap-1.5">
													<span class="font-heading text-xs font-semibold text-fg-primary">Rule Mode</span>
													<div class={cn(!hasThreshold && 'max-w-md')}>
														<SegmentedControl
															options={GUARDRAIL_MODE_OPTIONS}
															value={editRuleMode}
															onchange={(mode) => (editRuleMode = mode)}
															label="Guardrail rule mode"
															fullWidth
														/>
													</div>
													<span
														class={cn(
															'text-xs',
															editRuleMode === 'ENFORCE' ? 'font-medium text-danger' : 'text-fg-muted'
														)}
													>
														{guardrailModeDescription(editRuleMode)}
													</span>
												</div>

												{#if rule.ruleType === 'PAUSED_TIMEOUT'}
													<label class="flex flex-col gap-1.5">
														<span class="font-heading text-xs font-semibold text-fg-primary">
															Paused Threshold (minutes)
														</span>
														<input
															type="number"
															min={1}
															max={1440}
															required
															bind:value={editRuleThreshold}
															class="h-9 rounded-lg border border-input-border bg-canvas px-3 py-1.5 font-mono text-sm tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
														/>
														<span class="text-xs text-fg-muted">
															Continuous paused minutes before triggering (1–1440; resets when resumed).
														</span>
													</label>
												{:else if rule.ruleType === 'CONCURRENT_STREAMS'}
													<label class="flex flex-col gap-1.5">
														<span class="font-heading text-xs font-semibold text-fg-primary">
															Max Concurrent Streams Per User
														</span>
														<input
															type="number"
															min={1}
															max={50}
															required
															bind:value={editRuleThreshold}
															class="h-9 rounded-lg border border-input-border bg-canvas px-3 py-1.5 font-mono text-sm tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
														/>
														<span class="text-xs text-fg-muted">
															Oldest active streams are kept; newest excess streams are targeted (1–50).
														</span>
													</label>
												{/if}
											</div>

											<div class="flex flex-col gap-1">
												<div class="flex items-center justify-between gap-2">
													<label for="guardrail-message-input" class="font-heading text-xs font-semibold text-fg-primary">
														Viewer Message
													</label>
													<button
														type="button"
														onclick={() => {
															if (editRuleTarget) editRuleMessage = editRuleTarget.defaultMessage;
														}}
														class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-medium text-accent-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
													>
														Reset to default
													</button>
												</div>
												<textarea
													id="guardrail-message-input"
													rows={2}
													maxlength={500}
													bind:value={editRuleMessage}
													class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
												></textarea>
												<span class="text-xs text-fg-muted">
													Shown to the viewer on termination (<span class="font-mono tabular-nums">{editRuleMessage.length}/500</span>).
												</span>
											</div>

											<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border/70 pt-3">
												<span class="inline-flex items-center gap-1.5 text-xs text-fg-muted">
													{#if editRuleDirty}
														<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
														<span class="font-medium text-fg-secondary">Unsaved changes</span>
													{:else}
														No unsaved changes
													{/if}
												</span>
												<div class="flex items-center gap-2">
													<Button
														type="button"
														variant="ghost"
														size="sm"
														disabled={editRuleSubmitting}
														onclick={() => closeEditGuardrail(true)}
													>
														Cancel
													</Button>
													<Button type="submit" variant="primary" size="sm" disabled={editRuleSubmitting}>
														{editRuleSubmitting ? 'Saving…' : 'Save Rule'}
													</Button>
												</div>
											</div>
										</form>
									</div>
								{/if}
							</div>
						{/each}
					</div>
				{:else if loading}
					<div role="status" aria-busy="true" class="divide-y divide-border">
						<span class="sr-only">Loading guardrail rules…</span>
						{#each [0, 1, 2] as idx (idx)}
							<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3.5">
								<div class="flex min-w-0 flex-1 flex-col gap-2">
									<div class="flex flex-wrap items-center gap-2">
										<Skeleton class="h-4 w-40" />
										<Skeleton rounded="full" class="h-5 w-16" />
										<Skeleton tone="muted" rounded="md" class="h-5 w-20" />
									</div>
									<Skeleton tone="muted" class="h-3.5 w-64 max-w-full" />
								</div>
								<div class="flex items-center gap-2">
									<Skeleton tone="muted" rounded="lg" class="h-8 w-16" />
									<Skeleton tone="muted" rounded="lg" class="h-8 w-8" />
								</div>
							</div>
						{/each}
					</div>
				{/if}
			</section>

			<!-- Termination & Guardrail Audit Log -->
			<section
				use:smoothResize={{ duration: 220 }}
				class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
			>
				<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
					<div class="min-w-0">
						<div class="flex items-center gap-2">
							<h3 class="font-heading text-sm font-semibold text-fg-primary">
								Termination &amp; Guardrail Audit Log
							</h3>
							<Tag tone="neutral" mono>{auditTotalCount}</Tag>
						</div>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Recent manual stream terminations and guardrail triggers.
						</p>
					</div>
					<div class="flex flex-wrap items-center gap-1.5">
						<SegmentedControl
							options={AUDIT_SOURCE_OPTIONS}
							value={auditSourceFilter}
							onchange={(source) => {
								if (source === auditSourceFilter) return;
								void loadAudit(source, 0);
							}}
							label="Audit log source"
						/>
						<Button
							variant="outline"
							size="sm"
							disabled={auditLoading}
							onclick={() => void loadAudit(auditSourceFilter, auditOffset, { animate: true })}
						>
							<RefreshCw class={cn('h-3.5 w-3.5', auditLoading && 'animate-spin motion-reduce:animate-none')} />
							Refresh
						</Button>
					</div>
				</div>

				{#if auditEntries.length === 0}
					<div class="p-4">
						{#if loadedAuditSourceFilter !== 'ALL'}
							<EmptyState
								compact
								title="No audit events match this filter"
								action={{ label: 'Show all sources', onclick: () => void loadAudit('ALL', 0) }}
								class="py-4"
							/>
						{:else}
							<EmptyState
								compact
								title="No terminations or guardrail events yet"
								description="Manual terminations from Live Activity and triggered guardrail rules will appear here."
								class="py-4"
							/>
						{/if}
					</div>
				{:else}
					<div
						class={cn('divide-y divide-border transition-opacity duration-150', auditRefreshing && 'opacity-65')}
					>
						{#each auditEntries as entry (entry.id)}
							{@const arrived = auditArrivals.arrivedIds.has(entry.id)}
							{@const arrivalIdx = auditArrivals.arrivalIndex(entry.id)}
							<div
								data-arrived={arrived ? 'true' : undefined}
								in:logEventIn={{
									duration: arrived ? 220 : 0,
									delay: arrived && arrivalIdx >= 0 ? Math.min(arrivalIdx * 30, 120) : 0
								}}
								out:logEventOut={{ duration: auditArrivals.hasArrivals ? 140 : 0 }}
								animate:flip={{
									duration: () => (auditArrivals.hasArrivals ? motionDuration(220) : 0),
									easing: easeOutQuart
								}}
								class={cn('flex flex-col gap-1.5 px-4 py-3 text-xs', arrived && 'miru-log-arrived')}
							>
								<div class="flex flex-wrap items-center justify-between gap-2">
									<div class="flex flex-wrap items-center gap-1.5">
										<StatusBadge tone={auditActionTone(entry.action)}>
											{auditActionLabel(entry.action)}
										</StatusBadge>
										<span class="font-heading font-semibold text-fg-primary">
											{entry.actorName}
										</span>
										<span class="text-fg-muted">→</span>
										<span class="font-heading font-semibold text-accent-hi">
											{entry.targetUsername || entry.targetUserId || 'Unknown user'}
										</span>
										<span class="text-fg-secondary">· {entry.mediaTitle}</span>
										{#if entry.videoResolution || entry.streamDecision}
											<Tag tone="neutral">
												{[entry.videoResolution?.toUpperCase(), formatStreamDecision(entry.streamDecision)]
													.filter(Boolean)
													.join(' · ')}
											</Tag>
										{/if}
									</div>
									<span class="font-mono text-xs text-fg-muted">
										<Timestamp at={entry.createdAtMs} />
									</span>
								</div>
								<p class="text-xs text-fg-secondary">
									&ldquo;{entry.reason}&rdquo;
								</p>
								{#if entry.errorDetail}
									<p class="font-mono text-xs text-danger">
										Error: {entry.errorDetail}
									</p>
								{/if}
							</div>
						{/each}
					</div>

					{#if auditTotalCount > AUDIT_PAGE_SIZE}
						<div class="flex items-center justify-between border-t border-border px-4 py-2.5 text-xs text-fg-muted">
							<span class="font-mono tabular-nums">
								Showing {auditOffset + 1}–{Math.min(auditOffset + auditEntries.length, auditTotalCount)} of {auditTotalCount}
							</span>
							<div class="flex items-center gap-1.5">
								<Button
									variant="outline"
									size="sm"
									disabled={!canPrevAuditPage || auditRefreshing}
									onclick={() => void loadAudit(auditSourceFilter, Math.max(0, auditOffset - AUDIT_PAGE_SIZE))}
								>
									Previous
								</Button>
								<Button
									variant="outline"
									size="sm"
									disabled={!canNextAuditPage || auditRefreshing}
									onclick={() => void loadAudit(auditSourceFilter, auditOffset + AUDIT_PAGE_SIZE)}
								>
									Next
								</Button>
							</div>
						</div>
					{/if}
				{/if}
			</section>
		{/if}
	</div>
	{/key}
	{/if}

	{#if importMounted}
		<div
			role="tabpanel"
			id="admin-panel-import"
			aria-labelledby="admin-tab-import"
			hidden={activeSection !== 'import'}
			class={activeSection === 'import'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-4'
					: 'flex flex-col gap-4'
				: 'hidden'}
		>
			<div class="flex flex-col gap-2">
				<div
					role="tablist"
					aria-label="History import and cleanup"
					class="miru-no-scrollbar flex items-center gap-1 overflow-x-auto border-b border-border"
				>
					{#each IMPORT_SOURCE_TABS as tab, idx (tab.value)}
						{@const active = importSource === tab.value}
						{@const hasActivity = importActivityBySource[tab.value]}
						<button
							bind:this={importTabButtons[idx]}
							type="button"
							id={`import-tab-${tab.value}`}
							role="tab"
							aria-selected={active}
							aria-controls={`import-panel-${tab.value}`}
							tabindex={active ? 0 : -1}
							onclick={() => selectImportSource(tab.value)}
							onkeydown={(e) => handleImportTabKeydown(e, tab.value)}
							class={active
								? 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-accent px-3 py-2 font-heading text-xs font-semibold whitespace-nowrap text-accent-hi transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'
								: 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-transparent px-3 py-2 font-heading text-xs font-medium whitespace-nowrap text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'}
						>
							<span>{tab.label}</span>
							{#if hasActivity}
								<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
								<span class="sr-only">(active job)</span>
							{/if}
						</button>
					{/each}

					<span aria-hidden="true" class="mx-1.5 h-5 w-px shrink-0 bg-border"></span>

					<button
						bind:this={importTabButtons[3]}
						type="button"
						id="import-tab-reconcile"
						role="tab"
						aria-selected={importSource === 'reconcile'}
						aria-controls="import-panel-reconcile"
						tabindex={importSource === 'reconcile' ? 0 : -1}
						onclick={() => selectImportSource('reconcile')}
						onkeydown={(e) => handleImportTabKeydown(e, 'reconcile')}
						class={importSource === 'reconcile'
							? 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-accent px-3 py-2 font-heading text-xs font-semibold whitespace-nowrap text-accent-hi transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'
							: 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-transparent px-3 py-2 font-heading text-xs font-medium whitespace-nowrap text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'}
					>
						<Layers aria-hidden="true" class="h-3.5 w-3.5 shrink-0" />
						<span>Deduplicate</span>
						{#if importActivityBySource.reconcile}
							<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
							<span class="sr-only">(active preview or cleanup)</span>
						{/if}
					</button>
				</div>

				<p class="text-xs text-fg-muted text-pretty">
					Recommended order: import Tautulli or Tracearr first for full codec details, backfill missing plays from Media Server, then run Deduplicate.
				</p>
			</div>

			{#if !importDefaultResolved}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading import options…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}

			{#if visitedImportSources.server}
				<div
					role="tabpanel"
					id="import-panel-server"
					aria-labelledby="import-tab-server"
					hidden={importSource !== 'server'}
					class={importSource === 'server' ? '' : 'hidden'}
				>
					{#if serverHistoryImportPanel.Component}
						{@const ServerHistoryImportPanel = serverHistoryImportPanel.Component}
						<ServerHistoryImportPanel
							servers={adminServers}
							initialServerRef={importServerRef}
							onServerRefChange={handleImportServerRefChange}
							onSwitchSource={(next) => selectImportSource(next)}
							onImportCompleted={invalidatePostImportQueries}
							onActivityChange={(active) => setImportSourceActivity('server', active)}
						/>
					{:else if serverHistoryImportPanel.error}
						<LazyLoadFallback
							variant="panel"
							label="Media Server history import"
							error={serverHistoryImportPanel.error}
							onretry={() => void serverHistoryImportPanel.retry()}
						/>
					{:else}
						<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
							<span class="sr-only">Loading Media Server import…</span>
							<Skeleton class="h-4 w-44" />
							<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
							<Skeleton tone="muted" class="h-9 w-64" />
						</div>
					{/if}
				</div>
			{/if}

			{#if visitedImportSources.tautulli}
				<div
					role="tabpanel"
					id="import-panel-tautulli"
					aria-labelledby="import-tab-tautulli"
					hidden={importSource !== 'tautulli'}
					class={importSource === 'tautulli' ? '' : 'hidden'}
				>
					{#if tautulliImportPanel.Component}
						{@const TautulliImportPanel = tautulliImportPanel.Component}
						<TautulliImportPanel
							servers={adminServers}
							onImportCompleted={invalidatePostImportQueries}
							onActivityChange={(active) => setImportSourceActivity('tautulli', active)}
						/>
					{:else if tautulliImportPanel.error}
						<LazyLoadFallback
							variant="panel"
							label="Tautulli import"
							error={tautulliImportPanel.error}
							onretry={() => void tautulliImportPanel.retry()}
						/>
					{:else}
						<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
							<span class="sr-only">Loading Tautulli import…</span>
							<Skeleton class="h-4 w-44" />
							<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
							<Skeleton tone="muted" class="h-9 w-64" />
						</div>
					{/if}
				</div>
			{/if}

			{#if visitedImportSources.tracearr}
				<div
					role="tabpanel"
					id="import-panel-tracearr"
					aria-labelledby="import-tab-tracearr"
					hidden={importSource !== 'tracearr'}
					class={importSource === 'tracearr' ? '' : 'hidden'}
				>
					{#if tracearrImportPanel.Component}
						{@const TracearrImportPanel = tracearrImportPanel.Component}
						<TracearrImportPanel
							onImportCompleted={async (report) => {
								if (
									!report ||
									report.historyImported > 0 ||
									(report.historyUpgraded ?? 0) > 0 ||
									report.servers.some((srv) => srv.createdPlaceholder)
								) {
									await invalidatePostImportQueries();
								}
							}}
							onActivityChange={(active) => setImportSourceActivity('tracearr', active)}
						/>
					{:else if tracearrImportPanel.error}
						<LazyLoadFallback
							variant="panel"
							label="Tracearr import"
							error={tracearrImportPanel.error}
							onretry={() => void tracearrImportPanel.retry()}
						/>
					{:else}
						<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
							<span class="sr-only">Loading Tracearr import…</span>
							<Skeleton class="h-4 w-44" />
							<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
							<Skeleton tone="muted" class="h-9 w-64" />
						</div>
					{/if}
				</div>
			{/if}

			{#if visitedImportSources.reconcile}
				<div
					role="tabpanel"
					id="import-panel-reconcile"
					aria-labelledby="import-tab-reconcile"
					hidden={importSource !== 'reconcile'}
					class={importSource === 'reconcile' ? '' : 'hidden'}
				>
					{#if duplicateReconciliationPanel.Component}
						{@const DuplicateReconciliationPanel = duplicateReconciliationPanel.Component}
						<DuplicateReconciliationPanel
							servers={adminServers}
							onReconcileCompleted={invalidatePostImportQueries}
							onNavigateToBackups={() => selectSection('backups')}
							onActivityChange={(active) => setImportSourceActivity('reconcile', active)}
						/>
					{:else if duplicateReconciliationPanel.error}
						<LazyLoadFallback
							variant="panel"
							label="Duplicate Reconciliation"
							error={duplicateReconciliationPanel.error}
							onretry={() => void duplicateReconciliationPanel.retry()}
						/>
					{:else}
						<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
							<span class="sr-only">Loading Duplicate Reconciliation…</span>
							<Skeleton class="h-4 w-44" />
							<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
							<Skeleton tone="muted" class="h-9 w-64" />
						</div>
					{/if}
				</div>
			{/if}
		</div>
	{/if}

	{#if webhooksMounted}
		<div
			role="tabpanel"
			id="admin-panel-webhooks"
			aria-labelledby="admin-tab-webhooks"
			hidden={activeSection !== 'webhooks'}
			class={activeSection === 'webhooks'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-5'
					: 'flex flex-col gap-5'
				: 'hidden'}
		>
			<!-- Outbound Webhooks -->
			{#if webhooksPanel.Component}
				{@const WebhooksPanel = webhooksPanel.Component}
				<WebhooksPanel servers={adminServers} />
			{:else if webhooksPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Outbound Webhooks"
					error={webhooksPanel.error}
					onretry={() => void webhooksPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Outbound Webhooks…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<Skeleton class="h-20 w-full rounded-lg" />
				</div>
			{/if}
		</div>
	{/if}

	{#if capabilitiesStore.seerrIntegrationEnabled && integrationsMounted}
		<div
			role="tabpanel"
			id="admin-panel-integrations"
			aria-labelledby="admin-tab-integrations"
			hidden={activeSection !== 'integrations'}
			class={activeSection === 'integrations'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-5'
					: 'flex flex-col gap-5'
				: 'hidden'}
		>
			<!-- External Integrations -->
			{#if integrationsPanel.Component}
				{@const IntegrationsPanel = integrationsPanel.Component}
				<IntegrationsPanel onOpenTasks={() => selectSection('tasks')} />
			{:else if integrationsPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Integrations"
					error={integrationsPanel.error}
					onretry={() => void integrationsPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Integrations…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<Skeleton class="h-20 w-full rounded-lg" />
				</div>
			{/if}
		</div>
	{/if}

	{#if tasksMounted}
		<div
			role="tabpanel"
			id="admin-panel-tasks"
			aria-labelledby="admin-tab-tasks"
			hidden={activeSection !== 'tasks'}
			class={activeSection === 'tasks'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-5'
					: 'flex flex-col gap-5'
				: 'hidden'}
		>
			<!-- Scheduled Tasks -->
			{#if scheduledTasksPanel.Component}
				{@const ScheduledTasksPanel = scheduledTasksPanel.Component}
				<ScheduledTasksPanel />
			{:else if scheduledTasksPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Scheduled Tasks"
					error={scheduledTasksPanel.error}
					onretry={() => void scheduledTasksPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Scheduled Tasks…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<Skeleton class="h-20 w-full rounded-lg" />
				</div>
			{/if}
		</div>
	{/if}

	{#if backupsMounted}
		<div
			role="tabpanel"
			id="admin-panel-backups"
			aria-labelledby="admin-tab-backups"
			hidden={activeSection !== 'backups'}
			class={activeSection === 'backups'
				? animateTabPanel
					? 'animate-panel-in flex flex-col gap-5'
					: 'flex flex-col gap-5'
				: 'hidden'}
		>
			<!-- Database Backups -->
			{#if backupsPanel.Component}
				{@const BackupsPanel = backupsPanel.Component}
				<BackupsPanel />
			{:else if backupsPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Database Backups"
					error={backupsPanel.error}
					onretry={() => void backupsPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Database Backups…</span>
					<Skeleton class="h-4 w-40" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
					<Skeleton class="h-20 w-full rounded-lg" />
				</div>
			{/if}
		</div>
	{/if}
</div>

<!-- Add / Reconnect Media Server Modal -->
{#if addServerModal.Component}
	{@const AddServerModal = addServerModal.Component}
	<AddServerModal
		bind:open={addServerOpen}
		mode={addServerMode}
		existingServers={adminServers}
		availableProviders={adminServersResponse?.availableProviders}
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
		onOpenHistoryImport={openServerHistoryImport}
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

<!-- Create API Key Modal -->
<Modal
	bind:open={createKeyOpen}
	onOpenChange={(v) => {
		if (keySubmitting) return;
		createKeyOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !createKeyOpen) createKeyError = null;
	}}
	size="md"
	busy={keySubmitting}
	onsubmit={handleCreateKey}
	autoFocusSelector="#new-api-key-name-input"
	title="Create API Key"
	description="Authenticate scripts, widgets, or integrations like Kometa and Seerr"
>
	{#snippet banner()}
		{#if createKeyError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{createKeyError}
			</div>
		{/if}
	{/snippet}

	<div class="flex flex-col gap-4">
		{#if authStore.authMode === 'none'}
			<div
				role="note"
				class="flex items-start gap-2.5 rounded-xl border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
				<p class="text-pretty">
					<strong class="font-heading font-semibold text-fg-primary">Authentication is disabled</strong>
					(<code class="font-mono text-fg-primary">AUTH_MODE=none</code>). All API requests currently have full admin access, including <span class="font-medium text-fg-primary">User</span> keys. Key validation and role restrictions apply automatically once you switch to <code class="font-mono text-fg-primary">local</code> or <code class="font-mono text-fg-primary">oidc</code> auth.
				</p>
			</div>
		{/if}

		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Key Name</span>
			<input
				id="new-api-key-name-input"
				type="text"
				required
				placeholder="e.g. Homepage Widget"
				bind:value={newKeyName}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>

		<div class="flex flex-col gap-1.5">
			<span class="font-heading text-xs font-semibold text-fg-primary">Role</span>
			<SegmentedControl
				options={ROLE_OPTIONS}
				value={newKeyRole}
				onchange={(role) => (newKeyRole = role)}
				label="API key role"
				fullWidth
			/>
			<span class="text-xs text-fg-muted text-pretty">{newKeyRoleDescription}</span>
		</div>

		<div class="flex flex-col gap-1">
			<label for="new-api-key-expiry" class="font-heading text-xs font-semibold text-fg-primary">
				Expiration
			</label>
			<Select
				id="new-api-key-expiry"
				options={API_KEY_EXPIRY_PRESETS}
				bind:value={newKeyExpiryPreset}
				openUpOnMobile
			/>
			<span class="text-xs text-fg-muted">
				{#if newKeyExpiryPreview.timestamp}
					{newKeyExpiryPreview.text} <span class="font-mono tabular-nums">{newKeyExpiryPreview.timestamp}</span>.
				{:else}
					{newKeyExpiryPreview.text}
				{/if}
			</span>
		</div>

		{#if newKeyExpiryPreset === 'custom'}
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Custom Expiration Date</span>
				<input
					type="date"
					required
					bind:value={newKeyCustomDate}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>
		{/if}
	</div>

	{#snippet footer()}
		<span class="text-xs text-fg-muted">The raw key is shown once after creation.</span>
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={keySubmitting}
				onclick={() => (createKeyOpen = false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={keySubmitting}>
				{keySubmitting ? 'Generating…' : 'Generate API Key'}
			</Button>
		</div>
	{/snippet}
</Modal>

<!-- Rotate API Key Modal -->
<Modal
	bind:open={rotateKeyOpen}
	onOpenChange={(v) => {
		if (rotateKeySubmitting) return;
		rotateKeyOpen = v;
	}}
	onOpenChangeComplete={(v) => {
		if (!v && !rotateKeyOpen) {
			rotateKeyError = null;
			rotateKeyTarget = null;
		}
	}}
	size="md"
	busy={rotateKeySubmitting}
	onsubmit={handleRotateKey}
	title="Rotate API Key"
	description={rotateKeyTarget && getApiKeyStatus(rotateKeyTarget) === 'EXPIRED'
		? "Issue a fresh active secret using this key's name and role."
		: 'Issue a replacement secret and immediately revoke the current key.'}
>
	{#snippet banner()}
		{#if rotateKeyError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{rotateKeyError}
			</div>
		{/if}
	{/snippet}

	{#if rotateKeyTarget}
		{@const rotateTargetStatus = getApiKeyStatus(rotateKeyTarget)}
		<div class="flex flex-col gap-4">
			<div class="flex items-start justify-between gap-3 rounded-xl bg-elevated/60 px-3.5 py-2.5">
				<div class="min-w-0 flex-1">
					<div class="flex flex-wrap items-center gap-1.5">
						<p class="font-heading text-sm font-semibold text-fg-primary text-pretty">
							{rotateKeyTarget.name}
						</p>
						<Tag tone={rotateKeyTarget.role === 'ADMIN' ? 'primary' : 'neutral'}>
							{rotateKeyTarget.role === 'ADMIN' ? 'Admin' : 'User'}
						</Tag>
					</div>
					<p class="mt-0.5 font-mono text-xs text-fg-muted">
						{rotateKeyTarget.keyPrefix}…
					</p>
				</div>
				<StatusBadge tone={rotateTargetStatus === 'EXPIRED' ? 'warning' : 'success'} class="shrink-0">
					{apiKeyStatusLabel(rotateTargetStatus)}
				</StatusBadge>
			</div>

			{#if rotateTargetStatus === 'EXPIRED'}
				<div
					role="note"
					class="rounded-xl bg-elevated/45 px-3.5 py-2.5 text-xs text-fg-secondary text-pretty"
				>
					This key has expired. Rotating issues a fresh active secret with the same name and role, and archives the expired key under <strong class="font-heading font-semibold text-fg-primary">Revoked keys</strong>.
				</div>
			{:else}
				<div
					role="note"
					class="flex items-start gap-2.5 rounded-xl border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs text-fg-secondary"
				>
					<AlertTriangle aria-hidden="true" class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
					<p class="text-pretty">
						<strong class="font-heading font-semibold text-fg-primary">Current key stops working immediately.</strong>
						Rotating revokes <code class="font-mono text-fg-primary">{rotateKeyTarget.keyPrefix}…</code> as soon as the replacement is generated — update any integrations using it with the new secret.
					</p>
				</div>
			{/if}

			<div class="flex flex-col gap-1">
				<label for="rotate-api-key-expiry" class="font-heading text-xs font-semibold text-fg-primary">
					New Expiration
				</label>
				<Select
					id="rotate-api-key-expiry"
					options={API_KEY_EXPIRY_PRESETS}
					bind:value={rotateKeyExpiryPreset}
					openUpOnMobile
				/>
				<span class="text-xs text-fg-muted">
					{#if rotateKeyExpiryPreview.timestamp}
						{rotateKeyExpiryPreview.text} <span class="font-mono tabular-nums">{rotateKeyExpiryPreview.timestamp}</span>.
					{:else}
						{rotateKeyExpiryPreview.text}
					{/if}
				</span>
			</div>

			{#if rotateKeyExpiryPreset === 'custom'}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Custom Expiration Date</span>
					<input
						type="date"
						required
						bind:value={rotateKeyCustomDate}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
				</label>
			{/if}
		</div>
	{/if}

	{#snippet footer()}
		<span class="text-xs text-fg-muted">The new raw key is shown once after rotation.</span>
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={rotateKeySubmitting}
				onclick={() => (rotateKeyOpen = false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={rotateKeySubmitting}>
				{rotateKeySubmitting ? 'Rotating…' : 'Rotate API Key'}
			</Button>
		</div>
	{/snippet}
</Modal>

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
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Server Name
				</span>
				<input
					id="edit-server-name-input"
					type="text"
					required
					maxlength={128}
					placeholder={editServerTarget.serverType === 'plex'
						? 'e.g. Living Room Plex'
						: editServerTarget.serverType === 'silo'
							? 'e.g. Home Silo'
							: editServerTarget.serverType === 'jellyfin'
								? 'e.g. Home Jellyfin'
								: 'e.g. Home Media Server'}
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
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Server Slug
				</span>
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
					placeholder={editServerTarget.serverType === 'plex'
						? 'https://plex.example.com'
						: editServerTarget.serverType === 'silo'
							? 'https://silo.example.com'
							: editServerTarget.serverType === 'jellyfin'
								? 'https://jellyfin.example.com'
								: 'https://media.example.com'}
					bind:value={editServerExternalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					{#if editServerTarget.serverType === 'plex'}
						Browser-reachable URL (e.g. <code class="font-mono">https://plex.example.com</code> or <code class="font-mono">https://app.plex.tv</code>). Leave blank to clear.
					{:else if editServerTarget.serverType === 'silo'}
						Browser-reachable URL (e.g. <code class="font-mono">https://silo.example.com</code>). Leave blank to clear.
					{:else if editServerTarget.serverType === 'jellyfin'}
						Browser-reachable URL (e.g. <code class="font-mono">https://jellyfin.example.com</code>). Leave blank to clear.
					{:else}
						Browser-reachable URL (e.g. <code class="font-mono">https://media.example.com</code>). Leave blank to clear.
					{/if}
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
				<li>Miru stops live updates, polling, library/user sync, and guardrails for this server immediately.</li>
				<li>Any active streams close into playback history if they meet the minimum play duration.</li>
				<li>
					<strong class="text-fg-primary">Playback history, users, and libraries are kept</strong> and remain visible as disconnected. Reconnecting this server later continues its history.
				</li>
				<li>
					{#if disconnectTarget.serverType === 'jellyfin'}
						Miru will also revoke its API key on Jellyfin (or show manual cleanup instructions if unreachable).
					{:else if disconnectTarget.serverType === 'silo'}
						Stored credentials are deleted from Miru; to revoke the API key on Silo, delete it under Admin → API Keys in Silo.
					{:else if disconnectTarget.serverType === 'plex'}
						Stored credentials are deleted from Miru; to revoke Plex authorization, remove Miru under Settings → Authorized Devices in Plex.
					{:else}
						Stored credentials are deleted from Miru.
					{/if}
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
				<p class="font-heading font-semibold text-danger">This permanently deletes all data for {removeTarget.name}:</p>
				<ul class="mt-2 list-disc space-y-1 pl-4 text-fg-primary">
					<li><strong class="font-mono tabular-nums">{(summary?.plays ?? 0).toLocaleString()}</strong> playback history plays</li>
					<li><strong class="font-mono tabular-nums">{(summary?.users ?? 0).toLocaleString()}</strong> synced media users &amp; account links</li>
					<li><strong class="font-mono tabular-nums">{(summary?.libraries ?? 0).toLocaleString()}</strong> library sections, snapshots, and cached items</li>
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
	{#each spans as span}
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
					{#each releaseNotesBlocks as block}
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
								{#each block.items as item}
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
