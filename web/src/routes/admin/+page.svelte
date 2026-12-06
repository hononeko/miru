<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import { flip } from 'svelte/animate';
	import { goto } from '$app/navigation';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import ArrowUpCircle from '@lucide/svelte/icons/arrow-up-circle';
	import CalendarClock from '@lucide/svelte/icons/calendar-clock';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Loader2 from '@lucide/svelte/icons/loader-2';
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
		tautulliImportTooLargeMessage,
		unwrap,
		validateTautulliImportFile
	} from '$api/client';
	import type {
		AdminServerStatusDto,
		ApiKeyResponse,
		DisconnectServerResponse,
		GuardrailMode,
		GuardrailRuleDto,
		GuardrailRuleType,
		HealthResponse,
		JellyfinConnectionStatus,
		JellyfinQuickConnectPollResponse,
		MiruRole,
		PlexConnectionOptionDto,
		PlexConnectionStatus,
		PlexDiscoveredServerDto,
		PlexSelectServerResponse,
		ProblemDetails,
		ReadinessResponse,
		RemoveServerResponse,
		SystemUpdateStatusResponse,
		TautulliImportJobResponse,
		TautulliImportProgress,
		TautulliImportResponse,
		TerminationAuditAction,
		TerminationAuditEntryDto,
		TerminationAuditSource
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Select from '$components/ui/Select.svelte';
	import Sheet from '$components/ui/Sheet.svelte';
	import PageHeader from '$components/ui/PageHeader.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import { copyTextWhenReady, copyToClipboard } from '$lib/clipboard';
	import {
		deleteStagedTautulliUpload,
		pollTautulliImportJob,
		startTautulliImportJob,
		uploadTautulliInChunks,
		type TautulliUploadProgress
	} from '$lib/tautulliUpload';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { jellyfinQuickConnectTarget, jellyfinQuickConnectUrl } from '$lib/jellyfin';
	import { createLogArrivalsTracker } from '$lib/logArrivals.svelte';
	import { easeOutQuart, logEventIn, logEventOut, modalBanner, motionDuration } from '$lib/motion';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { clearRouteCache } from '$lib/routeCache';
	import { parseReleaseNotes, type ReleaseNoteInline } from '$lib/releaseNotes';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import ScheduledTasksPanel from '$components/miru/ScheduledTasksPanel.svelte';
	import WebhooksPanel from '$components/miru/WebhooksPanel.svelte';
	import { authStore } from '$stores/auth.svelte';
	import { preferencesStore } from '$stores/preferences.svelte';
	import { serversStore } from '$stores/servers.svelte';
	import { streamsStore } from '$stores/streams.svelte';
	import {
		API_KEY_EXPIRY_PRESETS,
		cn,
		formatApiKeyExpiry,
		formatBytes,
		formatStreamDecision,
		formatTimestamp,
		getApiKeyStatus,
		resolveApiKeyExpiresAtMs,
		safeHttpUrl,
		type ApiKeyExpiryPreset
	} from '$lib/utils';

	type AdminSectionId = 'servers' | 'api-keys' | 'guardrails' | 'webhooks' | 'tasks' | 'import';
	type WizardStep = 'starting' | 'waiting' | 'expired' | 'discovering' | 'select' | 'saving' | 'done';
	type JellyfinWizardStep = 'url' | 'starting' | 'waiting' | 'expired' | 'error' | 'done';

	const ADMIN_SECTIONS: ReadonlyArray<SegmentOption<AdminSectionId>> = [
		{ value: 'servers', label: 'Servers', icon: Server },
		{ value: 'api-keys', label: 'API Keys', icon: KeyRound },
		{ value: 'guardrails', label: 'Guardrails', icon: ShieldAlert },
		{ value: 'webhooks', label: 'Webhooks', icon: Webhook },
		{ value: 'tasks', label: 'Tasks', icon: CalendarClock },
		{ value: 'import', label: 'Import', icon: Upload }
	];

	const VALID_SECTIONS = new Set<AdminSectionId>(ADMIN_SECTIONS.map((section) => section.value));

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

	const initialSection = readSectionFromUrl();
	let activeSection = $state<AdminSectionId>(initialSection);
	let animateTabPanel = $state(false);
	let webhooksMounted = $state(initialSection === 'webhooks');
	let tasksMounted = $state(initialSection === 'tasks');

	$effect(() => {
		if (activeSection === 'webhooks') {
			webhooksMounted = true;
		} else if (activeSection === 'tasks') {
			tasksMounted = true;
		}
	});

	function selectSection(section: AdminSectionId) {
		if (section !== activeSection) {
			animateTabPanel = true;
		}
		activeSection = section;
		if (section === 'webhooks') {
			webhooksMounted = true;
		} else if (section === 'tasks') {
			tasksMounted = true;
		}
		if (typeof window === 'undefined') return;
		const nextUrl = `${window.location.pathname}#${section}`;
		window.history.replaceState(window.history.state, '', nextUrl);
	}

	interface AdminConsoleSnapshot {
		apiKeys: ApiKeyResponse[];
		health: HealthResponse | null;
		readiness: ReadinessResponse | null;
		plexStatus: PlexConnectionStatus | null;
		jellyfinStatus: JellyfinConnectionStatus | null;
		adminServers: AdminServerStatusDto[];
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
	let editExternalUrlTarget = $state<AdminServerStatusDto | null>(null);
	let editExternalUrlOpen = $state(false);
	let editExternalUrlInput = $state('');
	let editExternalUrlSubmitting = $state(false);
	let editExternalUrlError = $state<string | null>(null);
	let disconnectTarget = $state<AdminServerStatusDto | null>(null);
	let disconnectOpen = $state(false);
	let disconnectSubmitting = $state(false);
	let disconnectError = $state<string | null>(null);
	let removeTarget = $state<AdminServerStatusDto | null>(null);
	let removeOpen = $state(false);
	let removeConfirmName = $state('');
	let removeSubmitting = $state(false);
	let removeError = $state<string | null>(null);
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
			const [keyRes, healthRes, readyRes, plexRes, jellyfinRes, srvRes, guardrailsRes] =
				await Promise.all([
					api.GET('/api/v1/admin/api-keys', { signal }),
					api.GET('/healthz', { signal }),
					api.GET('/readyz', { signal }),
					api.GET('/api/v1/admin/plex/status', { signal }),
					api.GET('/api/v1/admin/jellyfin/status', { signal }).catch(() => ({ data: undefined })),
					api.GET('/api/v1/admin/servers', { signal }).catch(() => ({ data: undefined })),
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
				plexStatus: plexRes.data ?? null,
				jellyfinStatus: jellyfinRes?.data ?? null,
				adminServers: Array.isArray(srvRes?.data?.servers) ? srvRes.data.servers : [],
				guardrails: nextGuardrails,
				guardrailError: nextGuardrailError
			};
		}
	}));

	const auditQuery = createMiruQuery<AdminAuditSnapshot>(() => {
		const sourceFilter = auditSourceFilter;
		const offset = auditOffset;
		const isDefault = sourceFilter === 'ALL' && offset === 0;
		return {
			key: queryKeys.adminAudit(sourceFilter, offset),
			enabled: !legacyAccountsRedirect,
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

	const apiKeys = $derived(adminConsoleQuery.data?.apiKeys ?? []);
	const health = $derived(adminConsoleQuery.data?.health ?? null);
	const readiness = $derived(adminConsoleQuery.data?.readiness ?? null);
	const systemUpdate = $derived(systemUpdateQuery.data ?? null);
	const latestRelease = $derived(systemUpdate?.updateAvailable ? (systemUpdate.latestRelease ?? null) : null);
	const releaseNotesBlocks = $derived(latestRelease ? parseReleaseNotes(latestRelease.body) : []);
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
	const plexStatus = $derived(adminConsoleQuery.data?.plexStatus ?? null);
	const jellyfinStatus = $derived(adminConsoleQuery.data?.jellyfinStatus ?? null);
	const adminServers = $derived(adminConsoleQuery.data?.adminServers ?? []);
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
		const items: ActionMenuItem[] = [
			{
				id: 'edit-external-url',
				label: 'Edit external URL',
				icon: ExternalLink,
				opensDialog: true,
				onselect: () => openEditExternalUrlSheet(srv)
			}
		];
		if (!envManaged) {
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
		}
		return items;
	}

	// Create API Key Modal
	let createKeyOpen = $state(false);
	let newKeyName = $state('');
	let newKeyRole = $state<MiruRole>('USER');
	let newKeyExpiryPreset = $state<ApiKeyExpiryPreset>('never');
	let newKeyCustomDate = $state('');
	let createKeyError = $state<string | null>(null);
	let keySubmitting = $state(false);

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
			return { text: 'Pick a future calendar date in your configured timezone.', timestamp: null as string | null };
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

	// Tautulli Data Import
	const TAUTULLI_SLIM_DB_COMMAND =
		`sqlite3 tautulli-slim.db "ATTACH 'tautulli.db' AS src; CREATE TABLE users AS SELECT * FROM src.users; CREATE TABLE session_history AS SELECT * FROM src.session_history; CREATE TABLE session_history_metadata AS SELECT id, rating_key, title, parent_title, grandparent_title, parent_media_index, media_index, full_title, year, thumb, duration FROM src.session_history_metadata; CREATE TABLE session_history_media_info AS SELECT * FROM src.session_history_media_info;"`;
	const TAUTULLI_CLI_IMPORT_COMMAND = 'miru import tautulli --file /path/to/tautulli.db';

	let selectedImportFile = $state<File | null>(null);
	let importSubmitting = $state(false);
	let importError = $state<string | null>(null);
	let importReport = $state<TautulliImportResponse | null>(null);
	let warningsOpen = $state(false);
	let largeDbTipsOpen = $state(false);
	let importFileInvalid = $state(false);
	let stagedUploadId = $state<string | null>(null);
	let stagedUploadFile = $state<File | null>(null);
	let uploadProgress = $state<TautulliUploadProgress | null>(null);
	let importJobProgress = $state<TautulliImportProgress | null>(null);
	let importAbortController = $state<AbortController | null>(null);
	let slimCmdCopied = $state(false);
	let cliCmdCopied = $state(false);

	function clearStagedUpload() {
		const previousId = stagedUploadId;
		stagedUploadId = null;
		stagedUploadFile = null;
		if (previousId) {
			void deleteStagedTautulliUpload(previousId);
		}
	}

	function handleImportFileChange(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const nextFile = input.files?.[0] ?? null;
		if (nextFile !== stagedUploadFile) {
			clearStagedUpload();
		}
		selectedImportFile = nextFile;
		uploadProgress = null;
		importJobProgress = null;
		const validationError = selectedImportFile ? validateTautulliImportFile(selectedImportFile) : null;
		importFileInvalid = validationError !== null;
		importError = validationError;
		if (validationError) {
			importReport = null;
		}
	}

	function cancelTautulliImport() {
		importAbortController?.abort();
		clearStagedUpload();
	}

	async function ensureStagedUpload(file: File, signal: AbortSignal): Promise<string> {
		if (stagedUploadId !== null && stagedUploadFile === file) {
			return stagedUploadId;
		}
		clearStagedUpload();
		const staged = await uploadTautulliInChunks({
			file,
			onProgress: (progress) => {
				uploadProgress = progress;
			},
			signal
		});
		stagedUploadId = staged.uploadId;
		stagedUploadFile = file;
		uploadProgress = null;
		return staged.uploadId;
	}

	async function startOrReuploadJob(
		file: File,
		dryRun: boolean,
		signal: AbortSignal
	): Promise<TautulliImportJobResponse> {
		const alreadyStaged = stagedUploadId !== null && stagedUploadFile === file;
		const uploadId = await ensureStagedUpload(file, signal);
		try {
			return await startTautulliImportJob({ uploadId, dryRun, signal });
		} catch (err) {
			if (alreadyStaged && err instanceof MiruApiError && err.status === 404) {
				clearStagedUpload();
				const freshId = await ensureStagedUpload(file, signal);
				return startTautulliImportJob({ uploadId: freshId, dryRun, signal });
			}
			throw err;
		}
	}

	async function runTautulliImport(dryRun: boolean) {
		if (!selectedImportFile) return;
		const validationError = validateTautulliImportFile(selectedImportFile);
		if (validationError) {
			importFileInvalid = true;
			importError = validationError;
			return;
		}
		const controller = new AbortController();
		importAbortController = controller;
		importSubmitting = true;
		importError = null;
		warningsOpen = false;
		uploadProgress = null;
		importJobProgress = null;

		try {
			const job = await startOrReuploadJob(selectedImportFile, dryRun, controller.signal);
			importJobProgress = job.progress;
			const completed = await pollTautulliImportJob({
				jobId: job.jobId,
				signal: controller.signal,
				onProgress: (latest) => {
					importJobProgress = latest.progress;
				}
			});
			importReport = completed.report ?? null;
			if (!dryRun) {
				stagedUploadId = null;
				stagedUploadFile = null;
				await invalidateMiruQueries(
					'history:',
					'users:',
					'user:',
					'wrapped:',
					'highlights:',
					'live:recent:',
					'admin:console'
				);
			}
		} catch (err) {
			if (err instanceof Error && err.name === 'AbortError') {
				importError = null;
			} else if (err instanceof MiruApiError) {
				if (err.status === 400 || err.status === 404 || err.status === 413) {
					clearStagedUpload();
				}
				importError =
					err.status === 413 && err.title !== 'Payload Too Large'
						? tautulliImportTooLargeMessage(selectedImportFile?.size)
						: err.detail;
			} else {
				// A server or proxy may reset the connection on a large request before fetch reads a response.
				importError =
					'Upload failed before Miru responded. The file may exceed the upload limit, or the connection was interrupted.';
			}
		} finally {
			importAbortController = null;
			importSubmitting = false;
			uploadProgress = null;
			importJobProgress = null;
		}
	}

	function formatUploadStatusText(progress: TautulliUploadProgress): string {
		const pct = progress.percent !== null ? ` ${progress.percent}%` : '';
		if (progress.phase === 'compressing') {
			return `Compressing database…${pct}`;
		}
		if (progress.phase === 'finalizing') {
			return 'Verifying uploaded database…';
		}
		const sent = `${formatBytes(progress.uploadedBytes)} sent`;
		if (progress.compressed) {
			return `Uploading compressed database…${pct} (${sent})`;
		}
		const total = progress.totalBytes !== null ? ` / ${formatBytes(progress.totalBytes)}` : '';
		return `Uploading database…${pct} (${formatBytes(progress.uploadedBytes)}${total})`;
	}

	function formatImportJobStatusText(progress: TautulliImportProgress): string {
		switch (progress.phase) {
			case 'OPENING':
				return 'Opening SQLite database…';
			case 'READING_USERS':
				return 'Reading Tautulli users…';
			case 'IMPORTING_HISTORY': {
				const base =
					`Importing history… ${progress.rowsRead.toLocaleString()} rows read` +
					` · ${progress.historyImported.toLocaleString()} imported` +
					` · ${progress.historySkippedDuplicate.toLocaleString()} duplicates`;
				return progress.malformedRows > 0
					? `${base} · ${progress.malformedRows.toLocaleString()} malformed`
					: base;
			}
			case 'DONE':
				return 'Finalizing import report…';
		}
	}

	async function copySlimDbCommand() {
		slimCmdCopied = await copyToClipboard(TAUTULLI_SLIM_DB_COMMAND);
	}

	async function copyCliImportCommand() {
		cliCmdCopied = await copyToClipboard(TAUTULLI_CLI_IMPORT_COMMAND);
	}

	// Plex PIN OAuth Wizard Modal
	let plexWizardOpen = $state(false);
	let plexWizardReconnecting = $state(false);
	let wizardStep = $state<WizardStep>('starting');
	let wizardError = $state<string | null>(null);

	const PLEX_WIZARD_STEPS: ReadonlyArray<{ step: 1 | 2 | 3; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Authorize', shortLabel: 'Sign In' },
		{ step: 2, label: 'Select Server', shortLabel: 'Server' },
		{ step: 3, label: 'Connected', shortLabel: 'Done' }
	];

	const plexWizardStepIndex = $derived<1 | 2 | 3>(
		wizardStep === 'done'
			? 3
			: wizardStep === 'discovering' || wizardStep === 'select' || wizardStep === 'saving'
				? 2
				: 1
	);
	let oauthPinId = $state<number | null>(null);
	let oauthAuthUrl = $state<string>('');
	let oauthExpiresAtMs = $state<number>(0);
	let authUrlCopied = $state(false);
	let nowTickMs = $state<number>(Date.now());
	let discoveredServers = $state<PlexDiscoveredServerDto[]>([]);
	let selectedMachineId = $state<string>('');
	let selectedConnectionUri = $state<string>('');
	let plexExternalUrlInput = $state<string>('');
	let selectResult = $state<PlexSelectServerResponse | null>(null);

	let pollTimerId: ReturnType<typeof setInterval> | null = null;
	let countdownTimerId: ReturnType<typeof setInterval> | null = null;

	function stopOAuthTimers() {
		if (pollTimerId !== null) {
			clearInterval(pollTimerId);
			pollTimerId = null;
		}
		if (countdownTimerId !== null) {
			clearInterval(countdownTimerId);
			countdownTimerId = null;
		}
	}

	// Jellyfin Quick Connect Wizard Modal
	let jellyfinWizardOpen = $state(false);
	let jellyfinWizardReconnecting = $state(false);
	let jellyfinWizardStep = $state<JellyfinWizardStep>('url');

	const JELLYFIN_WIZARD_STEPS: ReadonlyArray<{ step: 1 | 2 | 3; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Server URL', shortLabel: 'URL' },
		{ step: 2, label: 'Approve Code', shortLabel: 'Approve' },
		{ step: 3, label: 'Connected', shortLabel: 'Done' }
	];

	const jellyfinWizardStepIndex = $derived<1 | 2 | 3>(
		jellyfinWizardStep === 'done'
			? 3
			: jellyfinWizardStep === 'waiting' ||
				  jellyfinWizardStep === 'expired' ||
				  jellyfinWizardStep === 'error'
				? 2
				: 1
	);
	let jellyfinUrlInput = $state('');
	let jellyfinExternalUrlInput = $state('');
	let jellyfinWizardError = $state<string | null>(null);
	let jellyfinAttemptId = $state<string | null>(null);
	let jellyfinCode = $state('');
	let jellyfinCodeCopied = $state(false);
	let jellyfinServerName = $state('');
	let jellyfinServerVersion = $state<string | null>(null);
	let jellyfinExpiresAtMs = $state<number>(0);
	let jellyfinNowTickMs = $state<number>(Date.now());
	let jellyfinConnectResult = $state<JellyfinQuickConnectPollResponse | null>(null);
	/** Link to Jellyfin's Quick Connect page with the code filled in; null if the URL can't be built */
	let jellyfinQuickConnectHref = $state<string | null>(null);
	let jellyfinQuickConnectTargetUrl = $state('');

	let jellyfinPollTimerId: ReturnType<typeof setInterval> | null = null;
	let jellyfinCountdownTimerId: ReturnType<typeof setInterval> | null = null;

	function stopJellyfinTimers() {
		if (jellyfinPollTimerId !== null) {
			clearInterval(jellyfinPollTimerId);
			jellyfinPollTimerId = null;
		}
		if (jellyfinCountdownTimerId !== null) {
			clearInterval(jellyfinCountdownTimerId);
			jellyfinCountdownTimerId = null;
		}
	}

	onDestroy(() => {
		stopOAuthTimers();
		stopJellyfinTimers();
		auditArrivals.dispose();
		importAbortController?.abort();
		clearStagedUpload();
	});

	async function loadAll() {
		await Promise.all([adminConsoleQuery.refetch(), auditQuery.refetch()]);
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
				return 'Rule inactive.';
			case 'WARN':
				return 'Log & audit only without terminating streams.';
			case 'ENFORCE':
				return 'Auto-terminate matching live streams.';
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
		};
		window.addEventListener('hashchange', syncSection);
		window.addEventListener('popstate', syncSection);
		return () => {
			window.removeEventListener('hashchange', syncSection);
			window.removeEventListener('popstate', syncSection);
		};
	});

	function handleWizardOpenChange(open: boolean) {
		plexWizardOpen = open;
		if (!open) {
			stopOAuthTimers();
		}
	}

	async function startPlexOAuthWizard(reconnecting?: boolean) {
		stopOAuthTimers();
		if (typeof reconnecting === 'boolean') {
			plexWizardReconnecting = reconnecting;
		}
		plexWizardOpen = true;
		wizardStep = 'starting';
		wizardError = null;
		authUrlCopied = false;
		discoveredServers = [];
		selectedMachineId = '';
		selectedConnectionUri = '';
		plexExternalUrlInput = '';
		selectResult = null;

		try {
			const started = unwrap(await api.POST('/api/v1/admin/plex/oauth/start'));
			oauthPinId = started.pinId;
			oauthAuthUrl = started.authUrl;
			oauthExpiresAtMs = started.expiresAtMs;
			nowTickMs = Date.now();
			wizardStep = 'waiting';

			countdownTimerId = setInterval(() => {
				nowTickMs = Date.now();
				if (nowTickMs >= oauthExpiresAtMs && wizardStep === 'waiting') {
					stopOAuthTimers();
					wizardStep = 'expired';
				}
			}, 1000);

			pollTimerId = setInterval(() => {
				void pollPinOnce();
			}, 2000);
		} catch (err) {
			wizardError = err instanceof MiruApiError ? err.detail : 'Failed to start Plex sign-in';
			wizardStep = 'expired';
		}
	}

	async function pollPinOnce() {
		if (oauthPinId === null || wizardStep !== 'waiting') return;
		try {
			const poll = unwrap(
				await api.GET('/api/v1/admin/plex/oauth/poll/{pinId}', {
					params: { path: { pinId: oauthPinId } }
				})
			);
			oauthExpiresAtMs = poll.expiresAtMs;
			if (poll.status === 'AUTHORIZED') {
				stopOAuthTimers();
				await loadDiscoveredServers(oauthPinId);
			} else if (poll.status === 'EXPIRED') {
				stopOAuthTimers();
				wizardStep = 'expired';
			}
		} catch (err) {
			stopOAuthTimers();
			wizardError = err instanceof MiruApiError ? err.detail : 'Failed to poll Plex authorization';
			wizardStep = 'expired';
		}
	}

	async function loadDiscoveredServers(pinId: number) {
		wizardStep = 'discovering';
		wizardError = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/admin/plex/oauth/servers', {
					params: { query: { pinId } }
				})
			);
			discoveredServers = res.servers;
			if (res.servers.length > 0) {
				selectedMachineId = res.servers[0].machineId;
				selectedConnectionUri = res.servers[0].connections[0]?.uri ?? '';
			}
			wizardStep = 'select';
		} catch (err) {
			wizardError = err instanceof MiruApiError ? err.detail : 'Failed to discover Plex servers';
			wizardStep = 'expired';
		}
	}

	function chooseServer(server: PlexDiscoveredServerDto) {
		if (server.machineId !== selectedMachineId) {
			plexExternalUrlInput = '';
		}
		selectedMachineId = server.machineId;
		selectedConnectionUri = server.connections[0]?.uri ?? '';
	}

	async function handleConfirmServerSelection() {
		if (!oauthPinId || !selectedMachineId || !selectedConnectionUri.trim()) return;
		wizardStep = 'saving';
		wizardError = null;
		const trimmedExternalUrl = plexExternalUrlInput.trim();
		try {
			selectResult = unwrap(
				await api.POST('/api/v1/admin/plex/oauth/select', {
					body: {
						pinId: oauthPinId,
						machineId: selectedMachineId,
						connectionUri: selectedConnectionUri.trim(),
						...(trimmedExternalUrl ? { externalUrl: trimmedExternalUrl } : {})
					}
				})
			);
			wizardStep = 'done';
			void streamsStore.refresh();
			await Promise.all([
				serversStore.refresh(true),
				invalidateMiruQueries('live:plexStatus', 'libraries:', 'admin:console')
			]);
		} catch (err) {
			wizardError = err instanceof MiruApiError ? err.detail : 'Failed to save Plex server selection';
			wizardStep = 'select';
		}
	}

	async function copyAuthUrl() {
		if (!oauthAuthUrl) return;
		try {
			await navigator.clipboard.writeText(oauthAuthUrl);
			authUrlCopied = true;
		} catch {
			// ignore clipboard permission issues
		}
	}

	const remainingCountdown = $derived.by(() => {
		const remainingSec = Math.max(0, Math.floor((oauthExpiresAtMs - nowTickMs) / 1000));
		const mins = Math.floor(remainingSec / 60);
		const secs = remainingSec % 60;
		return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
	});

	const remainingJellyfinCountdown = $derived.by(() => {
		const remainingSec = Math.max(0, Math.floor((jellyfinExpiresAtMs - jellyfinNowTickMs) / 1000));
		const mins = Math.floor(remainingSec / 60);
		const secs = remainingSec % 60;
		return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
	});

	function handleJellyfinWizardOpenChange(open: boolean) {
		jellyfinWizardOpen = open;
		if (!open) {
			stopJellyfinTimers();
		}
	}

	function openJellyfinWizard(reconnecting = false) {
		stopJellyfinTimers();
		jellyfinWizardReconnecting = reconnecting;
		jellyfinUrlInput = jellyfinStatus?.baseUrl ?? '';
		jellyfinExternalUrlInput = jellyfinStatus?.externalUrl ?? '';
		jellyfinWizardError = null;
		jellyfinAttemptId = null;
		jellyfinCode = '';
		jellyfinCodeCopied = false;
		jellyfinServerName = '';
		jellyfinServerVersion = null;
		jellyfinConnectResult = null;
		jellyfinQuickConnectHref = null;
		jellyfinQuickConnectTargetUrl = '';
		jellyfinWizardStep = 'url';
		jellyfinWizardOpen = true;
	}

	async function startJellyfinQuickConnect(e?: SubmitEvent) {
		e?.preventDefault();
		const url = jellyfinUrlInput.trim();
		const externalUrl = jellyfinExternalUrlInput.trim();
		if (!url) {
			jellyfinWizardError = 'Enter your Jellyfin server URL.';
			return;
		}
		stopJellyfinTimers();
		jellyfinWizardStep = 'starting';
		jellyfinWizardError = null;
		jellyfinCodeCopied = false;
		jellyfinConnectResult = null;
		jellyfinQuickConnectHref = null;
		jellyfinQuickConnectTargetUrl = '';

		// Start the copy now, while the click on Connect still counts as a user action; it
		// completes once the code arrives
		let codeReady!: (code: string) => void;
		let codeFailed!: (reason: unknown) => void;
		const pendingCode = new Promise<string>((resolve, reject) => {
			codeReady = resolve;
			codeFailed = reject;
		});
		const copied = copyTextWhenReady(pendingCode);

		try {
			const started = unwrap(
				await api.POST('/api/v1/admin/jellyfin/quick-connect', {
					body: externalUrl ? { baseUrl: url, externalUrl } : { baseUrl: url }
				})
			);
			codeReady(started.code);
			jellyfinAttemptId = started.attemptId;
			jellyfinCode = started.code;
			jellyfinServerName = started.serverName;
			jellyfinServerVersion = started.serverVersion ?? null;
			jellyfinExpiresAtMs = started.expiresAtMs;
			jellyfinNowTickMs = Date.now();
			const targetUrl = jellyfinQuickConnectTarget(url, externalUrl);
			jellyfinQuickConnectTargetUrl = targetUrl;
			jellyfinQuickConnectHref = jellyfinQuickConnectUrl(targetUrl, started.code);
			jellyfinWizardStep = 'waiting';

			void copied.then((ok) => {
				if (ok && jellyfinCode === started.code) jellyfinCodeCopied = true;
			});

			jellyfinCountdownTimerId = setInterval(() => {
				jellyfinNowTickMs = Date.now();
				if (jellyfinNowTickMs >= jellyfinExpiresAtMs && jellyfinWizardStep === 'waiting') {
					stopJellyfinTimers();
					jellyfinWizardError = 'Quick Connect code expired. Start again to generate a new code.';
					jellyfinWizardStep = 'expired';
				}
			}, 1000);

			jellyfinPollTimerId = setInterval(() => {
				void pollJellyfinOnce();
			}, 1500);
		} catch (err) {
			codeFailed(err);
			if (err instanceof MiruApiError) {
				jellyfinWizardError =
					err.status === 502 && err.detail === "Upstream provider 'jellyfin' is currently unavailable"
						? 'Could not reach the Jellyfin server at that URL. Check the host, port, and network connectivity.'
						: err.detail;
			} else {
				jellyfinWizardError = 'Failed to start Jellyfin Quick Connect';
			}
			jellyfinWizardStep = 'url';
		}
	}

	async function pollJellyfinOnce() {
		if (!jellyfinAttemptId || jellyfinWizardStep !== 'waiting') return;
		try {
			const poll = unwrap(
				await api.GET('/api/v1/admin/jellyfin/quick-connect/{attemptId}', {
					params: { path: { attemptId: jellyfinAttemptId } }
				})
			);
			jellyfinExpiresAtMs = poll.expiresAtMs;
			if (poll.status === 'AUTHORIZED') {
				stopJellyfinTimers();
				jellyfinConnectResult = poll;
				await Promise.all([
					serversStore.refresh(true),
					streamsStore.refresh(),
					invalidateMiruQueries('live:plexStatus', 'libraries:', 'admin:console')
				]);
				jellyfinWizardStep = 'done';
			} else if (poll.status === 'EXPIRED') {
				stopJellyfinTimers();
				jellyfinWizardError = poll.message ?? 'Quick Connect code expired. Start again to generate a new code.';
				jellyfinWizardStep = 'expired';
			} else if (poll.status === 'NOT_ADMIN' || poll.status === 'FAILED') {
				stopJellyfinTimers();
				jellyfinWizardError = poll.message ?? 'Failed to authorize Jellyfin Quick Connect.';
				jellyfinWizardStep = 'error';
			}
		} catch (err) {
			stopJellyfinTimers();
			jellyfinWizardError = err instanceof MiruApiError ? err.detail : 'Failed to poll Jellyfin Quick Connect';
			jellyfinWizardStep = 'error';
		}
	}

	async function copyJellyfinCode() {
		if (!jellyfinCode) return;
		try {
			await navigator.clipboard.writeText(jellyfinCode);
			jellyfinCodeCopied = true;
		} catch {
			// ignore clipboard permission issues
		}
	}

	const selectedServer = $derived(
		discoveredServers.find((s) => s.machineId === selectedMachineId) ?? null
	);

	function connectionLabel(conn: PlexConnectionOptionDto): string {
		if (conn.relay) return 'Relay';
		if (conn.local) return 'Local LAN';
		return 'Remote';
	}

	function credentialSourceLabel(source: PlexConnectionStatus['credentialSource']): string {
		switch (source) {
			case 'ENV_OVERRIDE':
				return 'Env override';
			case 'STORED_ENCRYPTED':
				return 'Stored · encrypted';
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
		tone: 'success' | 'warning' | 'danger' | 'neutral';
		label: string;
	} {
		if (!server.configured) return { tone: 'neutral', label: 'WS off' };
		if (!server.websocketEnabled) return { tone: 'neutral', label: 'Polling only' };
		const st = server.websocketState.toUpperCase();
		if (st === 'CONNECTED') return { tone: 'success', label: 'WS connected' };
		if (st === 'CONNECTING' || st === 'RECONNECTING') return { tone: 'warning', label: `WS ${st.toLowerCase()}` };
		if (st === 'BACKOFF') return { tone: 'danger', label: 'WS backoff' };
		return { tone: 'neutral', label: `WS ${st.toLowerCase()}` };
	}

	function serverConnectionBadge(server: AdminServerStatusDto): {
		tone: 'success' | 'warning' | 'neutral';
		label: string;
	} {
		if (server.reachable) return { tone: 'success', label: 'Connected' };
		if (server.configured) return { tone: 'warning', label: 'Unreachable' };
		if (server.id !== null && server.id !== undefined) return { tone: 'neutral', label: 'Disconnected' };
		return { tone: 'neutral', label: 'Not configured' };
	}

	function isEnvManagedServer(server: AdminServerStatusDto): boolean {
		if (server.credentialSource === 'ENV_OVERRIDE') return true;
		if (server.serverType === 'plex' && plexStatus?.credentialSource === 'ENV_OVERRIDE') return true;
		if (server.serverType === 'jellyfin' && jellyfinStatus?.credentialSource === 'ENV_OVERRIDE') return true;
		return false;
	}

	function hasAnotherConfiguredServerOfType(server: AdminServerStatusDto): boolean {
		return adminServers.some(
			(other) => other.configured && other.serverType === server.serverType && other.id !== server.id
		);
	}

	function openEditExternalUrlSheet(srv: AdminServerStatusDto) {
		editExternalUrlTarget = srv;
		editExternalUrlInput = srv.externalUrl ?? '';
		editExternalUrlError = null;
		editExternalUrlOpen = true;
	}

	async function submitExternalUrlUpdate(nextExternalUrl: string | null) {
		const target = editExternalUrlTarget;
		const serverId = target?.id;
		if (!target || !serverId || editExternalUrlSubmitting) return;
		editExternalUrlSubmitting = true;
		editExternalUrlError = null;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/servers/{id}', {
					params: { path: { id: serverId } },
					body: { externalUrl: nextExternalUrl }
				})
			);
			serverNotice = updated.externalUrl
				? `Updated external URL for '${updated.name}' to ${updated.externalUrl}.`
				: `Cleared external URL for '${updated.name}'.`;
			editExternalUrlOpen = false;
			editExternalUrlTarget = null;
			await Promise.all([serversStore.refresh(true), loadAll()]);
		} catch (err) {
			editExternalUrlError = err instanceof MiruApiError ? err.detail : 'Failed to update external URL';
		} finally {
			editExternalUrlSubmitting = false;
		}
	}

	async function handleSaveExternalUrl(e: SubmitEvent) {
		e.preventDefault();
		const trimmed = editExternalUrlInput.trim();
		await submitExternalUrlUpdate(trimmed.length > 0 ? trimmed : null);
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
				invalidateMiruQueries('live:plexStatus', 'libraries:', 'admin:console', 'admin:audit:')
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
				invalidateMiruQueries('live:plexStatus', 'libraries:', 'admin:console', 'admin:audit:')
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
			copied = false;
			createKeyOpen = false;
			newKeyName = '';
			newKeyRole = 'USER';
			newKeyExpiryPreset = 'never';
			newKeyCustomDate = '';
			await loadAll();
		} catch (err) {
			createKeyError = err instanceof MiruApiError ? err.detail : 'Failed to create API key';
		} finally {
			keySubmitting = false;
		}
	}

	/** Revokes the key. Resolves to the reason when that did not work, which keeps the confirmation open. */
	async function handleRevokeKey(id: string): Promise<string | null> {
		try {
			const res = await api.DELETE('/api/v1/admin/api-keys/{id}', {
				params: { path: { id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
			await loadAll();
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
		subtitle="Manage media servers, API keys, guardrails, webhooks, scheduled tasks, and Tautulli imports"
	/>

	{#if error}
		<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-4 py-3 text-xs text-danger">
			{error}
		</div>
	{/if}

	<div class="sticky top-14 z-20 -mx-4 bg-canvas/95 px-4 py-2 backdrop-blur-md md:top-0 md:mx-0 md:px-0">
		<SegmentedControl
			role="tablist"
			idPrefix="admin"
			label="Admin sections"
			options={ADMIN_SECTIONS}
			value={activeSection}
			onchange={selectSection}
		/>
	</div>

	{#if activeSection !== 'webhooks' && activeSection !== 'tasks'}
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
					<div class="flex items-center gap-2">
						<Server class="h-4 w-4 shrink-0 text-fg-secondary" />
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Media Servers &amp; Readiness
						</h2>
					</div>
					{#if adminServers.length === 0 && plexStatus}
						<div class="flex flex-wrap items-center gap-1.5">
							<StatusBadge
								tone={plexStatus.reachable ? 'success' : plexStatus.configured ? 'warning' : 'neutral'}
							>
								{plexStatus.reachable ? 'Connected' : plexStatus.configured ? 'Unreachable' : 'Not configured'}
							</StatusBadge>
							<Tag
								tone={plexStatus.credentialSource === 'ENV_OVERRIDE' ? 'cyan' : 'neutral'}
							>
								{credentialSourceLabel(plexStatus.credentialSource)}
							</Tag>
						</div>
					{/if}
				</div>

				{#if serverNotice}
					<div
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

				{#if adminServers.length > 0 || plexStatus || jellyfinStatus}
					{#if plexStatus?.credentialSource === 'ENV_OVERRIDE'}
						<div class="flex items-start gap-2.5 border-b border-border bg-cyan-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
							<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-cyan-hi" />
							<div>
								<p class="font-heading font-semibold text-cyan-hi">Environment override active (PLEX_URL / PLEX_TOKEN)</p>
								<p class="mt-0.5 text-xs text-pretty">
									You can still run Plex OAuth to save encrypted credentials in the database, but Miru will continue using environment variables until they are removed.
								</p>
							</div>
						</div>
					{/if}

					{#if jellyfinStatus?.credentialSource === 'ENV_OVERRIDE'}
						<div class="flex items-start gap-2.5 border-b border-border bg-cyan-soft/50 px-4 py-2.5 text-xs text-fg-secondary">
							<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-cyan-hi" />
							<div>
								<p class="font-heading font-semibold text-cyan-hi">Environment override active (JELLYFIN_URL / JELLYFIN_API_KEY)</p>
								<p class="mt-0.5 text-xs text-pretty">
									Jellyfin is managed via environment variables. Remove them to configure or reconnect Jellyfin from the Admin UI with Quick Connect.
								</p>
							</div>
						</div>
					{/if}

					{#if (plexStatus && !plexStatus.encryptionKeyConfigured) || (jellyfinStatus && !jellyfinStatus.encryptionKeyConfigured)}
						<div class="flex items-start gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary">
							<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" />
							<div>
								<p class="font-heading font-semibold text-warning">MIRU_ENCRYPTION_KEY is not configured</p>
								<p class="mt-0.5 text-xs text-pretty">
									Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (at least 32 characters) in your environment to save Plex OAuth and Jellyfin Quick Connect credentials encrypted at rest.
								</p>
							</div>
						</div>
					{/if}
				{/if}

				{#if adminServers.length > 0}
					<div class="divide-y divide-border">
						{#each adminServers as srv (srv.id ?? `${srv.serverType}:${srv.name}`)}
							{@const wsBadge = websocketReadinessBadge(srv)}
							{@const connBadge = serverConnectionBadge(srv)}
							{@const envManaged = isEnvManagedServer(srv)}
							{@const secondaryHistorical = !srv.configured && srv.id !== null && hasAnotherConfiguredServerOfType(srv)}
							{@const overflowItems = serverOverflowItems(srv, envManaged, secondaryHistorical)}
							<div class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
								<div class="min-w-0 flex-1">
									<div class="flex flex-wrap items-center gap-1.5">
										<p class="font-heading text-sm font-semibold text-fg-primary">
											{srv.name}
										</p>
										<ServerBadge serverType={srv.serverType} compact />
										<StatusBadge tone={connBadge.tone}>
											{connBadge.label}
										</StatusBadge>
										<StatusBadge tone={wsBadge.tone}>{wsBadge.label}</StatusBadge>
										<Tag
											tone={srv.credentialSource === 'ENV_OVERRIDE' ? 'cyan' : 'neutral'}
										>
											{credentialSourceLabel(srv.credentialSource)}
										</Tag>
									</div>
									{#if srv.baseUrl}
										<p class="mt-1 truncate font-mono text-xs text-fg-muted">
											{#if srv.externalUrl}
												<span class="font-sans font-medium text-fg-secondary">Internal:</span>
											{/if}
											{srv.baseUrl}{srv.machineId ? ` · ${srv.machineId}` : ''}
										</p>
										{#if srv.externalUrl}
											<p class="mt-0.5 truncate font-mono text-xs text-fg-muted">
												<span class="font-sans font-medium text-fg-secondary">External:</span>
												{srv.externalUrl}
											</p>
										{/if}
									{:else if srv.externalUrl}
										<p class="mt-1 truncate font-mono text-xs text-fg-muted">
											<span class="font-sans font-medium text-fg-secondary">External:</span>
											{srv.externalUrl}
										</p>
									{:else}
										<p class="mt-1 text-xs text-fg-muted text-pretty">
											{#if srv.serverType === 'plex'}
												Use Plex PIN OAuth to sign in and auto-discover your server without extracting X-Plex-Token manually.
											{:else}
												Connect your Jellyfin server with Quick Connect — enter your server URL and approve the code as a Jellyfin administrator.
											{/if}
										</p>
									{/if}
									{#if srv.statusMessage && !srv.reachable}
										<p class="mt-1 text-xs text-fg-secondary">{srv.statusMessage}</p>
									{/if}
								</div>
								<div class="flex shrink-0 items-center gap-1.5">
									{#if envManaged}
										<Tag tone="cyan">Env managed</Tag>
									{/if}
									{#if srv.serverType === 'plex' && !secondaryHistorical}
										<Button variant={srv.configured ? 'outline' : 'secondary'} size="sm" onclick={() => startPlexOAuthWizard(srv.configured)}>
											<Link2 class="h-3.5 w-3.5" />
											{srv.configured ? 'Reconnect Plex' : 'Connect with Plex'}
										</Button>
									{:else if srv.serverType === 'jellyfin' && !envManaged && !secondaryHistorical}
										<Button
											variant={srv.configured ? 'outline' : 'secondary'}
											size="sm"
											disabled={jellyfinStatus !== null && !jellyfinStatus.encryptionKeyConfigured}
											title={jellyfinStatus && !jellyfinStatus.encryptionKeyConfigured
												? 'MIRU_ENCRYPTION_KEY must be configured (>= 32 characters)'
												: undefined}
											onclick={() => openJellyfinWizard(srv.configured)}
										>
											<Link2 class="h-3.5 w-3.5" />
											{srv.configured ? 'Reconnect Jellyfin' : 'Connect Jellyfin'}
										</Button>
									{:else if !envManaged && srv.canRemove && srv.id}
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
				{:else if plexStatus || jellyfinStatus}
					<div class="divide-y divide-border">
						{#if plexStatus}
							<div class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
								<div class="min-w-0">
									<div class="flex flex-wrap items-center gap-1.5">
										<p class="font-heading text-sm font-semibold text-fg-primary">
											{plexStatus.serverName || (plexStatus.configured ? 'Plex Media Server' : 'No Plex server connected')}
										</p>
										<ServerBadge serverType="plex" compact />
									</div>
									{#if plexStatus.baseUrl}
										<p class="mt-0.5 truncate font-mono text-xs text-fg-muted">
											{#if plexStatus.externalUrl}
												<span class="font-sans font-medium text-fg-secondary">Internal:</span>
											{/if}
											{plexStatus.baseUrl}{plexStatus.machineId ? ` · ${plexStatus.machineId}` : ''}
										</p>
										{#if plexStatus.externalUrl}
											<p class="mt-0.5 truncate font-mono text-xs text-fg-muted">
												<span class="font-sans font-medium text-fg-secondary">External:</span>
												{plexStatus.externalUrl}
											</p>
										{/if}
									{:else}
										<p class="mt-0.5 text-xs text-fg-muted text-pretty">
											Use Plex PIN OAuth to sign in and auto-discover your server without extracting X-Plex-Token manually.
										</p>
									{/if}
									{#if plexStatus.statusMessage && !plexStatus.reachable}
										<p class="mt-1 text-xs text-fg-secondary">{plexStatus.statusMessage}</p>
									{/if}
								</div>
								<div class="flex shrink-0 items-center gap-1.5">
									<Button variant={plexStatus.configured ? 'outline' : 'secondary'} size="sm" onclick={() => startPlexOAuthWizard(plexStatus.configured)}>
										<Link2 class="h-3.5 w-3.5" />
										{plexStatus.configured ? 'Reconnect Plex' : 'Connect with Plex'}
									</Button>
								</div>
							</div>
						{/if}

						{#if jellyfinStatus}
							<div class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
								<div class="min-w-0">
									<div class="flex flex-wrap items-center gap-1.5">
										<p class="font-heading text-sm font-semibold text-fg-primary">
											{jellyfinStatus.serverName || (jellyfinStatus.configured ? 'Jellyfin Server' : 'No Jellyfin server connected')}
										</p>
										<ServerBadge serverType="jellyfin" compact />
										<StatusBadge
											tone={jellyfinStatus.reachable ? 'success' : jellyfinStatus.configured ? 'warning' : 'neutral'}
										>
											{jellyfinStatus.reachable ? 'Connected' : jellyfinStatus.configured ? 'Unreachable' : 'Not configured'}
										</StatusBadge>
										<Tag
											tone={jellyfinStatus.credentialSource === 'ENV_OVERRIDE' ? 'cyan' : 'neutral'}
										>
											{credentialSourceLabel(jellyfinStatus.credentialSource)}
										</Tag>
									</div>
									{#if jellyfinStatus.baseUrl}
										<p class="mt-0.5 truncate font-mono text-xs text-fg-muted">
											{#if jellyfinStatus.externalUrl}
												<span class="font-sans font-medium text-fg-secondary">Internal:</span>
											{/if}
											{jellyfinStatus.baseUrl}{jellyfinStatus.machineId ? ` · ${jellyfinStatus.machineId}` : ''}{jellyfinStatus.version ? ` · v${jellyfinStatus.version}` : ''}
										</p>
										{#if jellyfinStatus.externalUrl}
											<p class="mt-0.5 truncate font-mono text-xs text-fg-muted">
												<span class="font-sans font-medium text-fg-secondary">External:</span>
												{jellyfinStatus.externalUrl}
											</p>
										{/if}
									{:else}
										<p class="mt-0.5 text-xs text-fg-muted text-pretty">
											Connect your Jellyfin server with Quick Connect — enter your server URL and approve the code as a Jellyfin administrator.
										</p>
									{/if}
									{#if jellyfinStatus.statusMessage && !jellyfinStatus.reachable}
										<p class="mt-1 text-xs text-fg-secondary">{jellyfinStatus.statusMessage}</p>
									{/if}
								</div>
								<div class="flex shrink-0 items-center gap-1.5">
									{#if jellyfinStatus.credentialSource === 'ENV_OVERRIDE'}
										<Tag tone="cyan">Env managed</Tag>
									{:else}
										<Button
											variant={jellyfinStatus.configured ? 'outline' : 'secondary'}
											size="sm"
											disabled={!jellyfinStatus.encryptionKeyConfigured}
											title={!jellyfinStatus.encryptionKeyConfigured
												? 'MIRU_ENCRYPTION_KEY must be configured (>= 32 characters)'
												: undefined}
											onclick={() => openJellyfinWizard(jellyfinStatus.configured)}
										>
											<Link2 class="h-3.5 w-3.5" />
											{jellyfinStatus.configured ? 'Reconnect Jellyfin' : 'Connect Jellyfin'}
										</Button>
									{/if}
								</div>
							</div>
						{/if}
					</div>
				{:else if loading}
					<p class="px-4 py-6 text-center text-xs text-fg-muted">Checking media server connections…</p>
				{/if}
			</section>

			<!-- System Health (/readyz & /healthz) -->
			{#if readiness || health}
				<section class="flex flex-wrap items-center justify-between gap-3 rounded-xl border border-border bg-surface px-4 py-3 shadow-xs dark:shadow-none">
					<div class="flex flex-wrap items-center gap-2">
						<span class="font-heading text-xs font-semibold text-fg-primary">System Status</span>
						{#if health?.version}
							<Tag tone="cyan" mono>v{health.version}</Tag>
						{/if}
						{#if latestRelease}
							<button
								type="button"
								onclick={() => (releaseNotesOpen = true)}
								class="inline-flex min-h-6 cursor-pointer items-center gap-1.5 rounded-full border border-primary/50 bg-primary-soft px-2.5 py-0.5 font-mono text-xs font-semibold text-primary-text transition-[background-color,border-color,transform] duration-150 hover:border-primary hover:bg-primary/20 active:scale-[0.97] motion-reduce:active:scale-100"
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
						<div class="flex items-center gap-2">
							<KeyRound class="h-4 w-4 shrink-0 text-fg-secondary" />
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								API Keys
							</h2>
						</div>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Send in the <code class="font-mono">X-Api-Key</code> or <code class="font-mono">Authorization: Bearer</code> header · Hashed at rest · Raw key shown once
						</p>
					</div>
					<Button variant="primary" size="sm" onclick={() => (createKeyOpen = true)} class="self-start shrink-0">
						<KeyRound class="h-3.5 w-3.5" />
						New API Key
					</Button>
				</div>

				{#if createdRawKey}
					<div class="flex flex-col gap-3 border-b border-border bg-success-soft px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
						<div class="min-w-0 flex-1">
							<p class="font-heading text-xs font-semibold text-success text-pretty">
								New API Key Created — Copy now, it will not be shown again
							</p>
							<p class="mt-2 break-all select-all rounded-lg border border-success/25 bg-surface/85 px-3 py-2 font-mono text-xs font-semibold text-fg-primary">
								{createdRawKey}
							</p>
						</div>
						<div class="flex shrink-0 items-center gap-2">
							<Button variant="outline" size="sm" onclick={copyKey} class="flex-1 sm:flex-none">
								{#if copied}
									<Check class="h-3.5 w-3.5 text-success" /> Copied
								{:else}
									<Copy class="h-3.5 w-3.5" /> Copy Key
								{/if}
							</Button>
							<Button
								variant="ghost"
								size="sm"
								onclick={() => {
									createdRawKey = null;
									copied = false;
								}}
								aria-label="Dismiss API key banner"
							>
								<X class="h-3.5 w-3.5" />
								Dismiss
							</Button>
						</div>
					</div>
				{/if}

				{#if loading && !hasLoaded}
					<p class="px-4 py-6 text-center text-xs text-fg-muted">Loading API keys…</p>
				{:else if apiKeys.length === 0}
					<div class="p-4">
						<EmptyState compact title="No API keys yet" description="Tools such as Kometa, Seerr or Grafana sign in with an API key." />
					</div>
				{:else}
					<div class="divide-y divide-border">
						{#each apiKeys as key (key.id)}
							{@const status = getApiKeyStatus(key)}
							{@const revoked = status === 'REVOKED'}
							{@const expired = status === 'EXPIRED'}
							<div class="flex flex-wrap items-center justify-between gap-3 px-4 py-3">
								<div class="min-w-0">
									<p class={revoked || expired ? 'font-heading text-xs font-semibold text-fg-muted line-through' : 'font-heading text-xs font-semibold text-fg-primary'}>
										{key.name}
									</p>
									<p class="mt-0.5 text-xs text-fg-muted text-pretty">
										<span class="font-mono">{key.keyPrefix}…</span> · {key.role} · {#if revoked}Revoked <Timestamp at={key.revokedAtMs} />{:else if key.lastUsedAtMs}Last used <Timestamp at={key.lastUsedAtMs} />{:else}Never used{/if} · {formatApiKeyExpiry(key.expiresAtMs, Date.now(), preferencesStore.prefs)}
									</p>
								</div>
								<div class="flex shrink-0 items-center gap-2">
									<StatusBadge tone={revoked ? 'danger' : expired ? 'warning' : 'success'}>
										{apiKeyStatusLabel(status)}
									</StatusBadge>
									{#if !revoked}
										<ConfirmDestructiveButton
											id={`revoke-key-${key.id}`}
											title={`Revoke API key '${key.name}'?`}
											description={revokeKeyDescription(key)}
											confirmLabel="Revoke"
											busyLabel="Revoking…"
											triggerLabel={`Revoke API key ${key.name}`}
											onconfirm={() => handleRevokeKey(key.id)}
										>
											Revoke
										</ConfirmDestructiveButton>
									{/if}
								</div>
							</div>
						{/each}
					</div>
				{/if}
			</section>
		{:else if activeSection === 'guardrails'}
			<!-- Stream Guardrails -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
				<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
					<div class="min-w-0 flex-1">
						<div class="flex items-center gap-2">
							<ShieldAlert class="h-4 w-4 shrink-0 text-fg-secondary" />
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Stream Guardrails
							</h2>
						</div>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Automated resource-protection rules (default disabled; test safely with Dry-Run Warn before enforcing)
						</p>
					</div>
					<Tag tone="neutral" class="self-start shrink-0">Evaluated on stream updates</Tag>
				</div>

				{#if guardrailNotice}
					<div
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
					<div role="alert" class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger">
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
											<StatusBadge tone={guardrailModeTone(rule.mode)}>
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
												<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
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
														class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-medium text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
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
														{editRuleSubmitting ? 'Saving…' : 'Save Guardrail Rule'}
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
					<p class="px-4 py-6 text-center text-xs text-fg-muted">Loading guardrail rules…</p>
				{/if}
			</section>

			<!-- Termination & Guardrail Audit Log -->
			<section
				use:smoothResize={{ duration: 220 }}
				class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none"
			>
				<div class="flex flex-wrap items-center justify-between gap-2 border-b border-border px-4 py-3.5">
					<div class="flex items-center gap-2">
						<h3 class="font-heading text-sm font-semibold text-fg-primary">
							Termination &amp; Guardrail Audit Log
						</h3>
						<Tag tone="neutral" mono>{auditTotalCount}</Tag>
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
							<RefreshCw class={`h-3 w-3 ${auditLoading ? 'animate-spin' : ''}`} />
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
							<EmptyState compact title="No terminations or guardrail events yet" class="py-4" />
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
										<span class="font-heading font-semibold text-cyan-hi">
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
		{:else if activeSection === 'import'}
			<!-- Data Import (Tautulli) -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
				<div class="flex flex-col gap-3 border-b border-border px-4 py-3.5 sm:flex-row sm:items-start sm:justify-between">
					<div class="min-w-0 flex-1">
						<div class="flex items-center gap-2">
							<Upload class="h-4 w-4 shrink-0 text-fg-secondary" />
							<h2 class="font-heading text-sm font-semibold text-fg-primary">
								Data Import (Tautulli)
							</h2>
						</div>
						<p class="mt-0.5 text-xs text-fg-muted text-pretty">
							Upload a <span class="font-mono">tautulli.db</span> SQLite database (max 1 GiB; compressed and uploaded in chunks) to import historical users and playback sessions.
						</p>
					</div>
					<Tag tone="neutral" class="self-start shrink-0">Safe to re-run</Tag>
				</div>

				<div class="flex flex-col gap-3 px-4 py-4 sm:flex-row sm:items-center sm:justify-between">
					<div class="flex min-w-0 flex-1 items-center gap-3">
						<label class="inline-flex cursor-pointer items-center gap-2 rounded-lg border border-border-strong bg-canvas px-3 py-2 font-heading text-xs font-semibold text-fg-primary transition-colors hover:border-cyan focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring">
							<Upload class="h-3.5 w-3.5 text-cyan-hi" />
							<span>Choose .db File</span>
							<input
								type="file"
								accept=".db,.sqlite,.sqlite3,.gz"
								onchange={handleImportFileChange}
								class="sr-only"
							/>
						</label>
						{#if selectedImportFile}
							<div class="min-w-0">
								<p class="truncate font-mono text-xs font-semibold text-fg-primary">
									{selectedImportFile.name}
								</p>
								<p class="font-mono text-xs text-fg-muted">
									{formatBytes(selectedImportFile.size)}
									{#if stagedUploadId !== null && stagedUploadFile === selectedImportFile}
										· Staged on server
									{/if}
								</p>
							</div>
						{:else}
							<span class="text-xs text-fg-muted">No database file selected</span>
						{/if}
					</div>

					<div class="flex flex-wrap items-center gap-2">
						{#if importSubmitting}
							<Button
								variant="outline"
								size="md"
								onclick={cancelTautulliImport}
							>
								<X class="h-3.5 w-3.5" />
								Cancel
							</Button>
						{/if}
						<Button
							variant="outline"
							size="md"
							disabled={!selectedImportFile || importFileInvalid || importSubmitting}
							onclick={() => runTautulliImport(true)}
						>
							<FileSpreadsheet class="h-3.5 w-3.5" />
							{importSubmitting ? 'Processing…' : 'Dry Run Preview'}
						</Button>
						<Button
							variant="primary"
							size="md"
							disabled={!selectedImportFile || importFileInvalid || importSubmitting}
							onclick={() => runTautulliImport(false)}
						>
							<Upload class="h-3.5 w-3.5" />
							{importSubmitting ? 'Importing…' : 'Run Import'}
						</Button>
					</div>
				</div>

				{#if importSubmitting && (uploadProgress || importJobProgress)}
					<div class="flex flex-col gap-2 border-t border-border bg-canvas/50 px-4 py-3">
						<div class="flex items-center justify-between gap-2 text-xs">
							<span class="font-medium text-fg-primary">
								{#if uploadProgress}
									{formatUploadStatusText(uploadProgress)}
								{:else if importJobProgress}
									{formatImportJobStatusText(importJobProgress)}
								{/if}
							</span>
							{#if uploadProgress && uploadProgress.percent !== null}
								<span class="font-mono text-xs text-fg-muted tabular-nums">
									{uploadProgress.percent}%
								</span>
							{/if}
						</div>
						<div
							role="progressbar"
							aria-label="Tautulli import progress"
							aria-valuemin={0}
							aria-valuemax={100}
							aria-valuenow={uploadProgress?.percent ?? undefined}
							class="relative h-1.5 w-full overflow-hidden rounded-full bg-subtle"
						>
							{#if uploadProgress?.percent !== null && uploadProgress?.percent !== undefined}
								<div
									class="h-full w-full origin-left rounded-full bg-cyan transition-transform duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none"
									style:transform={`scaleX(${Math.min(1, Math.max(0, uploadProgress.percent / 100)).toFixed(4)})`}
								></div>
							{:else}
								<div class="h-full w-2/5 rounded-full bg-cyan animate-indeterminate motion-reduce:w-full motion-reduce:opacity-65"></div>
							{/if}
						</div>
					</div>
				{/if}

				{#if importError}
					<div role="alert" class="border-t border-border bg-danger-soft px-4 py-3 text-xs text-danger">
						{importError}
					</div>
				{/if}

				{#if importReport}
					<div class="flex flex-col gap-3 border-t border-border px-4 py-4">
						<div class="flex flex-wrap items-center justify-between gap-2">
							<div class="flex items-center gap-2">
								<StatusBadge tone={importReport.dryRun ? 'cyan' : 'success'}>
									{importReport.dryRun ? 'Dry-run preview' : 'Import complete'}
								</StatusBadge>
								<span class="font-mono text-xs text-fg-muted">
									Server: {importReport.serverId}
								</span>
							</div>
							<span class="font-mono text-xs text-fg-muted tabular-nums">
								Users upserted: {importReport.usersUpserted}
							</span>
						</div>

						<div class="grid grid-cols-2 gap-4 border-t border-border pt-3 sm:grid-cols-5">
							<div>
								<p class="text-xs font-medium text-fg-muted">Users</p>
								<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">{importReport.usersDiscovered}</p>
							</div>
							<div>
								<p class="text-xs font-medium text-fg-muted">Rows Read</p>
								<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">{importReport.historyRowsRead}</p>
							</div>
							<div>
								<p class="text-xs font-medium text-fg-muted">
									{importReport.dryRun ? 'Would Import' : 'Imported'}
								</p>
								<p class="mt-0.5 font-mono text-base font-bold text-fg-primary tabular-nums">{importReport.historyImported}</p>
							</div>
							<div>
								<p class="text-xs font-medium text-fg-muted">Skipped Duplicates</p>
								<p class="mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums">{importReport.historySkippedDuplicate}</p>
							</div>
							<div>
								<p class="text-xs font-medium text-fg-muted">Malformed</p>
								<p class={importReport.malformedRows > 0 ? 'mt-0.5 font-mono text-base font-bold text-danger tabular-nums' : 'mt-0.5 font-mono text-base font-bold text-fg-secondary tabular-nums'}>
									{importReport.malformedRows}
								</p>
							</div>
						</div>

						{#if importReport.warnings.length > 0}
							<div class="border-t border-border pt-2.5">
								<button
									type="button"
									aria-expanded={warningsOpen}
									aria-controls="import-warnings-list"
									onclick={() => (warningsOpen = !warningsOpen)}
									class="flex w-full cursor-pointer items-center justify-between gap-2 py-1 text-left text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
								>
									<span>Warnings ({importReport.warnings.length})</span>
									<ChevronDown
										aria-hidden="true"
										class={warningsOpen
											? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
											: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
									/>
								</button>
								<div
									id="import-warnings-list"
									class="miru-collapse"
									data-open={warningsOpen ? 'true' : 'false'}
									aria-hidden={!warningsOpen}
									inert={!warningsOpen}
								>
									<div class="miru-collapse-inner">
										<ul class="flex flex-col gap-1 pt-1.5 font-mono text-xs text-fg-muted">
											{#each importReport.warnings as warning}
												<li>• {warning}</li>
											{/each}
										</ul>
									</div>
								</div>
							</div>
						{/if}
					</div>
				{/if}

				<div class="border-t border-border px-4 py-3">
					<button
						type="button"
						aria-expanded={largeDbTipsOpen}
						aria-controls="import-large-db-tips"
						onclick={() => (largeDbTipsOpen = !largeDbTipsOpen)}
						class="flex w-full cursor-pointer items-center justify-between gap-2 py-0.5 text-left font-heading text-xs font-semibold text-fg-secondary transition-colors hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						<span>Large database tips</span>
						<ChevronDown
							aria-hidden="true"
							class={largeDbTipsOpen
								? 'h-4 w-4 shrink-0 rotate-180 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'
								: 'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none'}
						/>
					</button>
					<div
						id="import-large-db-tips"
						class="miru-collapse"
						data-open={largeDbTipsOpen ? 'true' : 'false'}
						aria-hidden={!largeDbTipsOpen}
						inert={!largeDbTipsOpen}
					>
						<div class="miru-collapse-inner">
							<div class="flex flex-col gap-3 pt-3 text-xs text-fg-muted">
								<div class="flex flex-col gap-1.5">
									<div class="flex flex-wrap items-center justify-between gap-2">
										<p class="text-fg-secondary">
											Strip unused tables and metadata columns into a compact <span class="font-mono">tautulli-slim.db</span> before uploading (keeps <span class="font-mono">users</span>, <span class="font-mono">session_history</span>, needed <span class="font-mono">session_history_metadata</span> columns, and <span class="font-mono">session_history_media_info</span>):
										</p>
										<Button variant="outline" size="sm" onclick={copySlimDbCommand}>
											{#if slimCmdCopied}
												<Check class="h-3.5 w-3.5 text-success" />
												Copied
											{:else}
												<Copy class="h-3.5 w-3.5" />
												Copy SQLite command
											{/if}
										</Button>
									</div>
									<pre class="overflow-x-auto rounded-lg border border-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{TAUTULLI_SLIM_DB_COMMAND}</code></pre>
								</div>

								<div class="flex flex-col gap-1.5">
									<div class="flex flex-wrap items-center justify-between gap-2">
										<p class="text-fg-secondary">
											Or import directly on the Miru host with the headless CLI (bypasses HTTP limits):
										</p>
										<Button variant="outline" size="sm" onclick={copyCliImportCommand}>
											{#if cliCmdCopied}
												<Check class="h-3.5 w-3.5 text-success" />
												Copied
											{:else}
												<Copy class="h-3.5 w-3.5" />
												Copy CLI command
											{/if}
										</Button>
									</div>
									<pre class="overflow-x-auto rounded-lg border border-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary"><code>{TAUTULLI_CLI_IMPORT_COMMAND}</code></pre>
								</div>
							</div>
						</div>
					</div>
				</div>
			</section>
		{/if}
	</div>
	{/key}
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
			<WebhooksPanel servers={adminServers} />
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
			<ScheduledTasksPanel />
		</div>
	{/if}
</div>

{#snippet wizardStepBar(steps: ReadonlyArray<{ step: 1 | 2 | 3; label: string; shortLabel: string }>, currentStep: 1 | 2 | 3, label: string)}
	<ol aria-label={label} class="flex items-center gap-1.5 sm:gap-2">
		{#each steps as item, idx (item.step)}
			{@const active = currentStep === item.step}
			{@const completed = currentStep > item.step}
			<li
				aria-current={active ? 'step' : undefined}
				class={cn(
					'inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-lg px-2 py-1 font-heading text-xs font-semibold',
					active
						? 'bg-elevated text-fg-primary ring-1 ring-border-strong'
						: completed
							? 'text-fg-primary'
							: 'text-fg-muted'
				)}
			>
				<span
					class={cn(
						'inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full font-mono text-xs tabular-nums',
						active
							? 'bg-primary text-primary-fg'
							: completed
								? 'bg-success-soft text-success'
								: 'bg-elevated text-fg-muted'
					)}
				>
					{#if completed}
						<Check class="h-3 w-3" />
					{:else}
						{item.step}
					{/if}
				</span>
				<span class="sm:hidden">{item.shortLabel}</span>
				<span class="hidden sm:inline">{item.label}</span>
			</li>
			{#if idx < steps.length - 1}
				<li aria-hidden="true" class="h-px flex-1 bg-border"></li>
			{/if}
		{/each}
	</ol>
{/snippet}

<!-- Plex PIN OAuth Wizard Modal -->
<Modal
	bind:open={plexWizardOpen}
	onOpenChange={handleWizardOpenChange}
	size="lg"
	busy={wizardStep === 'saving'}
	title={plexWizardReconnecting ? 'Reconnect Plex Media Server' : 'Connect Plex Media Server'}
	description="Sign in with Plex PIN OAuth to auto-retrieve credentials and discover servers"
>
	{#snippet headerExtra()}
		{@render wizardStepBar(PLEX_WIZARD_STEPS, plexWizardStepIndex, 'Plex connection steps')}
	{/snippet}

	{#snippet banner()}
		{#if wizardError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{wizardError}
			</div>
		{/if}
	{/snippet}

	{#if wizardStep === 'starting' || wizardStep === 'discovering' || wizardStep === 'saving'}
		<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
			<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
			<div class="space-y-1">
				<p class="font-heading text-sm font-semibold text-fg-primary">
					{#if wizardStep === 'starting'}
						Creating Plex OAuth PIN…
					{:else if wizardStep === 'discovering'}
						Discovering Plex servers…
					{:else}
						Saving encrypted credentials &amp; reloading…
					{/if}
				</p>
				<p class="text-xs text-fg-muted">
					{#if wizardStep === 'starting'}
						Preparing a temporary authorization link with plex.tv.
					{:else if wizardStep === 'discovering'}
						Checking accessible Plex Media Servers and connection endpoints.
					{:else}
						Applying server configuration and starting live telemetry.
					{/if}
				</p>
			</div>
		</div>
	{:else if wizardStep === 'waiting'}
		<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
			<div class="flex items-center justify-between gap-2">
				<span class="inline-flex items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
					<Loader2 class="h-3.5 w-3.5 animate-spin text-cyan-hi motion-reduce:animate-none" />
					Waiting for Plex authorization…
				</span>
				<Tag tone="cyan" mono>{remainingCountdown}</Tag>
			</div>
			<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
				Open the Plex sign-in page below to authorize Miru with your Plex account, or copy the link to sign in on another device.
			</p>
			<div class="flex flex-col gap-2 sm:flex-row">
				<a
					href={oauthAuthUrl}
					target="_blank"
					rel="noopener noreferrer"
					class={buttonVariants({ variant: 'primary', size: 'md', class: 'w-full sm:w-auto sm:flex-1' })}
				>
					<ExternalLink class="h-3.5 w-3.5" />
					Open app.plex.tv Sign-In
				</a>
				<Button variant="outline" size="md" onclick={copyAuthUrl} class="w-full shrink-0 sm:w-auto">
					{#if authUrlCopied}
						<Check class="h-3.5 w-3.5 text-success" /> Link Copied
					{:else}
						<Copy class="h-3.5 w-3.5" /> Copy Sign-In URL
					{/if}
				</Button>
			</div>
			<p class="break-all rounded-lg border border-border/70 bg-canvas px-3 py-2 font-mono text-xs text-fg-muted">
				{oauthAuthUrl}
			</p>
		</div>
	{:else if wizardStep === 'expired'}
		<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
			<AlertTriangle class="h-6 w-6 text-warning" />
			<div class="max-w-sm">
				<p class="font-heading text-sm font-semibold text-fg-primary">Plex Sign-In Expired or Interrupted</p>
				<p class="mt-1 text-xs text-fg-secondary text-pretty">
					Start a fresh PIN session to authorize Miru with your Plex account.
				</p>
			</div>
		</div>
	{:else if wizardStep === 'select'}
		{#if discoveredServers.length === 0}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
				<p class="font-heading text-sm font-semibold text-fg-primary">No Plex Servers Found</p>
				<p class="max-w-sm text-xs text-fg-secondary text-pretty">
					This Plex account does not have any accessible Plex Media Server resources.
				</p>
			</div>
		{:else}
			<div class="flex flex-col gap-4">
				<div class="flex flex-col gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">1. Select Plex Server</span>
					{#each discoveredServers as srv (srv.machineId)}
						{@const active = srv.machineId === selectedMachineId}
						<button
							type="button"
							onclick={() => chooseServer(srv)}
							class={cn(
								'flex cursor-pointer flex-col gap-1 rounded-xl border p-3 text-left transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								active
									? 'border-cyan bg-cyan-soft/70 ring-1 ring-cyan'
									: 'border-transparent bg-elevated hover:border-border-strong'
							)}
						>
							<div class="flex items-center justify-between gap-2">
								<span class="font-heading text-sm font-semibold text-fg-primary">{srv.name}</span>
								<div class="flex items-center gap-1">
									{#if srv.owned}
										<Tag tone="neutral">Owned</Tag>
									{/if}
									<StatusBadge tone={srv.presence ? 'success' : 'neutral'}>
										{srv.presence ? 'Online' : 'Offline'}
									</StatusBadge>
								</div>
							</div>
							<p class="font-mono text-xs text-fg-muted">
								{[srv.platform, srv.productVersion ? `v${srv.productVersion}` : null, srv.machineId]
									.filter(Boolean)
									.join(' · ')}
							</p>
						</button>
					{/each}
				</div>

				{#if selectedServer}
					<div class="flex flex-col gap-2.5 border-t border-border pt-4">
						<span class="font-heading text-xs font-semibold text-fg-primary">2. Choose Connection URI</span>
						<div class="flex flex-col gap-1.5">
							{#each selectedServer.connections as conn (conn.uri)}
								{@const checked = selectedConnectionUri === conn.uri}
								<label
									class={cn(
										'flex cursor-pointer items-center justify-between gap-2 rounded-lg border px-3 py-2.5 text-xs transition-colors',
										checked ? 'border-cyan bg-cyan-soft/50' : 'border-transparent bg-elevated hover:border-border-strong'
									)}
								>
									<div class="flex min-w-0 items-center gap-2.5">
										<input
											type="radio"
											name="plex-connection-uri"
											value={conn.uri}
											checked={checked}
											onchange={() => (selectedConnectionUri = conn.uri)}
											class="shrink-0 accent-cyan"
										/>
										<span class="truncate font-mono text-xs text-fg-primary" title={conn.uri}>{conn.uri}</span>
									</div>
									<div class="flex shrink-0 items-center gap-1">
										<Tag tone={conn.local ? 'cyan' : conn.relay ? 'warning' : 'neutral'}>
											{connectionLabel(conn)}
										</Tag>
										<Tag tone="neutral" mono>{conn.protocol.toUpperCase()}</Tag>
									</div>
								</label>
							{/each}
						</div>

						<label class="mt-1 flex flex-col gap-1">
							<span class="font-heading text-xs font-semibold text-fg-secondary">
								Or enter custom connection URI
							</span>
							<input
								type="url"
								bind:value={selectedConnectionUri}
								placeholder="http://192.168.1.50:32400"
								class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
						</label>

						<label class="mt-1 flex flex-col gap-1">
							<span class="font-heading text-xs font-semibold text-fg-primary">
								External URL <span class="font-normal text-fg-muted">(optional)</span>
							</span>
							<input
								type="url"
								bind:value={plexExternalUrlInput}
								placeholder="https://plex.example.com"
								class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
							<span class="text-xs text-fg-muted text-pretty">
								Browser-reachable URL (e.g. <code class="font-mono">https://plex.example.com</code> or <code class="font-mono">https://app.plex.tv</code>) for &ldquo;Open in Plex&rdquo; links and webhooks. Leave blank to keep any existing external URL.
							</span>
						</label>
					</div>
				{/if}
			</div>
		{/if}
	{:else if wizardStep === 'done' && selectResult}
		<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
			<CheckCircle2 class="h-8 w-8 text-success" />
			<div class="max-w-md">
				<p class="font-heading text-sm font-semibold text-fg-primary">
					{selectResult.serverName} Saved
				</p>
				<p class="mt-1 font-mono text-xs text-fg-secondary">{selectResult.baseUrl}</p>
				<p class="mt-2 text-xs text-fg-secondary text-pretty">
					{#if selectResult.envOverrideActive}
						Encrypted credentials were saved to the database, but static environment variables remain active.
					{:else if selectResult.hotReloaded}
						Miru hot-reloaded the live Plex pipeline without restarting.
					{:else}
						Credentials saved.
					{/if}
				</p>
			</div>
		</div>
	{/if}

	{#snippet footer()}
		{#if wizardStep === 'waiting'}
			<span class="text-xs text-fg-muted">Checking plex.tv automatically…</span>
			<Button variant="ghost" size="sm" onclick={() => handleWizardOpenChange(false)} class="ml-auto">
				Cancel
			</Button>
		{:else if wizardStep === 'expired'}
			<div class="ml-auto flex items-center gap-2">
				<Button variant="ghost" size="sm" onclick={() => handleWizardOpenChange(false)}>
					Close
				</Button>
				<Button variant="primary" size="sm" onclick={() => startPlexOAuthWizard()}>
					<RefreshCw class="h-3.5 w-3.5" />
					Retry
				</Button>
			</div>
		{:else if wizardStep === 'select'}
			{#if discoveredServers.length === 0}
				<div class="ml-auto flex items-center gap-2">
					<Button variant="ghost" size="sm" onclick={() => handleWizardOpenChange(false)}>
						Close
					</Button>
					<Button variant="primary" size="sm" onclick={() => startPlexOAuthWizard()}>
						Try Another Account
					</Button>
				</div>
			{:else}
				<span class="truncate text-xs text-fg-muted">
					{selectedServer ? `Selected: ${selectedServer.name}` : 'Select a Plex server'}
				</span>
				<div class="ml-auto flex items-center gap-2">
					<Button variant="ghost" size="sm" onclick={() => handleWizardOpenChange(false)}>
						Cancel
					</Button>
					<Button
						variant="primary"
						size="sm"
						disabled={!selectedMachineId || !selectedConnectionUri.trim()}
						onclick={handleConfirmServerSelection}
					>
						Save &amp; Connect Server
					</Button>
				</div>
			{/if}
		{:else if wizardStep === 'done'}
			<span class="text-xs text-fg-muted">Live telemetry ready</span>
			<Button variant="primary" size="sm" onclick={() => handleWizardOpenChange(false)} class="ml-auto">
				Done
			</Button>
		{:else}
			<span class="text-xs text-fg-muted">Please wait…</span>
			<Button
				variant="ghost"
				size="sm"
				disabled={wizardStep === 'saving'}
				onclick={() => handleWizardOpenChange(false)}
				class="ml-auto"
			>
				Cancel
			</Button>
		{/if}
	{/snippet}
</Modal>

<!-- Jellyfin Quick Connect Wizard Modal -->
<Modal
	bind:open={jellyfinWizardOpen}
	onOpenChange={handleJellyfinWizardOpenChange}
	size="lg"
	busy={jellyfinWizardStep === 'starting'}
	onsubmit={jellyfinWizardStep === 'url' ? startJellyfinQuickConnect : undefined}
	autoFocusSelector={jellyfinWizardStep === 'url' ? '#jellyfin-server-url-input' : undefined}
	title={jellyfinWizardReconnecting ? 'Reconnect Jellyfin Server' : 'Connect Jellyfin Server'}
	description="Pair your Jellyfin server with Quick Connect — requires a Jellyfin administrator account"
>
	{#snippet headerExtra()}
		{@render wizardStepBar(JELLYFIN_WIZARD_STEPS, jellyfinWizardStepIndex, 'Jellyfin connection steps')}
	{/snippet}

	{#snippet banner()}
		{#if jellyfinWizardError && jellyfinWizardStep !== 'expired' && jellyfinWizardStep !== 'error'}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{jellyfinWizardError}
			</div>
		{/if}
	{/snippet}

	{#if jellyfinWizardStep === 'url'}
		<div class="flex flex-col gap-4">
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">Jellyfin Server URL</span>
				<input
					id="jellyfin-server-url-input"
					type="url"
					required
					placeholder="http://192.168.1.50:8096"
					bind:value={jellyfinUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					Enter the base URL Miru should use to reach your Jellyfin server (<code class="font-mono">http://</code> or <code class="font-mono">https://</code>).
				</span>
			</label>
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					type="url"
					placeholder="https://jellyfin.example.com"
					bind:value={jellyfinExternalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					Optional browser-reachable URL for Docker or Kubernetes setups where Miru connects via an internal address. Used for the Quick Connect link below, &ldquo;Open in Jellyfin&rdquo; links, and webhooks.
				</span>
			</label>
		</div>
	{:else if jellyfinWizardStep === 'starting'}
		<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
			<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
			<p class="font-heading text-sm font-semibold text-fg-primary">
				Connecting to Jellyfin &amp; generating Quick Connect code…
			</p>
		</div>
	{:else if jellyfinWizardStep === 'waiting'}
		<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
			<div class="flex items-center justify-between gap-2">
				<div class="min-w-0">
					<p class="truncate font-heading text-sm font-semibold text-fg-primary">
						{jellyfinServerName}
						{#if jellyfinServerVersion}
							<span class="ml-1 font-mono text-xs font-normal text-fg-muted">v{jellyfinServerVersion}</span>
						{/if}
					</p>
					<span class="mt-0.5 inline-flex items-center gap-1.5 text-xs text-fg-secondary">
						<Loader2 class="h-3 w-3 animate-spin text-cyan-hi motion-reduce:animate-none" />
						Waiting for administrator approval…
					</span>
				</div>
				<Tag tone="cyan" mono>{remainingJellyfinCountdown}</Tag>
			</div>

			<div class="flex flex-col items-center gap-2.5 rounded-xl border border-border bg-canvas px-4 py-5 text-center">
				<span class="font-heading text-xs font-semibold text-fg-muted">Quick Connect code</span>
				<p
					data-testid="jellyfin-qc-code"
					class="select-all font-mono text-3xl font-bold tracking-[0.28em] tabular-nums text-cyan-hi sm:text-4xl"
				>
					{jellyfinCode}
				</p>
				<Button variant="outline" size="sm" onclick={copyJellyfinCode}>
					{#if jellyfinCodeCopied}
						<Check class="h-3.5 w-3.5 text-success" /> Code Copied
					{:else}
						<Copy class="h-3.5 w-3.5" /> Copy Code
					{/if}
				</Button>
			</div>

			{#if jellyfinQuickConnectHref}
				<div class="flex flex-col gap-1">
					<a
						href={jellyfinQuickConnectHref}
						target="_blank"
						rel="noopener noreferrer"
						class={buttonVariants({ variant: 'primary', size: 'md', class: 'w-full' })}
					>
						<ExternalLink class="h-3.5 w-3.5" />
						Open Jellyfin Quick Connect
					</a>
					<p class="truncate text-center font-mono text-xs text-fg-muted" title={jellyfinQuickConnectTargetUrl}>
						{jellyfinQuickConnectTargetUrl}
					</p>
				</div>
			{/if}

			<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
				Approve the code in Jellyfin while signed in as an administrator. The Quick Connect page usually has the
				code filled in; if not, paste it{jellyfinCodeCopied ? ' from your clipboard' : ''}. You can also open your
				profile → Quick Connect in Jellyfin yourself.
			</p>
		</div>
	{:else if jellyfinWizardStep === 'expired'}
		<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
			<AlertTriangle class="h-6 w-6 text-warning" />
			<div class="max-w-sm">
				<p class="font-heading text-sm font-semibold text-fg-primary">Quick Connect Code Expired</p>
				<p role="alert" class="mt-1 text-xs text-fg-secondary text-pretty">
					{jellyfinWizardError ?? 'Quick Connect code expired. Start again to generate a new code.'}
				</p>
			</div>
		</div>
	{:else if jellyfinWizardStep === 'error'}
		<div class="flex flex-col items-center gap-3 rounded-xl bg-danger-soft px-5 py-6 text-center">
			<AlertTriangle class="h-6 w-6 text-danger" />
			<div class="max-w-sm">
				<p class="font-heading text-sm font-semibold text-fg-primary">Jellyfin Authorization Failed</p>
				<p role="alert" class="mt-1 text-xs text-danger text-pretty">
					{jellyfinWizardError ?? 'Failed to connect Jellyfin server.'}
				</p>
			</div>
		</div>
	{:else if jellyfinWizardStep === 'done' && jellyfinConnectResult}
		<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
			<CheckCircle2 class="h-8 w-8 text-success" />
			<div class="max-w-md">
				<p class="font-heading text-sm font-semibold text-fg-primary">
					{jellyfinConnectResult.serverName ?? jellyfinServerName} Connected
				</p>
				<p class="mt-1 font-mono text-xs text-fg-secondary">
					{jellyfinConnectResult.baseUrl ?? jellyfinUrlInput}
					{#if jellyfinConnectResult.serverVersion ?? jellyfinServerVersion}
						· v{jellyfinConnectResult.serverVersion ?? jellyfinServerVersion}
					{/if}
				</p>
				<p class="mt-2 text-xs text-fg-secondary text-pretty">
					{#if jellyfinConnectResult.envOverrideActive}
						Encrypted credentials were saved to the database, but static environment variables remain active.
					{:else if jellyfinConnectResult.hotReloaded}
						Miru hot-reloaded the live Jellyfin pipeline without restarting.
					{:else}
						Credentials saved.
					{/if}
				</p>
			</div>
		</div>
	{/if}

	{#snippet footer()}
		{#if jellyfinWizardStep === 'url'}
			<span class="text-xs text-fg-muted">Requires a Jellyfin admin account</span>
			<div class="ml-auto flex items-center gap-2">
				<Button type="button" variant="ghost" size="sm" onclick={() => handleJellyfinWizardOpenChange(false)}>
					Cancel
				</Button>
				<Button type="submit" variant="primary" size="sm">
					<Link2 class="h-3.5 w-3.5" />
					Connect
				</Button>
			</div>
		{:else if jellyfinWizardStep === 'waiting'}
			<Button
				type="button"
				variant="outline"
				size="sm"
				onclick={() => {
					stopJellyfinTimers();
					jellyfinWizardError = null;
					jellyfinWizardStep = 'url';
				}}
			>
				<ArrowLeft class="h-3.5 w-3.5" />
				Change URL
			</Button>
			<Button type="button" variant="ghost" size="sm" onclick={() => handleJellyfinWizardOpenChange(false)} class="ml-auto">
				Cancel
			</Button>
		{:else if jellyfinWizardStep === 'expired'}
			<div class="ml-auto flex items-center gap-2">
				<Button type="button" variant="ghost" size="sm" onclick={() => handleJellyfinWizardOpenChange(false)}>
					Close
				</Button>
				<Button type="button" variant="primary" size="sm" onclick={() => startJellyfinQuickConnect()}>
					<RefreshCw class="h-3.5 w-3.5" />
					Try Again
				</Button>
			</div>
		{:else if jellyfinWizardStep === 'error'}
			<div class="ml-auto flex items-center gap-2">
				<Button type="button" variant="ghost" size="sm" onclick={() => handleJellyfinWizardOpenChange(false)}>
					Close
				</Button>
				<Button
					type="button"
					variant="primary"
					size="sm"
					onclick={() => {
						jellyfinWizardError = null;
						jellyfinWizardStep = 'url';
					}}
				>
					<RefreshCw class="h-3.5 w-3.5" />
					Try Again
				</Button>
			</div>
		{:else if jellyfinWizardStep === 'done'}
			<span class="text-xs text-fg-muted">Live telemetry ready</span>
			<Button type="button" variant="primary" size="sm" onclick={() => handleJellyfinWizardOpenChange(false)} class="ml-auto">
				Done
			</Button>
		{:else}
			<span class="text-xs text-fg-muted">Please wait…</span>
			<Button type="button" variant="ghost" size="sm" disabled class="ml-auto">
				Cancel
			</Button>
		{/if}
	{/snippet}
</Modal>

<!-- Create API Key Modal -->
<Modal
	bind:open={createKeyOpen}
	onOpenChange={(v) => {
		if (keySubmitting) return;
		createKeyOpen = v;
		if (!v) createKeyError = null;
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
		<span class="text-xs text-fg-muted">Raw key is shown once after creation</span>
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

<!-- Edit Server External URL Modal -->
<Modal
	bind:open={editExternalUrlOpen}
	onOpenChange={(v) => {
		if (editExternalUrlSubmitting) return;
		editExternalUrlOpen = v;
		if (!v) {
			editExternalUrlError = null;
			editExternalUrlTarget = null;
		}
	}}
	size="md"
	busy={editExternalUrlSubmitting}
	onsubmit={handleSaveExternalUrl}
	autoFocusSelector="#edit-external-url-input"
	title={`Edit External URL · ${editExternalUrlTarget?.name ?? ''}`}
	description="Configure the browser-reachable URL used for media links and webhooks"
>
	{#snippet banner()}
		{#if editExternalUrlError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{editExternalUrlError}
			</div>
		{/if}
	{/snippet}

	{#if editExternalUrlTarget}
		<div class="flex flex-col gap-4">
			{#if editExternalUrlTarget.baseUrl}
				<div class="rounded-xl bg-elevated px-3.5 py-2.5 text-xs">
					<span class="font-heading font-semibold text-fg-secondary">Internal URL</span>
					<p class="mt-0.5 truncate font-mono text-fg-muted" title={editExternalUrlTarget.baseUrl}>
						{editExternalUrlTarget.baseUrl}
					</p>
				</div>
			{/if}

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					id="edit-external-url-input"
					type="url"
					placeholder={editExternalUrlTarget.serverType === 'plex'
						? 'https://plex.example.com'
						: 'https://jellyfin.example.com'}
					bind:value={editExternalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					{#if editExternalUrlTarget.serverType === 'plex'}
						Browser-reachable URL (e.g. <code class="font-mono">https://plex.example.com</code> or <code class="font-mono">https://app.plex.tv</code>). Leave blank to clear.
					{:else}
						Browser-reachable URL (e.g. <code class="font-mono">https://jellyfin.example.com</code>). Leave blank to clear.
					{/if}
				</span>
			</label>
		</div>
	{/if}

	{#snippet footer()}
		{#if editExternalUrlTarget?.externalUrl}
			<Button
				type="button"
				variant="outline"
				size="sm"
				disabled={editExternalUrlSubmitting}
				onclick={() => submitExternalUrlUpdate(null)}
			>
				Clear URL
			</Button>
		{/if}
		<div class="ml-auto flex items-center gap-2">
			<Button
				type="button"
				variant="ghost"
				size="sm"
				disabled={editExternalUrlSubmitting}
				onclick={() => (editExternalUrlOpen = false)}
			>
				Cancel
			</Button>
			<Button type="submit" variant="primary" size="sm" disabled={editExternalUrlSubmitting}>
				{editExternalUrlSubmitting ? 'Saving…' : 'Save External URL'}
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
		if (!v) disconnectError = null;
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
				<li>Miru stops WebSocket updates, polling, library/user sync, and guardrails for this server immediately.</li>
				<li>Any active streams close into playback history if they meet the minimum play duration.</li>
				<li>
					<strong class="text-fg-primary">Playback history, users, and libraries are kept</strong> and remain visible as disconnected. Reconnecting this server later continues its history.
				</li>
				<li>
					{#if disconnectTarget.serverType === 'jellyfin'}
						Miru will also revoke its API key on Jellyfin (or show manual cleanup instructions if unreachable).
					{:else}
						Stored credentials are deleted from Miru; to revoke Plex authorization, remove Miru under Settings → Authorized Devices in Plex.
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
		if (!v) {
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
				class="text-primary-text underline decoration-primary/40 underline-offset-2 hover:text-cyan-hi"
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
