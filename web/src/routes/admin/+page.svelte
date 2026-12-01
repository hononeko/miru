<script lang="ts">
	import { onDestroy, onMount } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowUpCircle from '@lucide/svelte/icons/arrow-up-circle';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
	import Download from '@lucide/svelte/icons/download';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import FileSpreadsheet from '@lucide/svelte/icons/file-spreadsheet';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import Plus from '@lucide/svelte/icons/plus';
	import Power from '@lucide/svelte/icons/power';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import Server from '@lucide/svelte/icons/server';
	import ShieldAlert from '@lucide/svelte/icons/shield-alert';
	import SlidersHorizontal from '@lucide/svelte/icons/sliders-horizontal';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import Unplug from '@lucide/svelte/icons/unplug';
	import Upload from '@lucide/svelte/icons/upload';
	import Users from '@lucide/svelte/icons/users';
	import Webhook from '@lucide/svelte/icons/webhook';
	import X from '@lucide/svelte/icons/x';
	import {
		api,
		MiruApiError,
		tautulliImportTooLargeMessage,
		unwrap,
		uploadBinaryAvatar,
		validateAvatarFile,
		validateTautulliImportFile
	} from '$api/client';
	import type {
		AccountResponse,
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
		TerminationAuditSource,
		UpdateAccountRequest,
		UserSummaryDto
	} from '$api/types';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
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
	import { jellyfinQuickConnectTarget, jellyfinQuickConnectUrl } from '$lib/jellyfin';
	import { latestRequest } from '$lib/latestRequest';
	import { clearRouteCache, readRouteCache, writeRouteCache } from '$lib/routeCache';
	import { parseReleaseNotes, type ReleaseNoteInline } from '$lib/releaseNotes';
	import ActionMenu, { type ActionMenuItem } from '$components/ui/ActionMenu.svelte';
	import ConfirmDestructiveButton from '$components/ui/ConfirmDestructiveButton.svelte';
	import ConfirmDialog from '$components/ui/ConfirmDialog.svelte';
	import ProxiedImage from '$components/miru/ProxiedImage.svelte';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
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
		safeInitial,
		validatePassword,
		type ApiKeyExpiryPreset
	} from '$lib/utils';

	type AdminSectionId = 'servers' | 'accounts' | 'api-keys' | 'guardrails' | 'webhooks' | 'import';
	type WizardStep = 'starting' | 'waiting' | 'expired' | 'discovering' | 'select' | 'saving' | 'done';
	type JellyfinWizardStep = 'url' | 'starting' | 'waiting' | 'expired' | 'error' | 'done';

	const ADMIN_SECTIONS: ReadonlyArray<SegmentOption<AdminSectionId>> = [
		{ value: 'servers', label: 'Servers', icon: Server },
		{ value: 'accounts', label: 'Accounts', icon: Users },
		{ value: 'api-keys', label: 'API Keys', icon: KeyRound },
		{ value: 'guardrails', label: 'Guardrails', icon: ShieldAlert },
		{ value: 'webhooks', label: 'Webhooks', icon: Webhook },
		{ value: 'import', label: 'Import', icon: Upload }
	];

	const VALID_SECTIONS = new Set<AdminSectionId>(ADMIN_SECTIONS.map((section) => section.value));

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

	$effect(() => {
		if (activeSection === 'webhooks') {
			webhooksMounted = true;
		}
	});

	function selectSection(section: AdminSectionId) {
		if (section !== activeSection) {
			animateTabPanel = true;
		}
		activeSection = section;
		if (section === 'webhooks') {
			webhooksMounted = true;
		}
		if (typeof window === 'undefined') return;
		const nextUrl = `${window.location.pathname}#${section}`;
		window.history.replaceState(window.history.state, '', nextUrl);
	}

	interface AdminConsoleSnapshot {
		accounts: AccountResponse[];
		emailLinkingEnabled: boolean;
		apiKeys: ApiKeyResponse[];
		mediaUsers: UserSummaryDto[];
		health: HealthResponse | null;
		readiness: ReadinessResponse | null;
		plexStatus: PlexConnectionStatus | null;
		jellyfinStatus: JellyfinConnectionStatus | null;
		adminServers: AdminServerStatusDto[];
		guardrails: GuardrailRuleDto[];
		auditEntries: TerminationAuditEntryDto[];
		auditTotalCount: number;
		loadedAuditSourceFilter: 'ALL' | TerminationAuditSource;
		systemUpdate: SystemUpdateStatusResponse | null;
	}

	const ADMIN_CACHE_KEY = 'admin:console';
	const cachedAdmin = readRouteCache<AdminConsoleSnapshot>(ADMIN_CACHE_KEY);

	let accounts = $state<AccountResponse[]>(cachedAdmin?.accounts ?? []);
	let emailLinkingEnabled = $state(cachedAdmin?.emailLinkingEnabled ?? false);
	let apiKeys = $state<ApiKeyResponse[]>(cachedAdmin?.apiKeys ?? []);
	let mediaUsers = $state<UserSummaryDto[]>(cachedAdmin?.mediaUsers ?? []);
	let health = $state<HealthResponse | null>(cachedAdmin?.health ?? null);
	let readiness = $state<ReadinessResponse | null>(cachedAdmin?.readiness ?? null);
	let systemUpdate = $state<SystemUpdateStatusResponse | null>(cachedAdmin?.systemUpdate ?? null);
	let releaseNotesOpen = $state(false);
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
	let plexStatus = $state<PlexConnectionStatus | null>(cachedAdmin?.plexStatus ?? null);
	let jellyfinStatus = $state<JellyfinConnectionStatus | null>(cachedAdmin?.jellyfinStatus ?? null);
	let adminServers = $state<AdminServerStatusDto[]>(cachedAdmin?.adminServers ?? []);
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
	let guardrails = $state<GuardrailRuleDto[]>(cachedAdmin?.guardrails ?? []);
	let auditEntries = $state<TerminationAuditEntryDto[]>(cachedAdmin?.auditEntries ?? []);
	let auditTotalCount = $state(cachedAdmin?.auditTotalCount ?? 0);
	let auditSourceFilter = $state<'ALL' | TerminationAuditSource>('ALL');
	let loadedAuditSourceFilter = $state<'ALL' | TerminationAuditSource>(
		cachedAdmin?.loadedAuditSourceFilter ?? 'ALL'
	);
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
	let auditLoading = $state(false);
	let guardrailError = $state<string | null>(null);
	let loading = $state(cachedAdmin === null);
	let hasLoaded = $state(cachedAdmin !== null);
	let error = $state<string | null>(null);
	const startAdminLoadRequest = latestRequest();
	const startAuditRequest = latestRequest();
	const canPrevAuditPage = $derived(auditOffset > 0);
	const canNextAuditPage = $derived(auditOffset + AUDIT_PAGE_SIZE < auditTotalCount);

	// Guardrail Edit Sheet
	let editRuleTarget = $state<GuardrailRuleDto | null>(null);
	let editRuleOpen = $state(false);
	let editRuleMode = $state<GuardrailMode>('DISABLED');
	let editRuleThreshold = $state<number>(30);
	let editRuleMessage = $state('');
	let editRuleSubmitting = $state(false);
	let editRuleError = $state<string | null>(null);

	// Newly created API key one-time reveal
	let createdRawKey = $state<string | null>(null);
	let copied = $state(false);

	// Create Account Sheet
	let createAccountOpen = $state(false);
	let newUsername = $state('');
	let newDisplayName = $state('');
	let newEmail = $state('');
	let newPassword = $state('');
	let newRole = $state<MiruRole>('USER');
	let accountSubmitting = $state(false);
	let createAccountError = $state<string | null>(null);

	// Manage Account Sheet & inline actions
	let accountNotice = $state<string | null>(null);
	let accountActionBusyId = $state<string | null>(null);
	let accountMenuTriggerRefs = $state<Record<string, HTMLButtonElement | null>>({});
	let deleteAccountTarget = $state<AccountResponse | null>(null);
	let deleteAccountOpen = $state(false);
	let deleteAccountTriggerEl = $state<HTMLButtonElement | null>(null);

	function openDeleteAccountConfirm(acc: AccountResponse) {
		deleteAccountTarget = acc;
		deleteAccountTriggerEl = accountMenuTriggerRefs[acc.id] ?? null;
		deleteAccountOpen = true;
	}

	function deleteAccountDescription(acc: AccountResponse): string {
		return (
			'Signs them out and deletes their API keys and preferences. Watch history stays.' +
			(acc.authProvider === 'OIDC' ? ' They can sign in with SSO again, as a new account.' : '')
		);
	}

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

	function accountOverflowItems(acc: AccountResponse, disableReason: string | null): ActionMenuItem[] {
		const items: ActionMenuItem[] = [
			{
				id: 'link',
				label: 'Link Users',
				icon: Link2,
				opensDialog: true,
				onselect: () => openLinkSheet(acc)
			},
			{
				id: 'toggle-disabled',
				label: acc.disabled ? 'Enable' : 'Disable',
				icon: Power,
				disabled: accountActionBusyId === acc.id || disableReason !== null,
				title: disableReason ?? undefined,
				onselect: () => void handleToggleDisabled(acc)
			}
		];
		if (acc.id !== authStore.principal?.accountId) {
			items.push({
				id: 'delete',
				label: 'Delete',
				icon: Trash2,
				tone: 'danger',
				separatorBefore: true,
				opensDialog: true,
				onselect: () => openDeleteAccountConfirm(acc)
			});
		}
		return items;
	}

	let manageTarget = $state<AccountResponse | null>(null);
	let manageOpen = $state(false);
	// 'AUTO': the role comes from the account's SSO groups
	let manageRole = $state<MiruRole | 'AUTO'>('USER');
	let manageDisabled = $state(false);
	let managePassword = $state('');
	let manageDisplayName = $state('');
	let manageImportServerId = $state('');
	let manageAvatarBusy = $state(false);
	// Imports and avatar changes save at once, so Save may have nothing left to send
	let manageProfileSaved = $state(false);
	let manageProfileNotice = $state<string | null>(null);
	let manageAvatarInputEl: HTMLInputElement | undefined = $state();
	let manageSubmitting = $state(false);
	let manageError = $state<string | null>(null);

	// Link Media Users Sheet
	let linkTarget = $state<AccountResponse | null>(null);
	let linkOpen = $state(false);
	let selectedMediaUserIds = $state<string[]>([]);
	let linkSubmitting = $state(false);
	let linkError = $state<string | null>(null);

	// Create API Key Sheet
	let createKeyOpen = $state(false);
	let newKeyName = $state('');
	let newKeyRole = $state<MiruRole>('USER');
	let newKeyExpiryPreset = $state<ApiKeyExpiryPreset>('never');
	let newKeyCustomDate = $state('');
	let createKeyError = $state<string | null>(null);
	let keySubmitting = $state(false);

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
				await loadAll();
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

	// Plex PIN OAuth Wizard Sheet
	let plexWizardOpen = $state(false);
	let wizardStep = $state<WizardStep>('starting');
	let wizardError = $state<string | null>(null);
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

	// Jellyfin Quick Connect Wizard Sheet
	let jellyfinWizardOpen = $state(false);
	let jellyfinWizardStep = $state<JellyfinWizardStep>('url');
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
		importAbortController?.abort();
		clearStagedUpload();
	});
	function cacheAdminSnapshot() {
		writeRouteCache<AdminConsoleSnapshot>(ADMIN_CACHE_KEY, {
			accounts,
			emailLinkingEnabled,
			apiKeys,
			mediaUsers,
			health,
			readiness,
			plexStatus,
			jellyfinStatus,
			adminServers,
			guardrails,
			auditEntries,
			auditTotalCount,
			loadedAuditSourceFilter,
			systemUpdate
		});
	}

	async function loadAll() {
		const isLatest = startAdminLoadRequest();
		const requestedAuditSource = auditSourceFilter;
		const requestedAuditOffset = auditOffset;
		loading = !hasLoaded;
		error = null;
		guardrailError = null;
		try {
			const [accRes, keyRes, usrRes, healthRes, readyRes, plexRes, jellyfinRes, srvRes, guardrailsRes, auditRes] = await Promise.all([
				api.GET('/api/v1/admin/accounts'),
				api.GET('/api/v1/admin/api-keys'),
				api.GET('/api/v1/users', { params: { query: { merged: false } } }),
				api.GET('/healthz'),
				api.GET('/readyz'),
				api.GET('/api/v1/admin/plex/status'),
				api.GET('/api/v1/admin/jellyfin/status').catch(() => ({ data: undefined })),
				api.GET('/api/v1/admin/servers').catch(() => ({ data: undefined })),
				api.GET('/api/v1/admin/guardrails'),
				api.GET('/api/v1/admin/guardrails/audit', {
					params: {
						query: {
							source: requestedAuditSource === 'ALL' ? undefined : requestedAuditSource,
							limit: AUDIT_PAGE_SIZE,
							offset: requestedAuditOffset
						}
					}
				})
			]);
			if (!isLatest()) return;
			const accountList = unwrap(accRes);
			accounts = accountList.accounts;
			emailLinkingEnabled = accountList.emailLinkingEnabled;
			apiKeys = unwrap(keyRes).apiKeys;
			mediaUsers = usrRes.data?.users ?? [];
			health = healthRes.data ?? null;
			readiness = readyRes.data ?? null;
			plexStatus = plexRes.data ?? null;
			jellyfinStatus = jellyfinRes?.data ?? null;
			adminServers = Array.isArray(srvRes?.data?.servers) ? srvRes.data.servers : [];
			if (guardrailsRes.data) {
				guardrails = guardrailsRes.data.rules;
			} else if (guardrailsRes.error) {
				guardrailError = new MiruApiError(guardrailsRes.response.status, guardrailsRes.error).detail;
			}
			if (auditRes.data) {
				auditEntries = auditRes.data.items;
				auditTotalCount = auditRes.data.totalCount;
				loadedAuditSourceFilter = requestedAuditSource;
			}
			hasLoaded = true;
			cacheAdminSnapshot();
		} catch (e) {
			if (!isLatest()) return;
			error = e instanceof MiruApiError ? e.detail : 'Failed to load admin console';
		} finally {
			if (isLatest()) {
				loading = false;
			}
		}
	}

	async function loadAudit(
		sourceFilter: 'ALL' | TerminationAuditSource = auditSourceFilter,
		offset: number = 0
	) {
		const isLatest = startAuditRequest();
		auditSourceFilter = sourceFilter;
		auditOffset = offset;
		auditLoading = true;
		guardrailError = null;
		try {
			const data = unwrap(
				await api.GET('/api/v1/admin/guardrails/audit', {
					params: {
						query: {
							source: sourceFilter === 'ALL' ? undefined : sourceFilter,
							limit: AUDIT_PAGE_SIZE,
							offset
						}
					}
				})
			);
			if (!isLatest()) return;
			auditEntries = data.items;
			auditTotalCount = data.totalCount;
			loadedAuditSourceFilter = sourceFilter;
		} catch (e) {
			if (!isLatest()) return;
			guardrailError = e instanceof MiruApiError ? e.detail : 'Failed to load termination audit log';
		} finally {
			if (isLatest()) {
				auditLoading = false;
			}
		}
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
		editRuleTarget = rule;
		editRuleMode = rule.mode;
		editRuleThreshold =
			rule.threshold ?? (rule.ruleType === 'PAUSED_TIMEOUT' ? 30 : rule.ruleType === 'CONCURRENT_STREAMS' ? 2 : 0);
		editRuleMessage = rule.message;
		editRuleError = null;
		editRuleOpen = true;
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
			guardrails = guardrails.map((r) => (r.ruleType === updated.ruleType ? updated : r));
			editRuleOpen = false;
		} catch (err) {
			editRuleError = err instanceof MiruApiError ? err.detail : 'Failed to update guardrail rule';
		} finally {
			editRuleSubmitting = false;
		}
	}

	onMount(() => {
		void loadAll();
		void api
			.GET('/api/v1/admin/system/update')
			.then((res) => {
				if (res.data) {
					systemUpdate = res.data;
					if (hasLoaded) cacheAdminSnapshot();
				}
			})
			.catch(() => {});
		const syncSection = () => {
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

	async function startPlexOAuthWizard() {
		stopOAuthTimers();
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
		if (!selectedMachineId || !selectedConnectionUri.trim()) return;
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
			await Promise.all([serversStore.refresh(true), loadAll()]);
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

	function openJellyfinWizard() {
		stopJellyfinTimers();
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
				await Promise.all([serversStore.refresh(true), streamsStore.refresh(), loadAll()]);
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
			await Promise.all([serversStore.refresh(true), streamsStore.refresh(), loadAll()]);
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
			await Promise.all([serversStore.refresh(true), streamsStore.refresh(), loadAll()]);
		} catch (err) {
			removeError = err instanceof MiruApiError ? err.detail : 'Failed to remove server';
		} finally {
			removeSubmitting = false;
		}
	}

	async function handleCreateAccount(e: SubmitEvent) {
		e.preventDefault();
		error = null;
		createAccountError = null;
		const passwordError = validatePassword(newPassword);
		if (passwordError) {
			createAccountError = passwordError;
			return;
		}
		accountSubmitting = true;
		try {
			unwrap(
				await api.POST('/api/v1/admin/accounts', {
					body: {
						username: newUsername.trim(),
						password: newPassword,
						email: newEmail.trim() || null,
						displayName: newDisplayName.trim() || null,
						role: newRole
					}
				})
			);
			createAccountOpen = false;
			newUsername = '';
			newDisplayName = '';
			newEmail = '';
			newPassword = '';
			newRole = 'USER';
			await loadAll();
		} catch (err) {
			createAccountError = err instanceof MiruApiError ? err.detail : 'Failed to create account';
		} finally {
			accountSubmitting = false;
		}
	}

	async function handleDeleteAccount(account: AccountResponse): Promise<string | null> {
		error = null;
		accountNotice = null;
		try {
			const res = await api.DELETE('/api/v1/admin/accounts/{id}', {
				params: { path: { id: account.id } }
			});
			if (res.error) throw new MiruApiError(res.response.status, res.error);
		} catch (err) {
			return err instanceof MiruApiError ? err.detail : 'Failed to delete account';
		}
		accountNotice = `Deleted account '${account.username}'.`;
		await loadAll();
		return null;
	}

	const activeAdminCount = $derived(accounts.filter((a) => a.role === 'ADMIN' && !a.disabled).length);

	function isSelfAccount(acc: AccountResponse | null): boolean {
		return acc !== null && acc.id === authStore.principal?.accountId;
	}

	function isLastActiveAdmin(acc: AccountResponse | null): boolean {
		return acc !== null && acc.role === 'ADMIN' && !acc.disabled && activeAdminCount <= 1;
	}

	function disableToggleGuardReason(acc: AccountResponse): string | null {
		if (isSelfAccount(acc)) return 'Cannot disable your own account';
		if (!acc.disabled && isLastActiveAdmin(acc)) return 'Cannot disable the last active admin account';
		return null;
	}

	function roleChangeGuardReason(acc: AccountResponse | null): string | null {
		if (!acc) return null;
		if (isSelfAccount(acc)) return 'Cannot demote your own account';
		if (isLastActiveAdmin(acc)) return 'Cannot demote the last active admin account';
		return null;
	}

	async function handleToggleDisabled(acc: AccountResponse) {
		error = null;
		accountNotice = null;
		accountActionBusyId = acc.id;
		const nextDisabled = !acc.disabled;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/accounts/{id}', {
					params: { path: { id: acc.id } },
					body: { disabled: nextDisabled }
				})
			);
			accounts = accounts.map((a) => (a.id === updated.id ? updated : a));
			accountNotice = nextDisabled
				? `Disabled account '${updated.username}' and revoked active sessions.`
				: `Enabled account '${updated.username}'.`;
		} catch (err) {
			error = err instanceof MiruApiError ? err.detail : 'Failed to update account status';
		} finally {
			accountActionBusyId = null;
		}
	}

	function roleChoice(acc: AccountResponse): MiruRole | 'AUTO' {
		return acc.authProvider === 'OIDC' && acc.roleMode === 'AUTO' ? 'AUTO' : acc.role;
	}

	const manageLinkedMediaUsers = $derived.by(() => {
		const target = manageTarget;
		if (!target) return [];
		return mediaUsers.filter((mu) => target.linkedMediaUserIds.includes(mu.id));
	});

	function openManageAccount(acc: AccountResponse) {
		manageTarget = acc;
		manageRole = roleChoice(acc);
		manageDisabled = acc.disabled;
		managePassword = '';
		manageDisplayName = acc.displayName ?? '';
		const linked = mediaUsers.filter((mu) => acc.linkedMediaUserIds.includes(mu.id));
		manageImportServerId = linked[0]?.serverId ?? '';
		manageProfileSaved = false;
		manageProfileNotice = null;
		manageError = null;
		manageOpen = true;
	}

	async function syncSelfPrincipalIfNeeded(accountId: string) {
		if (accountId === authStore.principal?.accountId) {
			await authStore.refreshPrincipal();
		}
	}

	/** [profileNotice] marks a profile action that saved on its own while the Manage sheet stays open. */
	function applyUpdatedManagedAccount(updated: AccountResponse, notice: string, profileNotice?: string) {
		accounts = accounts.map((a) => (a.id === updated.id ? updated : a));
		if (manageTarget?.id === updated.id) {
			manageTarget = updated;
			manageDisplayName = updated.displayName ?? '';
			if (profileNotice) {
				manageProfileSaved = true;
				manageProfileNotice = profileNotice;
			}
		}
		accountNotice = notice;
	}

	async function handleSaveManagedAccount(e: SubmitEvent) {
		e.preventDefault();
		if (!manageTarget || manageSubmitting) return;
		manageError = null;
		accountNotice = null;
		error = null;

		const body: UpdateAccountRequest = {};
		if (manageRole !== roleChoice(manageTarget)) {
			if (manageRole === 'AUTO') body.roleMode = 'AUTO';
			else body.role = manageRole;
		}
		if (manageDisabled !== manageTarget.disabled) {
			body.disabled = manageDisabled;
		}
		const trimmedDisplayName = manageDisplayName.trim();
		const existingDisplayName = manageTarget.displayName ?? '';
		if (trimmedDisplayName !== existingDisplayName) {
			if (trimmedDisplayName.length > 0) {
				body.displayName = trimmedDisplayName;
			} else if (existingDisplayName.length > 0) {
				body.clearDisplayName = true;
			}
		}
		if (managePassword.length > 0) {
			const pwdError = validatePassword(managePassword);
			if (pwdError) {
				manageError = pwdError;
				return;
			}
			body.password = managePassword;
		}

		if (Object.keys(body).length === 0) {
			if (manageProfileSaved) {
				manageOpen = false;
				return;
			}
			manageError = 'Make at least one change or enter a new password before saving.';
			return;
		}

		manageSubmitting = true;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/accounts/{id}', {
					params: { path: { id: manageTarget.id } },
					body
				})
			);
			applyUpdatedManagedAccount(updated, `Updated account '${updated.username}'.`);
			await syncSelfPrincipalIfNeeded(updated.id);
			manageOpen = false;
			managePassword = '';
		} catch (err) {
			manageError = err instanceof MiruApiError ? err.detail : 'Failed to update account';
		} finally {
			manageSubmitting = false;
		}
	}

	async function handleManagedAvatarFileSelected(e: Event) {
		const target = manageTarget;
		const input = e.currentTarget as HTMLInputElement;
		const file = input.files?.[0];
		if (!target || !file) return;
		manageError = null;
		accountNotice = null;
		const validationMsg = validateAvatarFile(file);
		if (validationMsg) {
			manageError = validationMsg;
			input.value = '';
			return;
		}
		manageAvatarBusy = true;
		try {
			const updated = await uploadBinaryAvatar<AccountResponse>(
				`/api/v1/admin/accounts/${encodeURIComponent(target.id)}/avatar`,
				file
			);
			applyUpdatedManagedAccount(updated, `Updated avatar for '${updated.username}'.`, 'Avatar uploaded and saved.');
			await syncSelfPrincipalIfNeeded(updated.id);
		} catch (err) {
			manageError = err instanceof MiruApiError ? err.detail : 'Failed to upload avatar';
		} finally {
			manageAvatarBusy = false;
			input.value = '';
		}
	}

	async function handleRemoveManagedAvatar() {
		const target = manageTarget;
		if (!target || manageAvatarBusy) return;
		manageError = null;
		accountNotice = null;
		manageAvatarBusy = true;
		try {
			const updated = unwrap(
				await api.DELETE('/api/v1/admin/accounts/{id}/avatar', {
					params: { path: { id: target.id } }
				})
			);
			applyUpdatedManagedAccount(
				updated,
				`Removed custom avatar for '${updated.username}'.`,
				'Custom avatar removed and saved.'
			);
			await syncSelfPrincipalIfNeeded(updated.id);
		} catch (err) {
			manageError = err instanceof MiruApiError ? err.detail : 'Failed to remove avatar';
		} finally {
			manageAvatarBusy = false;
		}
	}

	// Names are not imported: without one of its own, an account goes by its media users' names, which follow renames
	async function handleImportManagedAvatar() {
		const target = manageTarget;
		if (!target || !manageImportServerId || manageAvatarBusy || manageSubmitting) return;
		manageError = null;
		accountNotice = null;
		const body: UpdateAccountRequest = { importAvatarFromServerId: manageImportServerId };
		manageAvatarBusy = true;
		try {
			const updated = unwrap(
				await api.PATCH('/api/v1/admin/accounts/{id}', {
					params: { path: { id: target.id } },
					body
				})
			);
			const server = manageLinkedMediaUsers.find((mu) => mu.serverId === manageImportServerId);
			const from = server?.serverName || manageImportServerId;
			applyUpdatedManagedAccount(
				updated,
				`Imported the avatar from the server for '${updated.username}'.`,
				`Avatar imported from ${from} and saved.`
			);
			await syncSelfPrincipalIfNeeded(updated.id);
		} catch (err) {
			manageError = err instanceof MiruApiError ? err.detail : 'Failed to import the avatar from the server';
		} finally {
			manageAvatarBusy = false;
		}
	}

	function openLinkSheet(account: AccountResponse) {
		linkTarget = account;
		selectedMediaUserIds = [...account.linkedMediaUserIds];
		linkError = null;
		linkOpen = true;
	}

	/** An account is linked to at most one media user on each server, so picking one replaces the other */
	function toggleMediaUser(id: string) {
		if (selectedMediaUserIds.includes(id)) {
			selectedMediaUserIds = selectedMediaUserIds.filter((x) => x !== id);
			return;
		}
		const serverId = mediaUsers.find((mu) => mu.id === id)?.serverId;
		const onOtherServers = selectedMediaUserIds.filter(
			(x) => serverId === undefined || mediaUsers.find((mu) => mu.id === x)?.serverId !== serverId
		);
		selectedMediaUserIds = [...onOtherServers, id];
	}

	/** Media users picked together on one server, which saving would refuse; only links made before this rule */
	const conflictingLinkUsers = $derived.by(() => {
		const byServer = new Map<string, UserSummaryDto[]>();
		for (const id of selectedMediaUserIds) {
			const mu = mediaUsers.find((m) => m.id === id);
			if (!mu) continue;
			byServer.set(mu.serverId, [...(byServer.get(mu.serverId) ?? []), mu]);
		}
		return [...byServer.values()].filter((users) => users.length > 1);
	});

	async function handleSaveLinks() {
		if (!linkTarget) return;
		linkSubmitting = true;
		linkError = null;
		try {
			unwrap(
				await api.PUT('/api/v1/admin/accounts/{id}/media-users', {
					params: { path: { id: linkTarget.id } },
					body: { linkedMediaUserIds: selectedMediaUserIds }
				})
			);
			linkOpen = false;
			await loadAll();
		} catch (err) {
			linkError = err instanceof MiruApiError ? err.detail : 'Failed to update linked media users';
		} finally {
			linkSubmitting = false;
		}
	}

	async function handleUseEmailLinking() {
		if (!linkTarget) return;
		linkSubmitting = true;
		linkError = null;
		try {
			unwrap(
				await api.PUT('/api/v1/admin/accounts/{id}/media-user-link-mode', {
					params: { path: { id: linkTarget.id } },
					body: { mode: 'AUTO' }
				})
			);
			linkOpen = false;
			await loadAll();
		} catch (err) {
			linkError = err instanceof MiruApiError ? err.detail : 'Failed to switch to email linking';
		} finally {
			linkSubmitting = false;
		}
	}

	async function handleCreateKey(e: SubmitEvent) {
		e.preventDefault();
		createKeyError = null;
		error = null;
		const expiresAtMs = resolveApiKeyExpiresAtMs(newKeyExpiryPreset, newKeyCustomDate);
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

	const activeProviderLabel = $derived.by(() => {
		if (authStore.authMode === 'none') return 'None';
		if (authStore.localEnabled && authStore.oidcEnabled) return 'Local + OIDC';
		if (authStore.oidcEnabled) return 'OIDC';
		return 'Local';
	});

	const hasMultipleServers = $derived(
		serversStore.hasMultipleServers ||
			adminServers.filter((s) => s.configured).length > 1 ||
			new Set(mediaUsers.map((u) => u.serverId).filter(Boolean)).size > 1
	);

	function mediaUserName(id: string): string {
		const found = mediaUsers.find((u) => u.id === id);
		if (!found) return id;
		const base = found.displayName || found.username;
		if (!hasMultipleServers) return base;
		const srv = found.serverName || found.serverType?.toUpperCase() || '';
		return srv ? `${base} (${srv})` : base;
	}
</script>

<svelte:head>
	<title>Admin & Access Control · Miru</title>
</svelte:head>

<div class="flex flex-col gap-5">
	<PageHeader
		title="Admin & Access Control"
		subtitle="Manage media servers, accounts, API keys, guardrails, webhooks, and Tautulli imports"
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

	{#if activeSection !== 'webhooks'}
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
										<Button variant={srv.configured ? 'outline' : 'secondary'} size="sm" onclick={startPlexOAuthWizard}>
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
											onclick={openJellyfinWizard}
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
									<Button variant={plexStatus.configured ? 'outline' : 'secondary'} size="sm" onclick={startPlexOAuthWizard}>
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
											onclick={openJellyfinWizard}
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
		{:else if activeSection === 'accounts'}
			<!-- Accounts & Linked Media Users -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
				<div class="flex flex-wrap items-center justify-between gap-3 border-b border-border px-4 py-3.5">
					<div class="flex flex-wrap items-center gap-2">
						<Users class="h-4 w-4 shrink-0 text-fg-secondary" />
						<h2 class="font-heading text-sm font-semibold text-fg-primary">
							Accounts &amp; Linked Media Users
						</h2>
						<Tag tone="neutral">Auth: {activeProviderLabel}</Tag>
					</div>
					{#if authStore.localEnabled}
						<Button variant="primary" size="sm" onclick={() => (createAccountOpen = true)}>
							<Plus class="h-3.5 w-3.5" />
							Create Account
						</Button>
					{/if}
				</div>

				{#if accountNotice}
					<p role="status" class="border-b border-border bg-success-soft px-4 py-2.5 text-xs text-success">
						{accountNotice}
					</p>
				{/if}

				{#if loading && !hasLoaded}
					<p class="px-4 py-6 text-center text-xs text-fg-muted">Loading accounts…</p>
				{:else if accounts.length === 0}
					<div class="p-4">
						<EmptyState compact title="No accounts yet" />
					</div>
				{:else}
					<div class="divide-y divide-border">
						{#each accounts as acc (acc.id)}
							{@const disableReason = disableToggleGuardReason(acc)}
							<div class="flex flex-col gap-3 px-4 py-3.5 md:flex-row md:items-center md:justify-between">
								<div class="flex min-w-0 items-center gap-3">
									<ProxiedImage
										src={acc.avatarUrl}
										alt={acc.displayName || acc.username}
										fallbackLabel={acc.displayName || acc.username}
										variant="avatar"
										class="h-9 w-9 shrink-0 text-xs"
									/>
									<div class="min-w-0">
										<p class="truncate font-heading text-sm font-semibold text-fg-primary">
											{acc.displayName || acc.username}
										</p>
										<p class="text-xs text-fg-muted text-pretty">
											{#if acc.displayName && acc.displayName !== acc.username}
												@{acc.username} ·
											{/if}
											{acc.email || 'No email'} · Created <Timestamp at={acc.createdAtMs} />
										</p>
									</div>
								</div>

								<div class="flex flex-wrap items-center justify-between gap-3 md:justify-end">
									<div class="flex flex-wrap items-center gap-1.5">
										{#if acc.disabled}
											<StatusBadge tone="danger">Disabled</StatusBadge>
										{/if}
										{#if acc.role === 'ADMIN'}
											<Tag tone="primary">Admin</Tag>
										{:else if acc.linkedMediaUserIds.length === 0}
											<Tag tone="neutral">No linked media users</Tag>
										{:else}
											{#each acc.linkedMediaUserIds as mId}
												<Tag tone="neutral">{mediaUserName(mId)}</Tag>
											{/each}
										{/if}
									</div>

									<div class="flex shrink-0 items-center gap-1.5">
										<Button variant="outline" size="sm" onclick={() => openManageAccount(acc)}>
											<SlidersHorizontal class="h-3.5 w-3.5" />
											Manage
										</Button>
										<ActionMenu
											label={`More actions for ${acc.username}`}
											items={accountOverflowItems(acc, disableReason)}
											bind:triggerRef={accountMenuTriggerRefs[acc.id]}
										/>
									</div>
								</div>
							</div>
						{/each}
					</div>
				{/if}
			</section>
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
					<div class="flex flex-wrap items-center justify-between gap-3 border-b border-border bg-success-soft px-4 py-3.5">
						<div class="min-w-0 flex-1">
							<p class="font-heading text-xs font-semibold text-success">
								New API Key Created — Copy now, it will not be shown again
							</p>
							<p class="mt-1 break-all font-mono text-xs font-semibold text-fg-primary">
								{createdRawKey}
							</p>
						</div>
						<div class="flex shrink-0 items-center gap-1.5">
							<Button variant="outline" size="sm" onclick={copyKey}>
								{#if copied}
									<Check class="h-3.5 w-3.5" /> Copied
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

				{#if guardrailError}
					<div role="alert" class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger">
						{guardrailError}
					</div>
				{/if}

				{#if guardrails.length > 0}
					<div class="divide-y divide-border">
						{#each guardrails as rule (rule.ruleType)}
							<div class="flex flex-col gap-3 px-4 py-3.5 sm:flex-row sm:items-center sm:justify-between">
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
									<Button variant="outline" size="sm" onclick={() => openEditGuardrail(rule)}>
										<SlidersHorizontal class="h-3.5 w-3.5" />
										Configure
									</Button>
								</div>
							</div>
						{/each}
					</div>
				{:else if loading}
					<p class="px-4 py-6 text-center text-xs text-fg-muted">Loading guardrail rules…</p>
				{/if}
			</section>

			<!-- Termination & Guardrail Audit Log -->
			<section class="overflow-hidden rounded-xl border border-border bg-surface shadow-xs dark:shadow-none">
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
							onclick={() => void loadAudit(auditSourceFilter, auditOffset)}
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
					<div class={cn('divide-y divide-border transition-opacity duration-150', auditLoading && 'opacity-65')}>
						{#each auditEntries as entry (entry.id)}
							<div class="flex flex-col gap-1.5 px-4 py-3 text-xs">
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
									disabled={!canPrevAuditPage || auditLoading}
									onclick={() => void loadAudit(auditSourceFilter, Math.max(0, auditOffset - AUDIT_PAGE_SIZE))}
								>
									Previous
								</Button>
								<Button
									variant="outline"
									size="sm"
									disabled={!canNextAuditPage || auditLoading}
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
</div>

<!-- Plex PIN OAuth Wizard Sheet -->
<Sheet
	bind:open={plexWizardOpen}
	onOpenChange={handleWizardOpenChange}
	title="Connect Plex Media Server"
	description="Sign in with Plex PIN OAuth to auto-retrieve credentials and discover servers"
>
	<div class="flex flex-col gap-4">
		{#if wizardError}
			<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
				{wizardError}
			</div>
		{/if}

		{#if wizardStep === 'starting' || wizardStep === 'discovering' || wizardStep === 'saving'}
			<div class="flex flex-col items-center justify-center gap-3 py-8 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary" />
				<p class="font-heading text-sm font-semibold text-fg-primary">
					{#if wizardStep === 'starting'}
						Creating Plex OAuth PIN…
					{:else if wizardStep === 'discovering'}
						Discovering Plex servers…
					{:else}
						Saving encrypted credentials & reloading…
					{/if}
				</p>
			</div>
		{:else if wizardStep === 'waiting'}
			<div class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
				<div class="flex items-center justify-between gap-2">
					<span class="inline-flex items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
						<Loader2 class="h-3.5 w-3.5 animate-spin text-cyan-hi" />
						Waiting for Plex authorization…
					</span>
					<Tag tone="cyan" mono>{remainingCountdown}</Tag>
				</div>
				<p class="text-xs text-fg-secondary">
					Open the Plex sign-in page below to authorize Miru with your Plex account, or copy the link to sign in on another device:
				</p>
				<div class="flex flex-col gap-2">
					<a
						href={oauthAuthUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={buttonVariants({ variant: 'primary', size: 'md', class: 'w-full' })}
					>
						<ExternalLink class="h-3.5 w-3.5" />
						Open app.plex.tv Sign-In
					</a>
					<Button variant="outline" size="sm" onclick={copyAuthUrl} class="w-full">
						{#if authUrlCopied}
							<Check class="h-3.5 w-3.5 text-success" /> Link Copied
						{:else}
							<Copy class="h-3.5 w-3.5" /> Copy Fallback Sign-In URL
						{/if}
					</Button>
				</div>
				<p class="break-all rounded-lg bg-canvas px-2.5 py-2 font-mono text-xs text-fg-muted">
					{oauthAuthUrl}
				</p>
			</div>
			<Button variant="ghost" size="md" onclick={() => handleWizardOpenChange(false)} class="w-full">
				Cancel
			</Button>
		{:else if wizardStep === 'expired'}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated p-5 text-center">
				<AlertTriangle class="h-6 w-6 text-warning" />
				<div>
					<p class="font-heading text-sm font-semibold text-fg-primary">Plex Sign-In Expired or Interrupted</p>
					<p class="mt-1 text-xs text-fg-secondary">
						Start a fresh PIN session to authorize Miru with your Plex account.
					</p>
				</div>
				<div class="flex w-full gap-2">
					<Button variant="outline" size="md" onclick={() => handleWizardOpenChange(false)} class="flex-1">
						Close
					</Button>
					<Button variant="primary" size="md" onclick={startPlexOAuthWizard} class="flex-1">
						<RefreshCw class="h-3.5 w-3.5" />
						Retry
					</Button>
				</div>
			</div>
		{:else if wizardStep === 'select'}
			{#if discoveredServers.length === 0}
				<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated p-5 text-center">
					<p class="font-heading text-sm font-semibold text-fg-primary">No Plex Servers Found</p>
					<p class="text-xs text-fg-secondary">
						This Plex account does not have any accessible Plex Media Server resources.
					</p>
					<Button variant="primary" size="md" onclick={startPlexOAuthWizard} class="w-full">
						Try Another Account
					</Button>
				</div>
			{:else}
				<div class="flex flex-col gap-3">
					<div class="flex flex-col gap-2">
						<span class="font-heading text-xs font-semibold text-fg-primary">1. Select Plex Server</span>
						{#each discoveredServers as srv (srv.machineId)}
							{@const active = srv.machineId === selectedMachineId}
							<button
								type="button"
								onclick={() => chooseServer(srv)}
								class={`flex flex-col gap-1 rounded-xl border p-3 text-left transition-colors cursor-pointer ${
									active ? 'border-cyan bg-cyan-soft/70 ring-1 ring-cyan' : 'border-transparent bg-elevated hover:border-border-strong'
								}`}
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
						<div class="flex flex-col gap-2">
							<span class="font-heading text-xs font-semibold text-fg-primary">2. Choose Connection URI</span>
							{#each selectedServer.connections as conn (conn.uri)}
								{@const checked = selectedConnectionUri === conn.uri}
								<label
									class={`flex cursor-pointer items-center justify-between gap-2 rounded-lg border px-3 py-2.5 text-xs ${
										checked ? 'border-cyan bg-cyan-soft/50' : 'border-transparent bg-elevated'
									}`}
								>
									<div class="flex min-w-0 items-center gap-2">
										<input
											type="radio"
											name="plex-connection-uri"
											value={conn.uri}
											checked={checked}
											onchange={() => (selectedConnectionUri = conn.uri)}
											class="accent-cyan"
										/>
										<span class="truncate font-mono text-xs text-fg-primary">{conn.uri}</span>
									</div>
									<div class="flex shrink-0 items-center gap-1">
										<Tag tone={conn.local ? 'cyan' : conn.relay ? 'warning' : 'neutral'}>
											{connectionLabel(conn)}
										</Tag>
										<Tag tone="neutral" mono>{conn.protocol.toUpperCase()}</Tag>
									</div>
								</label>
							{/each}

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
								<span class="text-xs text-fg-muted">
									Browser-reachable URL (e.g. <code class="font-mono">https://plex.example.com</code> or <code class="font-mono">https://app.plex.tv</code>) for &ldquo;Open in Plex&rdquo; links and webhooks. Leave blank to keep any existing external URL.
								</span>
							</label>
						</div>
					{/if}

					<Button
						variant="primary"
						size="lg"
						disabled={!selectedMachineId || !selectedConnectionUri.trim()}
						onclick={handleConfirmServerSelection}
						class="mt-1 w-full"
					>
						Save & Connect Server
					</Button>
				</div>
			{/if}
		{:else if wizardStep === 'done' && selectResult}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft p-5 text-center">
				<CheckCircle2 class="h-7 w-7 text-success" />
				<div>
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{selectResult.serverName} Saved
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">{selectResult.baseUrl}</p>
					<p class="mt-2 text-xs text-fg-secondary">
						{#if selectResult.envOverrideActive}
							Encrypted credentials were saved to the database, but static environment variables remain active.
						{:else if selectResult.hotReloaded}
							Miru hot-reloaded the live Plex pipeline without restarting.
						{:else}
							Credentials saved.
						{/if}
					</p>
				</div>
				<Button variant="primary" size="md" onclick={() => handleWizardOpenChange(false)} class="w-full">
					Done
				</Button>
			</div>
		{/if}
	</div>
</Sheet>

<!-- Jellyfin Quick Connect Wizard Sheet -->
<Sheet
	bind:open={jellyfinWizardOpen}
	onOpenChange={handleJellyfinWizardOpenChange}
	title="Connect Jellyfin Server"
	description="Connect your Jellyfin server with Quick Connect — requires a Jellyfin administrator account"
>
	<div class="flex flex-col gap-4">
		{#if jellyfinWizardError && jellyfinWizardStep !== 'expired' && jellyfinWizardStep !== 'error'}
			<div role="alert" class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger">
				{jellyfinWizardError}
			</div>
		{/if}

		{#if jellyfinWizardStep === 'url'}
			<form onsubmit={startJellyfinQuickConnect} class="flex flex-col gap-3.5">
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Jellyfin Server URL</span>
					<input
						type="url"
						required
						placeholder="http://192.168.1.50:8096"
						bind:value={jellyfinUrlInput}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted">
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
					<span class="text-xs text-fg-muted">
						Optional browser-reachable URL for Docker or Kubernetes setups where Miru connects via an internal address. Used for the Quick Connect link below, &ldquo;Open in Jellyfin&rdquo; links, and webhooks.
					</span>
				</label>
				<div class="flex gap-2">
					<Button type="button" variant="outline" size="md" onclick={() => handleJellyfinWizardOpenChange(false)} class="flex-1">
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="md" class="flex-1">
						<Link2 class="h-3.5 w-3.5" />
						Connect
					</Button>
				</div>
			</form>
		{:else if jellyfinWizardStep === 'starting'}
			<div class="flex flex-col items-center justify-center gap-3 py-8 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary" />
				<p class="font-heading text-sm font-semibold text-fg-primary">
					Connecting to Jellyfin &amp; generating Quick Connect code…
				</p>
			</div>
		{:else if jellyfinWizardStep === 'waiting'}
			<div class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
				<div class="flex items-center justify-between gap-2">
					<div class="min-w-0">
						<p class="truncate font-heading text-xs font-semibold text-fg-primary">
							{jellyfinServerName}
							{#if jellyfinServerVersion}
								<span class="ml-1 font-mono text-xs font-normal text-fg-muted">v{jellyfinServerVersion}</span>
							{/if}
						</p>
						<span class="mt-0.5 inline-flex items-center gap-1.5 text-xs text-fg-secondary">
							<Loader2 class="h-3 w-3 animate-spin text-cyan-hi" />
							Waiting for administrator approval…
						</span>
					</div>
					<Tag tone="cyan" mono>{remainingJellyfinCountdown}</Tag>
				</div>

				<div class="flex flex-col items-center gap-2 rounded-xl bg-surface px-4 py-4 text-center">
					<span class="font-heading text-xs font-semibold text-fg-muted">Quick Connect code</span>
					<p
						data-testid="jellyfin-qc-code"
						class="select-all font-mono text-3xl font-bold tracking-[0.28em] text-cyan-hi"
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

				<p class="text-xs text-fg-secondary">
					Approve the code in Jellyfin while signed in as an administrator. The Quick Connect page usually has the
					code filled in; if not, paste it{jellyfinCodeCopied ? ' from your clipboard' : ''}. You can also open your
					profile → Quick Connect in Jellyfin yourself.
				</p>
			</div>
			<Button variant="ghost" size="md" onclick={() => handleJellyfinWizardOpenChange(false)} class="w-full">
				Cancel
			</Button>
		{:else if jellyfinWizardStep === 'expired'}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated p-5 text-center">
				<AlertTriangle class="h-6 w-6 text-warning" />
				<div>
					<p class="font-heading text-sm font-semibold text-fg-primary">Quick Connect Code Expired</p>
					<p role="alert" class="mt-1 text-xs text-fg-secondary">
						{jellyfinWizardError ?? 'Quick Connect code expired. Start again to generate a new code.'}
					</p>
				</div>
				<div class="flex w-full gap-2">
					<Button variant="outline" size="md" onclick={() => handleJellyfinWizardOpenChange(false)} class="flex-1">
						Close
					</Button>
					<Button variant="primary" size="md" onclick={() => startJellyfinQuickConnect()} class="flex-1">
						<RefreshCw class="h-3.5 w-3.5" />
						Try Again
					</Button>
				</div>
			</div>
		{:else if jellyfinWizardStep === 'error'}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-danger-soft p-5 text-center">
				<AlertTriangle class="h-6 w-6 text-danger" />
				<div>
					<p class="font-heading text-sm font-semibold text-fg-primary">Jellyfin Authorization Failed</p>
					<p role="alert" class="mt-1 text-xs text-danger">
						{jellyfinWizardError ?? 'Failed to connect Jellyfin server.'}
					</p>
				</div>
				<div class="flex w-full gap-2">
					<Button variant="outline" size="md" onclick={() => handleJellyfinWizardOpenChange(false)} class="flex-1">
						Close
					</Button>
					<Button variant="primary" size="md" onclick={() => { jellyfinWizardError = null; jellyfinWizardStep = 'url'; }} class="flex-1">
						<RefreshCw class="h-3.5 w-3.5" />
						Try Again
					</Button>
				</div>
			</div>
		{:else if jellyfinWizardStep === 'done' && jellyfinConnectResult}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft p-5 text-center">
				<CheckCircle2 class="h-7 w-7 text-success" />
				<div>
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{jellyfinConnectResult.serverName ?? jellyfinServerName} Connected
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">
						{jellyfinConnectResult.baseUrl ?? jellyfinUrlInput}
						{#if jellyfinConnectResult.serverVersion ?? jellyfinServerVersion}
							· v{jellyfinConnectResult.serverVersion ?? jellyfinServerVersion}
						{/if}
					</p>
					<p class="mt-2 text-xs text-fg-secondary">
						{#if jellyfinConnectResult.envOverrideActive}
							Encrypted credentials were saved to the database, but static environment variables remain active.
						{:else if jellyfinConnectResult.hotReloaded}
							Miru hot-reloaded the live Jellyfin pipeline without restarting.
						{:else}
							Credentials saved.
						{/if}
					</p>
				</div>
				<Button variant="primary" size="md" onclick={() => handleJellyfinWizardOpenChange(false)} class="w-full">
					Done
				</Button>
			</div>
		{/if}
	</div>
</Sheet>

<!-- Create Account Sheet -->
<Sheet
	bind:open={createAccountOpen}
	onOpenChange={(v) => {
		createAccountOpen = v;
		if (!v) createAccountError = null;
	}}
	title="Create Local Account"
>
	<form onsubmit={handleCreateAccount} class="flex flex-col gap-3.5">
		{#if createAccountError}
			<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
				{createAccountError}
			</div>
		{/if}
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Username</span>
			<input
				type="text"
				required
				bind:value={newUsername}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Display Name (optional)</span>
			<input
				type="text"
				maxlength={100}
				placeholder="Defaults to username"
				bind:value={newDisplayName}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Email (optional)</span>
			<input
				type="email"
				bind:value={newEmail}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
		</label>
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Password</span>
			<input
				type="password"
				required
				minlength={12}
				bind:value={newPassword}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			/>
			<span class="text-xs text-fg-muted">
				At least 12 characters with 1 lowercase, 1 uppercase, and 1 digit
			</span>
		</label>
		<div class="flex flex-col gap-1.5">
			<span class="font-heading text-xs font-semibold text-fg-primary">Role</span>
			<SegmentedControl
				options={ROLE_OPTIONS}
				value={newRole}
				onchange={(role) => (newRole = role)}
				label="New account role"
				fullWidth
			/>
			<span class="text-xs text-fg-muted">
				{newRole === 'ADMIN' ? 'Full administrative access.' : 'Scoped to linked media users.'}
			</span>
		</div>
		<Button type="submit" variant="primary" size="lg" disabled={accountSubmitting} class="mt-2 w-full">
			{accountSubmitting ? 'Creating…' : 'Create Account'}
		</Button>
	</form>
</Sheet>

<!-- Link Media Users Sheet -->
<Sheet
	bind:open={linkOpen}
	onOpenChange={(v) => {
		linkOpen = v;
		if (!v) linkError = null;
	}}
	title={`Link Media Users · ${linkTarget?.username ?? ''}`}
	description="Select which media users this account may view"
>
	<div class="flex flex-col gap-3">
		{#if linkError}
			<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
				{linkError}
			</div>
		{/if}
		{#if linkTarget?.authProvider === 'OIDC' && linkTarget.role !== 'ADMIN'}
			{#if !emailLinkingEnabled}
				<p class="rounded-lg bg-elevated px-3 py-2.5 text-xs text-fg-secondary">
					Automatic email linking is currently disabled, so SSO sign-in never changes these links.
				</p>
			{:else if linkTarget.mediaUserLinkMode === 'AUTO'}
				<p class="rounded-lg bg-elevated px-3 py-2.5 text-xs text-fg-secondary">
					Linked by email: this account is linked to the media users with the same verified email,
					updated when its sign-in email changes and after each hourly user sync.
					{#if linkTarget.emailVerified === false}
						Its identity provider has not marked the email as verified, so it has no email links.
					{:else if linkTarget.emailVerified == null}
						Its email is checked at its next SSO sign-in.
					{/if}
					Saving a selection here switches it to manual linking.
				</p>
			{:else}
				<div class="flex flex-col gap-2 rounded-lg bg-elevated px-3 py-2.5">
					<p class="text-xs text-fg-secondary">
						Linked manually: Miru leaves these links as they are. Switching to email linking relinks
						the account right away if its email was checked at its last SSO sign-in, otherwise at its
						next one.
						{#if linkTarget.emailVerified === false}
							Its identity provider has not marked the email as verified, so switching will clear
							its current links.
						{/if}
					</p>
					<Button
						variant="outline"
						size="sm"
						disabled={linkSubmitting}
						onclick={handleUseEmailLinking}
						class="self-start"
					>
						Link by email instead
					</Button>
				</div>
			{/if}
		{/if}
		{#if mediaUsers.length === 0}
			<p class="text-xs text-fg-muted">No media users synced yet.</p>
		{:else}
			<p class="text-xs text-fg-muted">
				An account can be linked to one user on each media server; picking another user on the same server
				replaces the first.
			</p>
			{#if conflictingLinkUsers.length > 0}
				<div role="alert" class="rounded-xl bg-warning-soft px-3.5 py-2.5 text-xs text-warning">
					This account is linked to more than one user on the same server:
					{conflictingLinkUsers
						.map((users) => users.map((mu) => mu.displayName || mu.username).join(' and '))
						.join('; ')}. Keep one of them on each server to save.
				</div>
			{/if}
			<div class="flex flex-col gap-2">
				{#each mediaUsers as mu (mu.id)}
					{@const checked = selectedMediaUserIds.includes(mu.id)}
					<label class="flex cursor-pointer items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2.5 text-xs">
						<span class="flex min-w-0 flex-wrap items-center gap-1.5 font-heading font-semibold text-fg-primary">
							<span class="truncate">{mu.displayName || mu.username}</span>
							<span class="font-mono font-normal text-fg-muted">(#{mu.externalUserId})</span>
							{#if mu.serverType || mu.serverName || hasMultipleServers}
								<ServerBadge
									serverId={mu.serverId}
									serverType={mu.serverType}
									serverName={mu.serverName}
								/>
							{/if}
						</span>
						<input
							type="checkbox"
							{checked}
							onchange={() => toggleMediaUser(mu.id)}
							class="h-4 w-4 shrink-0 accent-cyan"
						/>
					</label>
				{/each}
			</div>
		{/if}
		<Button
			variant="primary"
			size="lg"
			disabled={linkSubmitting || conflictingLinkUsers.length > 0}
			onclick={handleSaveLinks}
			class="mt-2 w-full"
		>
			{linkSubmitting ? 'Saving…' : 'Save Linked Users'}
		</Button>
	</div>
</Sheet>

<!-- Create API Key Sheet -->
<Sheet
	bind:open={createKeyOpen}
	onOpenChange={(v) => {
		createKeyOpen = v;
		if (!v) createKeyError = null;
	}}
	title="Create API Key"
>
	<form onsubmit={handleCreateKey} class="flex flex-col gap-3.5">
		{#if createKeyError}
			<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
				{createKeyError}
			</div>
		{/if}
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Key Name</span>
			<input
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
		</div>
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Expiration</span>
			<select
				bind:value={newKeyExpiryPreset}
				class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
			>
				{#each API_KEY_EXPIRY_PRESETS as preset}
					<option value={preset.value}>{preset.label}</option>
				{/each}
			</select>
		</label>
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
		<Button type="submit" variant="primary" size="lg" disabled={keySubmitting} class="mt-2 w-full">
			{keySubmitting ? 'Generating…' : 'Generate API Key'}
		</Button>
	</form>
</Sheet>

<!-- Configure Guardrail Rule Sheet -->
<Sheet
	bind:open={editRuleOpen}
	onOpenChange={(v) => {
		editRuleOpen = v;
		if (!v) editRuleError = null;
	}}
	title={editRuleTarget ? `Configure ${guardrailTitle(editRuleTarget.ruleType)}` : 'Configure Guardrail'}
	description="Adjust enforcement mode, threshold, and message displayed to viewers"
>
	{#if editRuleTarget}
		<form onsubmit={handleSaveGuardrail} class="flex flex-col gap-3.5">
			{#if editRuleError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
					{editRuleError}
				</div>
			{/if}

			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Rule Mode</span>
				<SegmentedControl
					options={GUARDRAIL_MODE_OPTIONS}
					value={editRuleMode}
					onchange={(mode) => (editRuleMode = mode)}
					label="Guardrail rule mode"
					fullWidth
				/>
				<span class="text-xs text-fg-muted">{guardrailModeDescription(editRuleMode)}</span>
			</div>

			{#if editRuleTarget.ruleType === 'PAUSED_TIMEOUT'}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Paused Threshold (minutes)
					</span>
					<input
						type="number"
						min={1}
						max={1440}
						required
						bind:value={editRuleThreshold}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted">
						Continuous paused minutes before triggering (1–1440; resets when resumed).
					</span>
				</label>
			{:else if editRuleTarget.ruleType === 'CONCURRENT_STREAMS'}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Max Concurrent Streams Per User
					</span>
					<input
						type="number"
						min={1}
						max={50}
						required
						bind:value={editRuleThreshold}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted">
						Oldest active streams are kept; newest excess streams are targeted (1–50).
					</span>
				</label>
			{/if}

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
						class="inline-flex min-h-6 cursor-pointer items-center font-heading text-xs font-medium text-cyan-hi hover:underline"
					>
						Reset to default
					</button>
				</div>
				<textarea
					id="guardrail-message-input"
					rows={3}
					maxlength={500}
					bind:value={editRuleMessage}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				></textarea>
				<span class="text-xs text-fg-muted">
					Shown to the viewer on termination ({editRuleMessage.length}/500).
				</span>
			</div>

			<Button type="submit" variant="primary" size="lg" disabled={editRuleSubmitting} class="mt-2 w-full">
				{editRuleSubmitting ? 'Saving…' : 'Save Guardrail Rule'}
			</Button>
		</form>
	{/if}
</Sheet>

<!-- Manage Account Sheet -->
<Sheet
	bind:open={manageOpen}
	onOpenChange={(v) => {
		manageOpen = v;
		if (!v) {
			manageError = null;
			managePassword = '';
		}
	}}
	title={`Manage Account · ${manageTarget?.username ?? ''}`}
	description="Update account role, active status, or reset a local password"
>
	{#if manageTarget}
		{@const roleGuard = roleChangeGuardReason(manageTarget)}
		{@const disableGuard = disableToggleGuardReason(manageTarget)}
		<form onsubmit={handleSaveManagedAccount} class="flex flex-col gap-3.5">
			{#if manageError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
					{manageError}
				</div>
			{/if}

			<div class="flex flex-wrap items-center gap-1.5 border-b border-border pb-3">
				<Tag tone={manageTarget.authProvider === 'OIDC' ? 'cyan' : 'neutral'}>
					{manageTarget.authProvider}
				</Tag>
				<Tag tone="neutral">{manageTarget.role}</Tag>
				{#if manageTarget.role === 'ADMIN'}
					<Tag tone="neutral">All Media Users</Tag>
				{:else if manageTarget.authProvider === 'OIDC'}
					<Tag tone="neutral">
						{manageTarget.mediaUserLinkMode === 'MANUAL'
							? 'Linked manually'
							: emailLinkingEnabled
								? 'Linked by email'
								: 'Email linking off'}
					</Tag>
				{:else if manageTarget.linkedMediaUserIds.length === 0}
					<Tag tone="neutral">No linked media users</Tag>
				{:else}
					<Tag tone="neutral">
						{manageTarget.linkedMediaUserIds.length} linked media {manageTarget.linkedMediaUserIds.length === 1 ? 'user' : 'users'}
					</Tag>
				{/if}
				{#if manageTarget.authProvider === 'OIDC'}
					<Tag tone="neutral">
						{manageTarget.roleMode === 'MANUAL' ? 'Role set manually' : 'Role from SSO groups'}
					</Tag>
				{/if}
			</div>

			<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5">
				<span class="font-heading text-xs font-semibold text-fg-secondary">
					Profile
				</span>
				{#if manageProfileNotice}
					<p role="status" class="rounded-lg bg-success-soft px-3 py-2 text-xs text-success">
						{manageProfileNotice}
					</p>
				{/if}
				<div class="flex flex-col gap-1">
					<label for="manage-account-display-name" class="font-heading text-xs font-semibold text-fg-primary">
						Display Name
					</label>
					<div class="flex items-center gap-2">
						<input
							id="manage-account-display-name"
							type="text"
							maxlength={100}
							placeholder={manageTarget.username}
							bind:value={manageDisplayName}
							class="min-w-0 flex-1 rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
						{#if manageDisplayName.trim().length > 0}
							<Button
								type="button"
								variant="ghost"
								size="sm"
								onclick={() => (manageDisplayName = '')}
							>
								Clear
							</Button>
						{/if}
					</div>
					<p class="text-xs text-fg-muted">
						The name Miru shows for this person everywhere. Leave it empty to use their names on the media servers.
					</p>
				</div>

				<div class="flex flex-col gap-2 border-t border-border pt-2.5">
					<span class="font-heading text-xs font-semibold text-fg-primary">Avatar</span>
					<div class="flex flex-wrap items-center gap-3">
						<ProxiedImage
							src={manageTarget.avatarUrl}
							alt={manageTarget.displayName || manageTarget.username}
							fallbackLabel={manageTarget.displayName || manageTarget.username}
							variant="avatar"
							class="h-10 w-10 text-sm"
						/>
						<input
							bind:this={manageAvatarInputEl}
							type="file"
							accept="image/png,image/jpeg,image/webp"
							aria-label="Upload Account Avatar"
							onchange={handleManagedAvatarFileSelected}
							class="sr-only"
						/>
						<div class="flex flex-wrap items-center gap-2">
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={manageAvatarBusy}
								onclick={() => manageAvatarInputEl?.click()}
							>
								<Upload class="h-3.5 w-3.5" />
								Upload Avatar
							</Button>
							{#if manageTarget.hasCustomAvatar}
								<Button
									type="button"
									variant="ghost"
									size="sm"
									disabled={manageAvatarBusy}
									onclick={() => void handleRemoveManagedAvatar()}
								>
									<Trash2 class="h-3.5 w-3.5" />
									Remove Avatar
								</Button>
							{/if}
						</div>
					</div>
					<p class="text-xs text-fg-muted">
						PNG, JPEG, or WebP up to 512 KiB.
					</p>
				</div>

				{#if manageLinkedMediaUsers.length > 0}
					<div class="flex flex-col gap-2 border-t border-border pt-2.5">
						<label for="manage-account-import-server" class="font-heading text-xs font-semibold text-fg-primary">
							Import avatar from server
						</label>
						<select
							id="manage-account-import-server"
							value={manageImportServerId}
							onchange={(e) => {
								manageImportServerId = e.currentTarget.value;
							}}
							disabled={manageAvatarBusy}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						>
							{#each manageLinkedMediaUsers as mu (mu.id)}
								<option value={mu.serverId}>
									{mu.serverName || mu.serverId} ({mu.displayName || mu.username})
								</option>
							{/each}
						</select>
						<div class="flex flex-wrap items-center gap-2">
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={manageAvatarBusy || !manageImportServerId}
								onclick={() => void handleImportManagedAvatar()}
							>
								<Download class="h-3.5 w-3.5" />
								Import Avatar
							</Button>
						</div>
					</div>
				{/if}
			</div>

			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Account Role</span>
				<SegmentedControl
					options={manageTarget.authProvider === 'OIDC'
						? [
								{ value: 'AUTO' as const, label: 'SSO groups', disabled: roleGuard !== null },
								{ value: 'USER' as const, label: 'User', disabled: roleGuard !== null },
								{ value: 'ADMIN' as const, label: 'Admin', disabled: roleGuard !== null }
							]
						: [
								{ value: 'USER' as const, label: 'User', disabled: roleGuard !== null },
								{ value: 'ADMIN' as const, label: 'Admin', disabled: roleGuard !== null }
							]}
					value={manageRole}
					onchange={(role) => (manageRole = role)}
					label="Account role"
					fullWidth
				/>
				{#if roleGuard}
					<span class="text-xs text-fg-muted">{roleGuard}.</span>
				{:else if manageTarget.authProvider === 'OIDC'}
					<span class="text-xs text-fg-muted">
						{manageRole === 'AUTO'
							? `Every SSO sign-in sets the role from the groups of the account${manageTarget.roleMode === 'AUTO' ? ` (currently ${manageTarget.role})` : ''}.`
							: 'SSO sign-in leaves this role as it is. It still takes one of the groups Miru accepts.'}
					</span>
				{:else}
					<span class="text-xs text-fg-muted">
						{manageRole === 'ADMIN' ? 'Full administrative access.' : 'Scoped to linked media users.'}
					</span>
				{/if}
			</div>

			<div class="flex items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-3">
				<div class="min-w-0">
					<p id="manage-account-disabled-label" class="text-xs font-semibold text-fg-primary">
						Disable Account
					</p>
					<p class="text-xs text-fg-muted">
						{disableGuard ?? 'Blocks sign-in and revokes all active browser sessions immediately.'}
					</p>
				</div>
				<button
					type="button"
					role="switch"
					aria-checked={manageDisabled}
					aria-labelledby="manage-account-disabled-label"
					disabled={disableGuard !== null && !manageDisabled}
					onclick={() => (manageDisabled = !manageDisabled)}
					class={`relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors disabled:cursor-not-allowed disabled:opacity-50 ${
						manageDisabled ? 'border-danger bg-danger' : 'border-border-strong bg-subtle'
					}`}
				>
					<span
						class={`inline-block h-4 w-4 rounded-full bg-white shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none ${
							manageDisabled ? 'translate-x-5.5' : 'translate-x-1'
						}`}
					></span>
				</button>
			</div>

			{#if manageTarget.authProvider === 'LOCAL'}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Reset Password (optional)</span>
					<input
						type="password"
						autocomplete="new-password"
						placeholder="Leave blank to keep current password"
						bind:value={managePassword}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted">
						At least 12 characters with 1 lowercase, 1 uppercase, and 1 digit. Revokes active sessions.
					</span>
				</label>
			{:else}
				<p class="rounded-lg bg-elevated px-3 py-2.5 text-xs text-fg-secondary">
					Password resets are unavailable for {manageTarget.authProvider} accounts; credentials are managed by the identity provider.
				</p>
			{/if}

			<Button type="submit" variant="primary" size="lg" disabled={manageSubmitting} class="mt-2 w-full">
				{manageSubmitting ? 'Saving…' : 'Save Account Changes'}
			</Button>
		</form>
	{/if}
</Sheet>

<!-- Edit Server External URL Sheet -->
<Sheet
	bind:open={editExternalUrlOpen}
	onOpenChange={(v) => {
		if (editExternalUrlSubmitting) return;
		editExternalUrlOpen = v;
		if (!v) {
			editExternalUrlError = null;
			editExternalUrlTarget = null;
		}
	}}
	title={`Edit External URL · ${editExternalUrlTarget?.name ?? ''}`}
	description="Configure the browser-reachable URL used for media links and webhooks"
>
	{#if editExternalUrlTarget}
		<form onsubmit={handleSaveExternalUrl} class="flex flex-col gap-3.5">
			{#if editExternalUrlError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
					{editExternalUrlError}
				</div>
			{/if}

			{#if editExternalUrlTarget.baseUrl}
				<div class="rounded-xl bg-elevated px-3.5 py-2.5 text-xs">
					<span class="font-heading font-semibold text-fg-secondary">Internal URL</span>
					<p class="mt-0.5 truncate font-mono text-fg-muted">{editExternalUrlTarget.baseUrl}</p>
				</div>
			{/if}

			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					type="url"
					placeholder={editExternalUrlTarget.serverType === 'plex'
						? 'https://plex.example.com'
						: 'https://jellyfin.example.com'}
					bind:value={editExternalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted">
					{#if editExternalUrlTarget.serverType === 'plex'}
						Browser-reachable URL (e.g. <code class="font-mono">https://plex.example.com</code> or <code class="font-mono">https://app.plex.tv</code>). Leave blank to clear.
					{:else}
						Browser-reachable URL (e.g. <code class="font-mono">https://jellyfin.example.com</code>). Leave blank to clear.
					{/if}
				</span>
			</label>

			<div class="flex flex-wrap items-center justify-end gap-2 pt-1">
				<Button
					variant="ghost"
					size="md"
					disabled={editExternalUrlSubmitting}
					onclick={() => (editExternalUrlOpen = false)}
				>
					Cancel
				</Button>
				{#if editExternalUrlTarget.externalUrl}
					<Button
						variant="outline"
						size="md"
						disabled={editExternalUrlSubmitting}
						onclick={() => submitExternalUrlUpdate(null)}
					>
						Clear URL
					</Button>
				{/if}
				<Button type="submit" variant="primary" size="md" disabled={editExternalUrlSubmitting}>
					{editExternalUrlSubmitting ? 'Saving…' : 'Save External URL'}
				</Button>
			</div>
		</form>
	{/if}
</Sheet>

<!-- Disconnect Server Confirmation Sheet -->
<Sheet
	bind:open={disconnectOpen}
	onOpenChange={(v) => {
		if (disconnectSubmitting) return;
		disconnectOpen = v;
		if (!v) disconnectError = null;
	}}
	title={`Disconnect · ${disconnectTarget?.name ?? ''}`}
	description="Stop live monitoring while keeping playback history, users, and libraries"
>
	{#if disconnectTarget}
		<div class="flex flex-col gap-3.5 text-xs text-fg-secondary">
			{#if disconnectError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
					{disconnectError}
				</div>
			{/if}

			<div class="rounded-xl bg-elevated p-3.5 leading-relaxed">
				<p class="font-heading font-semibold text-fg-primary">What happens when you disconnect:</p>
				<ul class="mt-2 list-disc space-y-1 pl-4">
					<li>Miru stops WebSocket updates, polling, library/user sync, and guardrails for this server immediately.</li>
					<li>Any active streams close into playback history if they meet the minimum play duration.</li>
					<li>
						<strong>Playback history, users, and libraries are kept</strong> and remain visible as disconnected. Reconnecting this server later continues its history.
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

			<div class="flex items-center justify-end gap-2 pt-1">
				<Button
					variant="ghost"
					size="md"
					disabled={disconnectSubmitting}
					onclick={() => (disconnectOpen = false)}
				>
					Cancel
				</Button>
				<Button
					variant="destructive"
					size="md"
					disabled={disconnectSubmitting}
					onclick={handleConfirmDisconnect}
				>
					<Unplug class="h-3.5 w-3.5" />
					{disconnectSubmitting ? 'Disconnecting…' : 'Disconnect Server'}
				</Button>
			</div>
		</div>
	{/if}
</Sheet>

<!-- Remove Disconnected Server Confirmation Sheet -->
<Sheet
	bind:open={removeOpen}
	onOpenChange={(v) => {
		if (removeSubmitting) return;
		removeOpen = v;
		if (!v) {
			removeError = null;
			removeConfirmName = '';
		}
	}}
	title={`Remove Server & Data · ${removeTarget?.name ?? ''}`}
	description="Permanently delete this disconnected server and all of its stored history"
>
	{#if removeTarget}
		{@const summary = removeTarget.dataSummary}
		<form onsubmit={handleConfirmRemove} class="flex flex-col gap-3.5 text-xs text-fg-secondary">
			{#if removeError}
				<div role="alert" class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger">
					{removeError}
				</div>
			{/if}

			<div class="rounded-xl bg-danger-soft p-3.5 leading-relaxed">
				<p class="font-heading font-semibold text-danger">This permanently deletes all data for {removeTarget.name}:</p>
				<ul class="mt-2 list-disc space-y-1 pl-4 text-fg-primary">
					<li><strong>{(summary?.plays ?? 0).toLocaleString()}</strong> playback history plays</li>
					<li><strong>{(summary?.users ?? 0).toLocaleString()}</strong> synced media users &amp; account links</li>
					<li><strong>{(summary?.libraries ?? 0).toLocaleString()}</strong> library sections, snapshots, and cached items</li>
				</ul>
			</div>

			<label class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Type <code class="rounded bg-elevated px-1.5 py-0.5 font-mono text-danger">{removeTarget.name}</code> to confirm
				</span>
				<input
					type="text"
					autocomplete="off"
					placeholder={removeTarget.name}
					bind:value={removeConfirmName}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
			</label>

			<div class="flex items-center justify-end gap-2 pt-1">
				<Button
					variant="ghost"
					size="md"
					disabled={removeSubmitting}
					onclick={() => (removeOpen = false)}
				>
					Cancel
				</Button>
				<Button
					type="submit"
					variant="destructive"
					size="md"
					disabled={!canConfirmRemove || removeSubmitting}
				>
					<Trash2 class="h-3.5 w-3.5" />
					{removeSubmitting ? 'Removing…' : 'Remove Server & Data'}
				</Button>
			</div>
		</form>
	{/if}
</Sheet>

<ConfirmDialog
	bind:open={deleteAccountOpen}
	onOpenChange={(next) => {
		deleteAccountOpen = next;
	}}
	id={`delete-account-${deleteAccountTarget?.id ?? 'none'}`}
	title={`Delete account '${deleteAccountTarget?.username ?? ''}'?`}
	description={deleteAccountTarget ? deleteAccountDescription(deleteAccountTarget) : ''}
	confirmLabel="Delete"
	busyLabel="Deleting…"
	onconfirm={() => (deleteAccountTarget ? handleDeleteAccount(deleteAccountTarget) : Promise.resolve(null))}
	returnFocusTo={deleteAccountTriggerEl}
/>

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
