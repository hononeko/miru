<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import QrCode from '@lucide/svelte/icons/qr-code';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServerStatusDto,
		ConnectMediaServerResponse,
		JellyfinQuickConnectPollResponse,
		PlexConnectionOptionDto,
		PlexDiscoveredServerDto,
		PlexSelectServerResponse
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyTextWhenReady } from '$lib/clipboard';
	import { jellyfinQuickConnectTarget, jellyfinQuickConnectUrl } from '$lib/jellyfin';
	import { modalBanner } from '$lib/motion';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn, safeHttpUrl } from '$lib/utils';

	export type ServerProviderType = 'plex' | 'jellyfin' | 'silo';
	export type ServerOnboardingMethod = 'oauth' | 'quick-connect' | 'manual';

	export type AddServerMode =
		| {
				kind: 'add';
				initialProvider?: ServerProviderType;
				initialMethod?: ServerOnboardingMethod;
		  }
		| {
				kind: 'reconnect';
				server: AdminServerStatusDto;
		  };

	type Props = {
		open: boolean;
		mode: AddServerMode;
		existingServers: ReadonlyArray<AdminServerStatusDto>;
		maxServers: number;
		activeCount: number;
		onOpenChange: (open: boolean) => void;
		onConnected: (notice: string) => void | Promise<void>;
	};

	let {
		open = $bindable(false),
		mode,
		existingServers,
		maxServers,
		activeCount,
		onOpenChange,
		onConnected
	}: Props = $props();

	type ActiveFlow = 'choose' | 'plex-oauth' | 'jellyfin-qc' | 'manual';
	type PlexWizardStep = 'starting' | 'waiting' | 'expired' | 'discovering' | 'select' | 'saving' | 'done';
	type JellyfinWizardStep = 'url' | 'starting' | 'waiting' | 'expired' | 'error' | 'done';
	type ManualStep = 'form' | 'submitting' | 'done';

	const PLEX_WIZARD_STEPS: ReadonlyArray<{ step: 1 | 2 | 3; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Authorize', shortLabel: 'Sign In' },
		{ step: 2, label: 'Select Server', shortLabel: 'Server' },
		{ step: 3, label: 'Connected', shortLabel: 'Done' }
	];

	const JELLYFIN_WIZARD_STEPS: ReadonlyArray<{ step: 1 | 2 | 3; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Server URL', shortLabel: 'URL' },
		{ step: 2, label: 'Approve Code', shortLabel: 'Approve' },
		{ step: 3, label: 'Connected', shortLabel: 'Done' }
	];

	let activeFlow = $state<ActiveFlow>('choose');
	let selectedProvider = $state<ServerProviderType>('plex');
	let selectedMethod = $state<ServerOnboardingMethod>('oauth');

	// Plex OAuth state
	let plexStep = $state<PlexWizardStep>('starting');
	let plexError = $state<string | null>(null);
	let oauthPinId = $state<number | null>(null);
	let oauthAuthUrl = $state('');
	let oauthExpiresAtMs = $state(0);
	let authUrlCopied = $state(false);
	let nowTickMs = $state(Date.now());
	let discoveredServers = $state<PlexDiscoveredServerDto[]>([]);
	let selectedMachineId = $state('');
	let selectedConnectionUri = $state('');
	let plexExternalUrlInput = $state('');
	let plexSlugInput = $state('');
	let plexSelectResult = $state<PlexSelectServerResponse | null>(null);
	let plexPollTimerId: ReturnType<typeof setInterval> | null = null;
	let plexCountdownTimerId: ReturnType<typeof setInterval> | null = null;

	// Jellyfin Quick Connect state
	let jellyfinStep = $state<JellyfinWizardStep>('url');
	let jellyfinUrlInput = $state('');
	let jellyfinExternalUrlInput = $state('');
	let jellyfinSlugInput = $state('');
	let jellyfinError = $state<string | null>(null);
	let jellyfinAttemptId = $state<string | null>(null);
	let jellyfinCode = $state('');
	let jellyfinCodeCopied = $state(false);
	let jellyfinServerName = $state('');
	let jellyfinServerVersion = $state<string | null>(null);
	let jellyfinExpiresAtMs = $state(0);
	let jellyfinNowTickMs = $state(Date.now());
	let jellyfinConnectResult = $state<JellyfinQuickConnectPollResponse | null>(null);
	let jellyfinQuickConnectHref = $state<string | null>(null);
	let jellyfinQuickConnectTargetUrl = $state('');
	let jellyfinPollTimerId: ReturnType<typeof setInterval> | null = null;
	let jellyfinCountdownTimerId: ReturnType<typeof setInterval> | null = null;

	// Manual connect state
	let manualStep = $state<ManualStep>('form');
	let manualUrlInput = $state('');
	let manualTokenInput = $state('');
	let manualShowToken = $state(false);
	let manualNameInput = $state('');
	let manualSlugInput = $state('');
	let manualExternalUrlInput = $state('');
	let manualError = $state<string | null>(null);
	let manualResult = $state<ConnectMediaServerResponse | null>(null);

	let wasOpen = false;

	const isReconnecting = $derived(mode.kind === 'reconnect' && mode.server.configured);
	const reconnectServer = $derived(mode.kind === 'reconnect' ? mode.server : null);

	const connectedMachineIds = $derived.by(() => {
		const ids = new Set<string>();
		const targetMachineId = reconnectServer?.machineId ?? null;
		for (const srv of existingServers) {
			if (srv.configured && srv.machineId && srv.machineId !== targetMachineId) {
				ids.add(srv.machineId);
			}
		}
		return ids;
	});

	const existingSlugsExcludingReconnect = $derived.by(() => {
		const slugs = new Set<string>();
		const targetId = reconnectServer?.id ?? null;
		for (const srv of existingServers) {
			if (srv.slug && srv.id !== targetId) {
				slugs.add(srv.slug.trim().toLowerCase());
			}
		}
		return slugs;
	});

	const plexSlugError = $derived(
		validateServerSlug(plexSlugInput, { existingSlugs: existingSlugsExcludingReconnect })
	);
	const jellyfinSlugError = $derived(
		validateServerSlug(jellyfinSlugInput, { existingSlugs: existingSlugsExcludingReconnect })
	);
	const manualSlugError = $derived(
		validateServerSlug(manualSlugInput, { existingSlugs: existingSlugsExcludingReconnect })
	);

	const selectedPlexServer = $derived(
		discoveredServers.find((s) => s.machineId === selectedMachineId) ?? null
	);
	const availableDiscoveredServers = $derived(
		discoveredServers.filter((srv) => !isAlreadyConnectedPlex(srv.machineId))
	);

	const plexWizardStepIndex = $derived<1 | 2 | 3>(
		plexStep === 'done'
			? 3
			: plexStep === 'discovering' || plexStep === 'select' || plexStep === 'saving'
				? 2
				: 1
	);

	const jellyfinWizardStepIndex = $derived<1 | 2 | 3>(
		jellyfinStep === 'done'
			? 3
			: jellyfinStep === 'waiting' || jellyfinStep === 'expired' || jellyfinStep === 'error'
				? 2
				: 1
	);

	const remainingPlexCountdown = $derived.by(() => {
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

	const modalBusy = $derived(
		(activeFlow === 'plex-oauth' && plexStep === 'saving') ||
			(activeFlow === 'jellyfin-qc' && jellyfinStep === 'starting') ||
			(activeFlow === 'manual' && manualStep === 'submitting')
	);

	const modalTitle = $derived.by(() => {
		if (activeFlow === 'choose') return 'Add Media Server';
		if (activeFlow === 'plex-oauth') {
			return isReconnecting ? 'Reconnect Plex Media Server' : 'Connect Plex Media Server';
		}
		if (activeFlow === 'jellyfin-qc') {
			return isReconnecting ? 'Reconnect Jellyfin Server' : 'Connect Jellyfin Server';
		}
		const label = providerLabel(selectedProvider);
		return isReconnecting ? `Reconnect ${label} Manually` : `Connect ${label} Manually`;
	});

	const modalDescription = $derived.by(() => {
		if (activeFlow === 'choose') {
			return `Choose a media server type and connection method (${activeCount} of ${maxServers} active)`;
		}
		if (activeFlow === 'plex-oauth') {
			return 'Sign in with Plex PIN OAuth to auto-retrieve credentials and discover servers';
		}
		if (activeFlow === 'jellyfin-qc') {
			return 'Pair your Jellyfin server with Quick Connect — requires a Jellyfin administrator account';
		}
		if (selectedProvider === 'plex') {
			return 'Connect directly using your Plex server URL and X-Plex-Token';
		}
		if (selectedProvider === 'silo') {
			return 'Connect directly using your Silo server URL and an administrator or monitoring API key';
		}
		return 'Connect directly using your Jellyfin server URL and an administrator API key';
	});

	const activeBannerError = $derived.by(() => {
		if (activeFlow === 'plex-oauth') return plexError;
		if (activeFlow === 'jellyfin-qc') {
			return jellyfinStep !== 'expired' && jellyfinStep !== 'error' ? jellyfinError : null;
		}
		if (activeFlow === 'manual') return manualError;
		return null;
	});

	const modalSubmitHandler = $derived.by<((e: SubmitEvent) => void | Promise<void>) | undefined>(() => {
		if (activeFlow === 'plex-oauth' && plexStep === 'select' && availableDiscoveredServers.length > 0) {
			return (e: SubmitEvent) => {
				e.preventDefault();
				void handleConfirmPlexSelection();
			};
		}
		if (activeFlow === 'jellyfin-qc' && jellyfinStep === 'url') {
			return startJellyfinQuickConnect;
		}
		if (activeFlow === 'manual' && manualStep === 'form') {
			return handleManualConnectSubmit;
		}
		return undefined;
	});

	const modalAutoFocus = $derived.by(() => {
		if (activeFlow === 'jellyfin-qc' && jellyfinStep === 'url') return '#jellyfin-server-url-input';
		if (activeFlow === 'manual' && manualStep === 'form') return '#manual-server-url-input';
		return undefined;
	});

	function providerLabel(provider: string): string {
		const normalized = provider.toLowerCase();
		if (normalized === 'plex') return 'Plex';
		if (normalized === 'silo') return 'Silo';
		return 'Jellyfin';
	}

	function isAlreadyConnectedPlex(machineId: string): boolean {
		return !isReconnecting && connectedMachineIds.has(machineId);
	}

	let plexFlowToken = 0;
	let jellyfinFlowToken = 0;
	let copyResetTimerId: ReturnType<typeof setTimeout> | null = null;

	function clearCopyResetTimer() {
		if (copyResetTimerId !== null) {
			clearTimeout(copyResetTimerId);
			copyResetTimerId = null;
		}
	}

	function scheduleCopyReset(reset: () => void) {
		clearCopyResetTimer();
		copyResetTimerId = setTimeout(() => {
			copyResetTimerId = null;
			reset();
		}, 2500);
	}

	function stopOAuthTimers() {
		if (plexPollTimerId !== null) {
			clearInterval(plexPollTimerId);
			plexPollTimerId = null;
		}
		if (plexCountdownTimerId !== null) {
			clearInterval(plexCountdownTimerId);
			plexCountdownTimerId = null;
		}
	}

	function invalidatePlexFlow() {
		plexFlowToken += 1;
		stopOAuthTimers();
	}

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

	function invalidateJellyfinFlow() {
		jellyfinFlowToken += 1;
		stopJellyfinTimers();
	}

	function stopAllTimers() {
		invalidatePlexFlow();
		invalidateJellyfinFlow();
		clearCopyResetTimer();
	}

	function resetManualState(server?: AdminServerStatusDto | null) {
		manualStep = 'form';
		manualUrlInput = server?.baseUrl ?? '';
		manualTokenInput = '';
		manualShowToken = false;
		manualNameInput = '';
		manualSlugInput = '';
		manualExternalUrlInput = server?.externalUrl ?? '';
		manualError = null;
		manualResult = null;
	}

	function resetJellyfinState(server?: AdminServerStatusDto | null) {
		invalidateJellyfinFlow();
		jellyfinStep = 'url';
		jellyfinUrlInput = server?.baseUrl ?? '';
		jellyfinExternalUrlInput = server?.externalUrl ?? '';
		jellyfinSlugInput = '';
		jellyfinError = null;
		jellyfinAttemptId = null;
		jellyfinCode = '';
		jellyfinCodeCopied = false;
		jellyfinServerName = '';
		jellyfinServerVersion = null;
		jellyfinConnectResult = null;
		jellyfinQuickConnectHref = null;
		jellyfinQuickConnectTargetUrl = '';
	}

	function resetPlexState() {
		invalidatePlexFlow();
		plexStep = 'starting';
		plexError = null;
		oauthPinId = null;
		oauthAuthUrl = '';
		authUrlCopied = false;
		discoveredServers = [];
		selectedMachineId = '';
		selectedConnectionUri = '';
		plexExternalUrlInput = '';
		plexSlugInput = '';
		plexSelectResult = null;
	}

	function initializeForMode(nextMode: AddServerMode) {
		stopAllTimers();
		resetPlexState();
		resetJellyfinState(nextMode.kind === 'reconnect' ? nextMode.server : null);
		resetManualState(nextMode.kind === 'reconnect' ? nextMode.server : null);

		if (nextMode.kind === 'reconnect') {
			const rawType = nextMode.server.serverType.toLowerCase();
			const provider: ServerProviderType =
				rawType === 'jellyfin' ? 'jellyfin' : rawType === 'silo' ? 'silo' : 'plex';
			selectedProvider = provider;
			if (provider === 'plex') {
				selectedMethod = 'oauth';
				activeFlow = 'plex-oauth';
				void startPlexOAuth();
			} else if (provider === 'jellyfin') {
				selectedMethod = 'quick-connect';
				activeFlow = 'jellyfin-qc';
			} else {
				selectedMethod = 'manual';
				activeFlow = 'manual';
			}
			return;
		}

		const initialProvider = nextMode.initialProvider ?? 'plex';
		selectedProvider = initialProvider;
		selectedMethod =
			nextMode.initialMethod ??
			(initialProvider === 'plex' ? 'oauth' : initialProvider === 'jellyfin' ? 'quick-connect' : 'manual');

		if (nextMode.initialMethod === 'oauth') {
			activeFlow = 'plex-oauth';
			void startPlexOAuth();
		} else if (nextMode.initialMethod === 'quick-connect') {
			activeFlow = 'jellyfin-qc';
		} else if (nextMode.initialMethod === 'manual') {
			activeFlow = 'manual';
		} else {
			activeFlow = 'choose';
		}
	}

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			initializeForMode(mode);
		} else if (!open && wasOpen) {
			wasOpen = false;
			stopAllTimers();
			manualTokenInput = '';
		}
	});

	onDestroy(() => {
		stopAllTimers();
		manualTokenInput = '';
	});

	const PROVIDERS: ReadonlyArray<ServerProviderType> = ['plex', 'jellyfin', 'silo'];
	const availableMethods = $derived<ReadonlyArray<ServerOnboardingMethod>>(
		selectedProvider === 'plex'
			? ['oauth', 'manual']
			: selectedProvider === 'jellyfin'
				? ['quick-connect', 'manual']
				: ['manual']
	);

	function selectProvider(provider: ServerProviderType) {
		const previousProvider = selectedProvider;
		selectedProvider = provider;
		if (provider === 'silo') {
			selectedMethod = 'manual';
		} else if (provider === 'plex' && (selectedMethod === 'quick-connect' || previousProvider === 'silo')) {
			selectedMethod = 'oauth';
		} else if (provider === 'jellyfin' && (selectedMethod === 'oauth' || previousProvider === 'silo')) {
			selectedMethod = 'quick-connect';
		}
	}

	function moveRadioSelection<T>(
		event: KeyboardEvent,
		options: ReadonlyArray<T>,
		current: T,
		onSelect: (next: T) => void
	) {
		if (options.length <= 1) return;
		const idx = options.indexOf(current);
		let nextIdx: number | null = null;
		if (event.key === 'ArrowRight' || event.key === 'ArrowDown') {
			nextIdx = (idx + 1) % options.length;
		} else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') {
			nextIdx = (idx - 1 + options.length) % options.length;
		} else if (event.key === 'Home') {
			nextIdx = 0;
		} else if (event.key === 'End') {
			nextIdx = options.length - 1;
		}
		if (nextIdx === null || nextIdx === idx) return;
		event.preventDefault();
		onSelect(options[nextIdx]);
		const group = (event.currentTarget as HTMLElement | null)?.closest('[role="radiogroup"]');
		const radios = group?.querySelectorAll<HTMLButtonElement>('[role="radio"]:not(:disabled)');
		radios?.[nextIdx]?.focus();
	}

	function proceedFromChoice() {
		if (selectedMethod === 'manual' || selectedProvider === 'silo') {
			resetManualState(null);
			activeFlow = 'manual';
			return;
		}
		if (selectedProvider === 'plex') {
			activeFlow = 'plex-oauth';
			void startPlexOAuth();
		} else {
			resetJellyfinState(null);
			activeFlow = 'jellyfin-qc';
		}
	}

	function returnToChoice() {
		stopAllTimers();
		manualTokenInput = '';
		plexError = null;
		jellyfinError = null;
		manualError = null;
		activeFlow = 'choose';
	}

	function handleClose(nextOpen: boolean) {
		if (!nextOpen && modalBusy) return;
		open = nextOpen;
		if (!nextOpen) {
			stopAllTimers();
			manualTokenInput = '';
		}
		onOpenChange(nextOpen);
	}

	function formatApiError(err: unknown, fallback: string): string {
		if (err instanceof MiruApiError) {
			if (err.fieldErrors && Object.keys(err.fieldErrors).length > 0) {
				const firstField = Object.entries(err.fieldErrors)[0];
				if (firstField && !err.detail.toLowerCase().includes(firstField[1].toLowerCase())) {
					return `${err.detail} (${firstField[0]}: ${firstField[1]})`;
				}
			}
			return err.detail;
		}
		return fallback;
	}

	// --- Plex PIN OAuth flow ---

	function isActivePlexFlow(token: number): boolean {
		return token === plexFlowToken && open && activeFlow === 'plex-oauth';
	}

	async function startPlexOAuth() {
		resetPlexState();
		const token = plexFlowToken;
		try {
			const started = unwrap(await api.POST('/api/v1/admin/plex/oauth/start'));
			if (!isActivePlexFlow(token)) return;
			const validatedAuthUrl = safeHttpUrl(started.authUrl);
			if (!validatedAuthUrl) {
				plexError = 'Plex returned an invalid authorization URL';
				plexStep = 'expired';
				return;
			}
			oauthPinId = started.pinId;
			oauthAuthUrl = validatedAuthUrl;
			oauthExpiresAtMs = started.expiresAtMs;
			nowTickMs = Date.now();
			plexStep = 'waiting';

			plexCountdownTimerId = setInterval(() => {
				if (!isActivePlexFlow(token)) {
					stopOAuthTimers();
					return;
				}
				nowTickMs = Date.now();
				if (nowTickMs >= oauthExpiresAtMs && plexStep === 'waiting') {
					stopOAuthTimers();
					plexStep = 'expired';
				}
			}, 1000);

			plexPollTimerId = setInterval(() => {
				void pollPlexPinOnce(token);
			}, 2000);
		} catch (err) {
			if (!isActivePlexFlow(token)) return;
			plexError = formatApiError(err, 'Failed to start Plex sign-in');
			plexStep = 'expired';
		}
	}

	async function pollPlexPinOnce(token: number) {
		if (!isActivePlexFlow(token) || oauthPinId === null || plexStep !== 'waiting') return;
		const pinId = oauthPinId;
		try {
			const poll = unwrap(
				await api.GET('/api/v1/admin/plex/oauth/poll/{pinId}', {
					params: { path: { pinId } }
				})
			);
			if (!isActivePlexFlow(token) || plexStep !== 'waiting') return;
			oauthExpiresAtMs = poll.expiresAtMs;
			if (poll.status === 'AUTHORIZED') {
				stopOAuthTimers();
				await loadDiscoveredPlexServers(pinId, token);
			} else if (poll.status === 'EXPIRED') {
				stopOAuthTimers();
				plexStep = 'expired';
			}
		} catch (err) {
			if (!isActivePlexFlow(token)) return;
			stopOAuthTimers();
			plexError = formatApiError(err, 'Failed to poll Plex authorization');
			plexStep = 'expired';
		}
	}

	async function loadDiscoveredPlexServers(pinId: number, token: number) {
		if (!isActivePlexFlow(token)) return;
		plexStep = 'discovering';
		plexError = null;
		try {
			const res = unwrap(
				await api.GET('/api/v1/admin/plex/oauth/servers', {
					params: { query: { pinId } }
				})
			);
			if (!isActivePlexFlow(token)) return;
			discoveredServers = res.servers;
			const preferred =
				(reconnectServer?.machineId
					? res.servers.find((s) => s.machineId === reconnectServer.machineId)
					: null) ??
				res.servers.find((s) => !isAlreadyConnectedPlex(s.machineId)) ??
				null;
			if (preferred) {
				selectedMachineId = preferred.machineId;
				selectedConnectionUri = preferred.connections[0]?.uri ?? '';
				if (reconnectServer && preferred.machineId === reconnectServer.machineId) {
					plexExternalUrlInput = reconnectServer.externalUrl ?? '';
				}
			} else {
				selectedMachineId = '';
				selectedConnectionUri = '';
			}
			plexStep = 'select';
		} catch (err) {
			if (!isActivePlexFlow(token)) return;
			plexError = formatApiError(err, 'Failed to discover Plex servers');
			plexStep = 'expired';
		}
	}

	function choosePlexServer(server: PlexDiscoveredServerDto) {
		if (isAlreadyConnectedPlex(server.machineId)) return;
		if (server.machineId !== selectedMachineId) {
			plexExternalUrlInput =
				reconnectServer && server.machineId === reconnectServer.machineId
					? (reconnectServer.externalUrl ?? '')
					: '';
		}
		selectedMachineId = server.machineId;
		selectedConnectionUri = server.connections[0]?.uri ?? '';
	}

	async function handleConfirmPlexSelection() {
		if (!oauthPinId || !selectedMachineId || !selectedConnectionUri.trim()) return;
		if (plexSlugError) {
			plexError = plexSlugError;
			return;
		}
		plexStep = 'saving';
		plexError = null;
		const trimmedExternalUrl = plexExternalUrlInput.trim();
		const trimmedSlug = normalizeServerSlug(plexSlugInput);
		try {
			plexSelectResult = unwrap(
				await api.POST('/api/v1/admin/plex/oauth/select', {
					body: {
						pinId: oauthPinId,
						machineId: selectedMachineId,
						connectionUri: selectedConnectionUri.trim(),
						...(trimmedExternalUrl ? { externalUrl: trimmedExternalUrl } : {}),
						...(trimmedSlug ? { slug: trimmedSlug } : {})
					}
				})
			);
			await onConnected(
				`Connected Plex server '${plexSelectResult.serverName}' (${plexSelectResult.slug}).`
			);
			plexStep = 'done';
		} catch (err) {
			plexError = formatApiError(err, 'Failed to save Plex server selection');
			plexStep = 'select';
		}
	}

	async function copyAuthUrl() {
		if (!oauthAuthUrl) return;
		try {
			await navigator.clipboard.writeText(oauthAuthUrl);
			authUrlCopied = true;
			scheduleCopyReset(() => {
				authUrlCopied = false;
			});
		} catch {
			// ignore clipboard permission issues
		}
	}

	function connectionLabel(conn: PlexConnectionOptionDto): string {
		if (conn.relay) return 'Relay';
		if (conn.local) return 'Local LAN';
		return 'Remote';
	}

	// --- Jellyfin Quick Connect flow ---

	function isActiveJellyfinFlow(token: number): boolean {
		return token === jellyfinFlowToken && open && activeFlow === 'jellyfin-qc';
	}

	async function startJellyfinQuickConnect(e?: SubmitEvent) {
		e?.preventDefault();
		const url = jellyfinUrlInput.trim();
		const externalUrl = jellyfinExternalUrlInput.trim();
		const slug = normalizeServerSlug(jellyfinSlugInput);
		if (!url) {
			jellyfinError = 'Enter your Jellyfin server URL.';
			return;
		}
		if (jellyfinSlugError) {
			jellyfinError = jellyfinSlugError;
			return;
		}
		invalidateJellyfinFlow();
		const token = jellyfinFlowToken;
		jellyfinStep = 'starting';
		jellyfinError = null;
		jellyfinCodeCopied = false;
		jellyfinConnectResult = null;
		jellyfinQuickConnectHref = null;
		jellyfinQuickConnectTargetUrl = '';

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
					body: {
						baseUrl: url,
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {})
					}
				})
			);
			if (!isActiveJellyfinFlow(token)) {
				codeFailed(new Error('Flow cancelled'));
				return;
			}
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
			jellyfinStep = 'waiting';

			void copied.then((ok) => {
				if (ok && isActiveJellyfinFlow(token) && jellyfinCode === started.code) {
					jellyfinCodeCopied = true;
				}
			});

			jellyfinCountdownTimerId = setInterval(() => {
				if (!isActiveJellyfinFlow(token)) {
					stopJellyfinTimers();
					return;
				}
				jellyfinNowTickMs = Date.now();
				if (jellyfinNowTickMs >= jellyfinExpiresAtMs && jellyfinStep === 'waiting') {
					stopJellyfinTimers();
					jellyfinError = 'Quick Connect code expired. Start again to generate a new code.';
					jellyfinStep = 'expired';
				}
			}, 1000);

			jellyfinPollTimerId = setInterval(() => {
				void pollJellyfinOnce(token);
			}, 1500);
		} catch (err) {
			codeFailed(err);
			if (!isActiveJellyfinFlow(token)) return;
			if (err instanceof MiruApiError) {
				jellyfinError =
					err.status === 502 && err.detail === "Upstream provider 'jellyfin' is currently unavailable"
						? 'Could not reach the Jellyfin server at that URL. Check the host, port, and network connectivity.'
						: formatApiError(err, 'Failed to start Jellyfin Quick Connect');
			} else {
				jellyfinError = 'Failed to start Jellyfin Quick Connect';
			}
			jellyfinStep = 'url';
		}
	}

	async function pollJellyfinOnce(token: number) {
		if (!isActiveJellyfinFlow(token) || !jellyfinAttemptId || jellyfinStep !== 'waiting') return;
		try {
			const poll = unwrap(
				await api.GET('/api/v1/admin/jellyfin/quick-connect/{attemptId}', {
					params: { path: { attemptId: jellyfinAttemptId } }
				})
			);
			if (!isActiveJellyfinFlow(token) || jellyfinStep !== 'waiting') return;
			jellyfinExpiresAtMs = poll.expiresAtMs;
			if (poll.status === 'AUTHORIZED') {
				stopJellyfinTimers();
				jellyfinConnectResult = poll;
				const name = poll.serverName ?? jellyfinServerName;
				const slugSuffix = poll.slug ? ` (${poll.slug})` : '';
				await onConnected(`Connected Jellyfin server '${name}'${slugSuffix}.`);
				if (!isActiveJellyfinFlow(token)) return;
				jellyfinStep = 'done';
			} else if (poll.status === 'EXPIRED') {
				stopJellyfinTimers();
				jellyfinError =
					poll.message ?? 'Quick Connect code expired. Start again to generate a new code.';
				jellyfinStep = 'expired';
			} else if (poll.status === 'NOT_ADMIN' || poll.status === 'FAILED') {
				stopJellyfinTimers();
				jellyfinError = poll.message ?? 'Failed to authorize Jellyfin Quick Connect.';
				jellyfinStep = 'error';
			}
		} catch (err) {
			if (!isActiveJellyfinFlow(token)) return;
			stopJellyfinTimers();
			jellyfinError = formatApiError(err, 'Failed to poll Jellyfin Quick Connect');
			jellyfinStep = 'error';
		}
	}

	async function copyJellyfinCode() {
		if (!jellyfinCode) return;
		try {
			await navigator.clipboard.writeText(jellyfinCode);
			jellyfinCodeCopied = true;
			scheduleCopyReset(() => {
				jellyfinCodeCopied = false;
			});
		} catch {
			// ignore clipboard permission issues
		}
	}

	// --- Manual Token / API Key Connect flow ---

	async function handleManualConnectSubmit(e: SubmitEvent) {
		e.preventDefault();
		const baseUrl = manualUrlInput.trim();
		const token = manualTokenInput.trim();
		const externalUrl = manualExternalUrlInput.trim();
		const slug = normalizeServerSlug(manualSlugInput);
		const name = manualNameInput.trim();

		if (!baseUrl) {
			manualError = `Enter your ${providerLabel(selectedProvider)} server URL.`;
			return;
		}
		if (!token) {
			manualError =
				selectedProvider === 'plex'
					? 'Enter your X-Plex-Token.'
					: `Enter your ${providerLabel(selectedProvider)} API key.`;
			return;
		}
		if (manualSlugError) {
			manualError = manualSlugError;
			return;
		}

		manualStep = 'submitting';
		manualError = null;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/servers/connect', {
					body: {
						serverType: selectedProvider,
						baseUrl,
						token,
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {}),
						...(name ? { name } : {})
					}
				})
			);
			manualResult = res;
			manualTokenInput = '';
			await onConnected(`Connected ${providerLabel(res.serverType)} server '${res.serverName}' (${res.slug}).`);
			manualStep = 'done';
		} catch (err) {
			manualError = formatApiError(err, 'Failed to connect media server');
			manualStep = 'form';
		}
	}
</script>

{#snippet radioIndicator(checked: boolean)}
	<span
		aria-hidden="true"
		class={cn(
			'mt-0.5 inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full border transition-colors duration-150',
			checked ? 'border-cyan bg-cyan text-cyan-fg' : 'border-input-border bg-surface'
		)}
	>
		{#if checked}
			<Check class="h-2.5 w-2.5 stroke-[3]" />
		{/if}
	</span>
{/snippet}

{#snippet wizardStepBar(
	steps: ReadonlyArray<{ step: 1 | 2 | 3; label: string; shortLabel: string }>,
	currentStep: 1 | 2 | 3,
	label: string
)}
	<ol aria-label={label} class="flex items-center gap-1.5 sm:gap-2">
		{#each steps as item, idx (item.step)}
			{@const active = currentStep === item.step}
			{@const completed = currentStep > item.step}
			<li
				aria-current={active ? 'step' : undefined}
				class={cn(
					'inline-flex shrink-0 items-center gap-1.5 whitespace-nowrap rounded-lg px-2.5 py-1 font-heading text-xs font-semibold',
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
				<li
					aria-hidden="true"
					class={cn('h-px flex-1 transition-colors duration-200', completed ? 'bg-success/45' : 'bg-border')}
				></li>
			{/if}
		{/each}
	</ol>
{/snippet}

<Modal
	bind:open
	onOpenChange={handleClose}
	size="lg"
	busy={modalBusy}
	onsubmit={modalSubmitHandler}
	autoFocusSelector={modalAutoFocus}
	title={modalTitle}
	description={modalDescription}
>
	{#snippet headerExtra()}
		{#if activeFlow === 'plex-oauth'}
			{@render wizardStepBar(PLEX_WIZARD_STEPS, plexWizardStepIndex, 'Plex connection steps')}
		{:else if activeFlow === 'jellyfin-qc'}
			{@render wizardStepBar(JELLYFIN_WIZARD_STEPS, jellyfinWizardStepIndex, 'Jellyfin connection steps')}
		{/if}
	{/snippet}

	{#snippet banner()}
		{#if activeBannerError}
			<div
				transition:modalBanner={{ duration: 220 }}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{activeBannerError}
			</div>
		{/if}
	{/snippet}

	{#if activeFlow === 'choose'}
		<div class="flex flex-col gap-5">
			<div class="flex flex-col gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">1. Media Server Type</span>
				<div role="radiogroup" aria-label="Media server type" class="grid grid-cols-1 gap-2.5 sm:grid-cols-3">
					<button
						type="button"
						role="radio"
						aria-checked={selectedProvider === 'plex'}
						tabindex={selectedProvider === 'plex' ? 0 : -1}
						onclick={() => selectProvider('plex')}
						onkeydown={(e) => moveRadioSelection(e, PROVIDERS, selectedProvider, selectProvider)}
						class={cn(
							'flex cursor-pointer flex-col gap-2 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							selectedProvider === 'plex'
								? 'border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
								: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
						)}
					>
						<span class="flex w-full items-center justify-between gap-2">
							<span class="flex min-w-0 items-center gap-2">
								<svg
									viewBox="0 0 16 16"
									aria-hidden="true"
									class={cn('h-4 w-4 shrink-0', selectedProvider === 'plex' ? 'text-cyan-hi' : 'text-fg-secondary')}
								>
									<path d="M5 2.5h3.2L12.5 8l-4.3 5.5H5L9.3 8 5 2.5Z" fill="currentColor" />
								</svg>
								<span class="font-heading text-sm font-semibold text-fg-primary">Plex</span>
							</span>
							{@render radioIndicator(selectedProvider === 'plex')}
						</span>
						<span class="block text-xs leading-relaxed text-fg-secondary text-pretty">
							Plex Media Server via plex.tv OAuth or a manual X-Plex-Token.
						</span>
					</button>

					<button
						type="button"
						role="radio"
						aria-checked={selectedProvider === 'jellyfin'}
						tabindex={selectedProvider === 'jellyfin' ? 0 : -1}
						onclick={() => selectProvider('jellyfin')}
						onkeydown={(e) => moveRadioSelection(e, PROVIDERS, selectedProvider, selectProvider)}
						class={cn(
							'flex cursor-pointer flex-col gap-2 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							selectedProvider === 'jellyfin'
								? 'border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
								: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
						)}
					>
						<span class="flex w-full items-center justify-between gap-2">
							<span class="flex min-w-0 items-center gap-2">
								<svg
									viewBox="0 0 16 16"
									aria-hidden="true"
									class={cn('h-4 w-4 shrink-0', selectedProvider === 'jellyfin' ? 'text-cyan-hi' : 'text-fg-secondary')}
								>
									<path
										d="M8 2.2c-1.5 0-5.4 7.1-4.7 8.6.7 1.5 8.7 1.5 9.4 0 .7-1.5-3.2-8.6-4.7-8.6Zm0 3.3c.7 0 2.5 3.3 2.2 4-.3.7-4.1.7-4.4 0-.3-.7 1.5-4 2.2-4Z"
										fill="currentColor"
										fill-rule="evenodd"
									/>
								</svg>
								<span class="font-heading text-sm font-semibold text-fg-primary">Jellyfin</span>
							</span>
							{@render radioIndicator(selectedProvider === 'jellyfin')}
						</span>
						<span class="block text-xs leading-relaxed text-fg-secondary text-pretty">
							Jellyfin server via Quick Connect (admin) or a manual API key.
						</span>
					</button>

					<button
						type="button"
						role="radio"
						aria-checked={selectedProvider === 'silo'}
						tabindex={selectedProvider === 'silo' ? 0 : -1}
						onclick={() => selectProvider('silo')}
						onkeydown={(e) => moveRadioSelection(e, PROVIDERS, selectedProvider, selectProvider)}
						class={cn(
							'flex cursor-pointer flex-col gap-2 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							selectedProvider === 'silo'
								? 'border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
								: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
						)}
					>
						<span class="flex w-full items-center justify-between gap-2">
							<span class="flex min-w-0 items-center gap-2">
								<svg
									viewBox="0 0 16 16"
									aria-hidden="true"
									class={cn('h-4 w-4 shrink-0', selectedProvider === 'silo' ? 'text-cyan-hi' : 'text-fg-secondary')}
								>
									<path
										d="M8 2.2c2.9 0 5 1 5 2.3v7c0 1.3-2.1 2.3-5 2.3s-5-1-5-2.3v-7c0-1.3 2.1-2.3 5-2.3Zm0 1.4c-2.2 0-3.6.6-3.6.9s1.4.9 3.6.9 3.6-.6 3.6-.9-1.4-.9-3.6-.9Zm-3.6 3v1.6c.9.5 2.2.8 3.6.8s2.7-.3 3.6-.8V6.6c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Zm0 3.2v1.7c0 .3 1.4.9 3.6.9s3.6-.6 3.6-.9V9.8c-.9.5-2.2.8-3.6.8s-2.7-.3-3.6-.8Z"
										fill="currentColor"
									/>
								</svg>
								<span class="font-heading text-sm font-semibold text-fg-primary">Silo</span>
							</span>
							{@render radioIndicator(selectedProvider === 'silo')}
						</span>
						<span class="block text-xs leading-relaxed text-fg-secondary text-pretty">
							Silo server via native API v2 key with live WebSocket updates.
						</span>
					</button>
				</div>
			</div>

			<div class="flex flex-col gap-2 border-t border-border pt-4">
				<span class="font-heading text-xs font-semibold text-fg-primary">2. Connection Method</span>
				<div role="radiogroup" aria-label="Connection method" class="flex flex-col gap-2">
					{#if selectedProvider === 'plex'}
						<button
							type="button"
							role="radio"
							aria-checked={selectedMethod === 'oauth'}
							tabindex={selectedMethod === 'oauth' ? 0 : -1}
							onclick={() => (selectedMethod = 'oauth')}
							onkeydown={(e) => moveRadioSelection(e, availableMethods, selectedMethod, (next) => (selectedMethod = next))}
							class={cn(
								'flex cursor-pointer items-start justify-between gap-3 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								selectedMethod === 'oauth'
									? 'border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
									: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
							)}
						>
							<span class="flex min-w-0 items-start gap-2.5">
								<Link2 class={cn('mt-0.5 h-4 w-4 shrink-0', selectedMethod === 'oauth' ? 'text-cyan-hi' : 'text-fg-secondary')} />
								<span class="min-w-0">
									<span class="flex flex-wrap items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
										Plex OAuth
										<Tag tone="cyan">Recommended</Tag>
									</span>
									<span class="mt-1 block text-xs leading-relaxed text-fg-secondary text-pretty">
										Sign in with plex.tv and choose from every Plex Media Server on your account.
									</span>
								</span>
							</span>
							{@render radioIndicator(selectedMethod === 'oauth')}
						</button>
					{:else if selectedProvider === 'jellyfin'}
						<button
							type="button"
							role="radio"
							aria-checked={selectedMethod === 'quick-connect'}
							tabindex={selectedMethod === 'quick-connect' ? 0 : -1}
							onclick={() => (selectedMethod = 'quick-connect')}
							onkeydown={(e) => moveRadioSelection(e, availableMethods, selectedMethod, (next) => (selectedMethod = next))}
							class={cn(
								'flex cursor-pointer items-start justify-between gap-3 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
								selectedMethod === 'quick-connect'
									? 'border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
									: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
							)}
						>
							<span class="flex min-w-0 items-start gap-2.5">
								<QrCode class={cn('mt-0.5 h-4 w-4 shrink-0', selectedMethod === 'quick-connect' ? 'text-cyan-hi' : 'text-fg-secondary')} />
								<span class="min-w-0">
									<span class="flex flex-wrap items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
										Quick Connect
										<Tag tone="cyan">Recommended</Tag>
									</span>
									<span class="mt-1 block text-xs leading-relaxed text-fg-secondary text-pretty">
										Pair with a one-time code approved by a Jellyfin administrator account.
									</span>
								</span>
							</span>
							{@render radioIndicator(selectedMethod === 'quick-connect')}
						</button>
					{/if}

					<button
						type="button"
						role="radio"
						aria-checked={selectedMethod === 'manual'}
						tabindex={selectedMethod === 'manual' ? 0 : -1}
						onclick={() => (selectedMethod = 'manual')}
						onkeydown={(e) => moveRadioSelection(e, availableMethods, selectedMethod, (next) => (selectedMethod = next))}
						class={cn(
							'flex cursor-pointer items-start justify-between gap-3 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
							selectedMethod === 'manual'
								? 'border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
								: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
						)}
					>
						<span class="flex min-w-0 items-start gap-2.5">
							<KeyRound class={cn('mt-0.5 h-4 w-4 shrink-0', selectedMethod === 'manual' ? 'text-cyan-hi' : 'text-fg-secondary')} />
							<span class="min-w-0">
								<span class="flex flex-wrap items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
									{selectedProvider === 'plex'
										? 'Manual Token Connect'
										: selectedProvider === 'silo'
											? 'API Key Connect'
											: 'Manual API Key Connect'}
									{#if selectedProvider === 'silo'}
										<Tag tone="cyan">Recommended</Tag>
									{/if}
								</span>
								<span class="mt-1 block text-xs leading-relaxed text-fg-secondary text-pretty">
									{#if selectedProvider === 'plex'}
										Enter your Plex server URL and X-Plex-Token directly — encrypted at rest.
									{:else if selectedProvider === 'silo'}
										Enter your Silo server URL and a scoped admin API key (
										<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-primary">admin:monitor:read</code>
										+ optional
										<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-primary">admin:sessions:control</code>).
									{:else}
										Enter your Jellyfin server URL and an administrator API key directly — encrypted at rest.
									{/if}
								</span>
							</span>
						</span>
						{@render radioIndicator(selectedMethod === 'manual')}
					</button>
				</div>
			</div>
		</div>
	{:else if activeFlow === 'plex-oauth'}
		{#if plexStep === 'starting' || plexStep === 'discovering' || plexStep === 'saving'}
			<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
				<div class="space-y-1">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{#if plexStep === 'starting'}
							Creating Plex OAuth PIN…
						{:else if plexStep === 'discovering'}
							Discovering Plex servers…
						{:else}
							Saving encrypted credentials &amp; reloading…
						{/if}
					</p>
					<p class="text-xs text-fg-muted">
						{#if plexStep === 'starting'}
							Preparing a temporary authorization link with plex.tv.
						{:else if plexStep === 'discovering'}
							Checking accessible Plex Media Servers and connection endpoints.
						{:else}
							Applying server configuration and starting live telemetry.
						{/if}
					</p>
				</div>
			</div>
		{:else if plexStep === 'waiting'}
			<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
				<div class="flex items-center justify-between gap-2">
					<span class="inline-flex items-center gap-2 font-heading text-xs font-semibold text-fg-primary">
						<Loader2 class="h-3.5 w-3.5 animate-spin text-cyan-hi motion-reduce:animate-none" />
						Waiting for Plex authorization…
					</span>
					<Tag tone="cyan" mono>{remainingPlexCountdown}</Tag>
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
		{:else if plexStep === 'expired'}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
				<AlertTriangle class="h-6 w-6 text-warning" />
				<div class="max-w-sm">
					<p class="font-heading text-sm font-semibold text-fg-primary">Plex Sign-In Expired or Interrupted</p>
					<p class="mt-1 text-xs text-fg-secondary text-pretty">
						Start a fresh PIN session to authorize Miru with your Plex account.
					</p>
				</div>
			</div>
		{:else if plexStep === 'select'}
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
						{#if availableDiscoveredServers.length === 0}
							<div
								role="note"
								class="rounded-xl border border-cyan/35 bg-cyan-soft/50 px-3.5 py-2.5 text-xs text-fg-secondary"
							>
								Every Plex server on this account is already connected to Miru. Use Reconnect on an existing server row to rotate credentials, or try another Plex account.
							</div>
						{/if}
						<div role="group" aria-label="Discovered Plex servers" class="flex flex-col gap-2">
							{#each discoveredServers as srv (srv.machineId)}
								{@const alreadyConnected = isAlreadyConnectedPlex(srv.machineId)}
								{@const active = !alreadyConnected && srv.machineId === selectedMachineId}
								<button
									type="button"
									aria-pressed={active}
									disabled={alreadyConnected}
									aria-disabled={alreadyConnected}
									data-already-connected={alreadyConnected ? 'true' : undefined}
									onclick={() => choosePlexServer(srv)}
									class={cn(
										'flex items-start justify-between gap-3 rounded-xl border p-3 text-left transition-[border-color,background-color] duration-150 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										alreadyConnected
											? 'cursor-not-allowed border-border/60 bg-elevated/45 opacity-60'
											: active
												? 'cursor-pointer border-cyan bg-cyan-soft/75 ring-1 ring-cyan'
												: 'cursor-pointer border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
									)}
								>
									<span class="flex min-w-0 flex-1 flex-col gap-1">
										<span class="flex flex-wrap items-center justify-between gap-2">
											<span class="font-heading text-sm font-semibold text-fg-primary">{srv.name}</span>
											<span class="flex flex-wrap items-center gap-1">
												{#if alreadyConnected}
													<Tag tone="cyan">Already connected</Tag>
												{/if}
												{#if srv.owned}
													<Tag tone="neutral">Owned</Tag>
												{/if}
												<StatusBadge tone={srv.presence ? 'success' : 'neutral'}>
													{srv.presence ? 'Online' : 'Offline'}
												</StatusBadge>
											</span>
										</span>
										<span class="font-mono text-xs text-fg-muted">
											{[srv.platform, srv.productVersion ? `v${srv.productVersion}` : null, srv.machineId]
												.filter(Boolean)
												.join(' · ')}
										</span>
									</span>
									{#if !alreadyConnected}
										{@render radioIndicator(active)}
									{/if}
								</button>
							{/each}
						</div>
					</div>

					{#if selectedPlexServer}
						<div class="flex flex-col gap-2.5 border-t border-border pt-4">
							<span class="font-heading text-xs font-semibold text-fg-primary">2. Choose Connection URI</span>
							<div class="flex flex-col gap-1.5">
								{#each selectedPlexServer.connections as conn (conn.uri)}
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
												{checked}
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
									class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
							</label>

							<div class="mt-1 flex flex-col gap-3 border-t border-border pt-4">
								<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
								{#if !isReconnecting}
									<label class="flex flex-col gap-1">
										<span class="font-heading text-xs font-semibold text-fg-primary">
											Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
										</span>
										<input
											id="plex-oauth-slug-input"
											type="text"
											bind:value={plexSlugInput}
											placeholder="e.g. plex-main"
											aria-invalid={plexSlugError ? 'true' : undefined}
											aria-describedby="plex-oauth-slug-hint"
											class={cn(
												'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
												plexSlugError
													? 'border-danger focus:border-danger focus:ring-danger/40'
													: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
											)}
										/>
										{#if plexSlugError}
											<span id="plex-oauth-slug-hint" role="alert" class="text-xs text-danger">{plexSlugError}</span>
										{:else}
											<span id="plex-oauth-slug-hint" class="text-xs text-fg-muted text-pretty">
												URL-safe identifier used in <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">/tautulli/&lt;slug&gt;</code> and duplicate-name labels. Auto-generated if left blank.
											</span>
										{/if}
									</label>
								{/if}

								<label class="flex flex-col gap-1">
									<span class="font-heading text-xs font-semibold text-fg-primary">
										External URL <span class="font-normal text-fg-muted">(optional)</span>
									</span>
									<input
										id="plex-oauth-external-url-input"
										type="url"
										bind:value={plexExternalUrlInput}
										placeholder="https://plex.example.com"
										class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
									/>
									<span class="text-xs text-fg-muted text-pretty">
										Browser-reachable URL (e.g. <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://plex.example.com</code> or <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://app.plex.tv</code>) for &ldquo;Open in Plex&rdquo; links and webhooks.
									</span>
								</label>
							</div>
						</div>
					{/if}
				</div>
			{/if}
		{:else if plexStep === 'done' && plexSelectResult}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
				<CheckCircle2 class="h-8 w-8 text-success" />
				<div class="max-w-md">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{plexSelectResult.serverName} Saved
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">
						{plexSelectResult.baseUrl} · {plexSelectResult.slug}
					</p>
					<p class="mt-2 text-xs text-fg-secondary text-pretty">
						{#if plexSelectResult.hotReloaded}
							Miru hot-reloaded the live Plex pipeline without restarting.
						{:else}
							Credentials saved.
						{/if}
					</p>
				</div>
			</div>
		{/if}
	{:else if activeFlow === 'jellyfin-qc'}
		{#if jellyfinStep === 'url'}
			<div class="flex flex-col gap-4">
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Jellyfin Server URL</span>
					<input
						id="jellyfin-server-url-input"
						type="url"
						required
						placeholder="http://192.168.1.50:8096"
						bind:value={jellyfinUrlInput}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted text-pretty">
						Enter the base URL Miru should use to reach your Jellyfin server (<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">http://</code> or <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://</code>).
					</span>
				</label>

				<div class="flex flex-col gap-3.5 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
					{#if !isReconnecting}
						<label class="flex flex-col gap-1">
							<span class="font-heading text-xs font-semibold text-fg-primary">
								Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
							</span>
							<input
								id="jellyfin-qc-slug-input"
								type="text"
								placeholder="e.g. jellyfin-studio"
								bind:value={jellyfinSlugInput}
								aria-invalid={jellyfinSlugError ? 'true' : undefined}
								aria-describedby="jellyfin-qc-slug-hint"
								class={cn(
									'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
									jellyfinSlugError
										? 'border-danger focus:border-danger focus:ring-danger/40'
										: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
								)}
							/>
							{#if jellyfinSlugError}
								<span id="jellyfin-qc-slug-hint" role="alert" class="text-xs text-danger">{jellyfinSlugError}</span>
							{:else}
								<span id="jellyfin-qc-slug-hint" class="text-xs text-fg-muted text-pretty">
									Persistent URL-safe identifier (auto-generated from server name if left blank).
								</span>
							{/if}
						</label>
					{/if}
					<label class="flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							External URL <span class="font-normal text-fg-muted">(optional)</span>
						</span>
						<input
							id="jellyfin-qc-external-url-input"
							type="url"
							placeholder="https://jellyfin.example.com"
							bind:value={jellyfinExternalUrlInput}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
						<span class="text-xs text-fg-muted text-pretty">
							Optional browser-reachable URL for Docker or Kubernetes setups where Miru connects via an internal address. Used for the Quick Connect link, &ldquo;Open in Jellyfin&rdquo; links, and webhooks.
						</span>
					</label>
				</div>
			</div>
		{:else if jellyfinStep === 'starting'}
			<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
				<p class="font-heading text-sm font-semibold text-fg-primary">
					Connecting to Jellyfin &amp; generating Quick Connect code…
				</p>
			</div>
		{:else if jellyfinStep === 'waiting'}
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
		{:else if jellyfinStep === 'expired'}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
				<AlertTriangle class="h-6 w-6 text-warning" />
				<div class="max-w-sm">
					<p class="font-heading text-sm font-semibold text-fg-primary">Quick Connect Code Expired</p>
					<p role="alert" class="mt-1 text-xs text-fg-secondary text-pretty">
						{jellyfinError ?? 'Quick Connect code expired. Start again to generate a new code.'}
					</p>
				</div>
			</div>
		{:else if jellyfinStep === 'error'}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-danger-soft px-5 py-6 text-center">
				<AlertTriangle class="h-6 w-6 text-danger" />
				<div class="max-w-sm">
					<p class="font-heading text-sm font-semibold text-fg-primary">Jellyfin Authorization Failed</p>
					<p role="alert" class="mt-1 text-xs text-danger text-pretty">
						{jellyfinError ?? 'Failed to connect Jellyfin server.'}
					</p>
				</div>
			</div>
		{:else if jellyfinStep === 'done' && jellyfinConnectResult}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
				<CheckCircle2 class="h-8 w-8 text-success" />
				<div class="max-w-md">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{jellyfinConnectResult.serverName ?? jellyfinServerName} Connected
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">
						{jellyfinConnectResult.baseUrl ?? jellyfinUrlInput}
						{#if jellyfinConnectResult.slug}
							· {jellyfinConnectResult.slug}
						{/if}
						{#if jellyfinConnectResult.serverVersion ?? jellyfinServerVersion}
							· v{jellyfinConnectResult.serverVersion ?? jellyfinServerVersion}
						{/if}
					</p>
					<p class="mt-2 text-xs text-fg-secondary text-pretty">
						{#if jellyfinConnectResult.hotReloaded}
							Miru hot-reloaded the live Jellyfin pipeline without restarting.
						{:else}
							Credentials saved.
						{/if}
					</p>
				</div>
			</div>
		{/if}
	{:else if activeFlow === 'manual'}
		{#if manualStep === 'submitting'}
			<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
				<div class="space-y-1">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						Verifying {providerLabel(selectedProvider)} server credentials…
					</p>
					<p class="text-xs text-fg-muted">
						Probing upstream server health, encrypting credentials, and activating live monitoring.
					</p>
				</div>
			</div>
		{:else if manualStep === 'done' && manualResult}
			<div class="flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center">
				<CheckCircle2 class="h-8 w-8 text-success" />
				<div class="max-w-md">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{manualResult.serverName} Connected
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">
						{manualResult.baseUrl} · {manualResult.slug}
					</p>
					<p class="mt-2 text-xs text-fg-secondary text-pretty">
						{#if manualResult.hotReloaded}
							Miru hot-reloaded the live {providerLabel(manualResult.serverType)} pipeline without restarting.
						{:else}
							Credentials saved encrypted at rest.
						{/if}
					</p>
				</div>
			</div>
		{:else}
			<div class="flex flex-col gap-4">
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						{providerLabel(selectedProvider)} Server URL
					</span>
					<input
						id="manual-server-url-input"
						type="url"
						required
						placeholder={selectedProvider === 'plex'
							? 'http://192.168.1.50:32400'
							: selectedProvider === 'silo'
								? 'http://192.168.1.50:8080'
								: 'http://192.168.1.50:8096'}
						bind:value={manualUrlInput}
						class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
					/>
					<span class="text-xs text-fg-muted text-pretty">
						Direct HTTP/HTTPS address Miru uses to reach the server.
					</span>
				</label>

				<div class="flex flex-col gap-1">
					<label for="manual-server-token-input" class="font-heading text-xs font-semibold text-fg-primary">
						{selectedProvider === 'plex'
							? 'Plex Token (X-Plex-Token)'
							: selectedProvider === 'silo'
								? 'Silo API Key'
								: 'Jellyfin API Key'}
					</label>
					<div class="relative">
						<input
							id="manual-server-token-input"
							type={manualShowToken ? 'text' : 'password'}
							required
							autocomplete="off"
							placeholder={selectedProvider === 'plex'
								? 'Paste X-Plex-Token'
								: selectedProvider === 'silo'
									? 'Paste Silo API key (sa_…)'
									: 'Paste Jellyfin administrator API key'}
							bind:value={manualTokenInput}
							class="w-full rounded-lg border border-input-border bg-canvas py-2 pr-11 pl-3 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
						<button
							type="button"
							aria-label={manualShowToken ? 'Hide credential' : 'Show credential'}
							aria-pressed={manualShowToken}
							onclick={() => (manualShowToken = !manualShowToken)}
							class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							{#if manualShowToken}
								<EyeOff class="h-4 w-4" />
							{:else}
								<Eye class="h-4 w-4" />
							{/if}
						</button>
					</div>
					<span class="text-xs text-fg-muted text-pretty">
						{#if selectedProvider === 'silo'}
							Create under Silo Admin → Sign-in &amp; Security → API Keys on an admin user with
							<strong>Selected scopes</strong>:
							<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">admin:monitor:read</code>
							(and optionally
							<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">admin:sessions:control</code>
							for stream termination). Full-access unscoped keys are rejected by Silo&apos;s realtime WebSocket.
							Encrypted with AES-256-GCM at rest.
						{:else}
							Encrypted with AES-256-GCM before saving and never logged or returned in API responses.
						{/if}
					</span>
				</div>

				<div class="flex flex-col gap-3.5 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
					<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
						<label class="flex flex-col gap-1">
							<span class="font-heading text-xs font-semibold text-fg-primary">
								Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
							</span>
							<input
								id="manual-server-slug-input"
								type="text"
								placeholder={selectedProvider === 'plex'
									? 'e.g. plex-4k'
									: selectedProvider === 'silo'
										? 'e.g. silo-home'
										: 'e.g. jellyfin-studio'}
								bind:value={manualSlugInput}
								aria-invalid={manualSlugError ? 'true' : undefined}
								aria-describedby="manual-server-slug-hint"
								class={cn(
									'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
									manualSlugError
										? 'border-danger focus:border-danger focus:ring-danger/40'
										: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
								)}
							/>
							{#if manualSlugError}
								<span id="manual-server-slug-hint" role="alert" class="text-xs text-danger">{manualSlugError}</span>
							{:else}
								<span id="manual-server-slug-hint" class="text-xs text-fg-muted">Auto-generated if left blank.</span>
							{/if}
						</label>

						<label class="flex flex-col gap-1">
							<span class="font-heading text-xs font-semibold text-fg-primary">
								Display Name <span class="font-normal text-fg-muted">(optional)</span>
							</span>
							<input
								id="manual-server-name-input"
								type="text"
								placeholder="Defaults to server name"
								bind:value={manualNameInput}
								class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
							/>
							<span class="text-xs text-fg-muted">Overrides upstream server name.</span>
						</label>
					</div>

					<label class="flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							External URL <span class="font-normal text-fg-muted">(optional)</span>
						</span>
						<input
							id="manual-server-external-url-input"
							type="url"
							placeholder={selectedProvider === 'plex'
								? 'https://plex.example.com'
								: selectedProvider === 'silo'
									? 'https://silo.example.com'
									: 'https://jellyfin.example.com'}
							bind:value={manualExternalUrlInput}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
						<span class="text-xs text-fg-muted text-pretty">
							Browser-reachable URL used for media links and outbound webhooks.
						</span>
					</label>
				</div>
			</div>
		{/if}
	{/if}

	{#snippet footer()}
		{#if activeFlow === 'choose'}
			<span class="text-xs text-fg-muted">Credentials are encrypted at rest</span>
			<div class="ml-auto flex items-center gap-2">
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
					Cancel
				</Button>
				<Button type="button" variant="primary" size="sm" onclick={proceedFromChoice}>
					Continue
				</Button>
			</div>
		{:else if activeFlow === 'plex-oauth'}
			{#if plexStep === 'waiting'}
				{#if !isReconnecting}
					<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
						<ArrowLeft class="h-3.5 w-3.5" />
						Back
					</Button>
				{:else}
					<span class="text-xs text-fg-muted">Checking plex.tv automatically…</span>
				{/if}
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Cancel
				</Button>
			{:else if plexStep === 'expired'}
				{#if !isReconnecting}
					<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
						<ArrowLeft class="h-3.5 w-3.5" />
						Back
					</Button>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Close
					</Button>
					<Button type="button" variant="primary" size="sm" onclick={() => void startPlexOAuth()}>
						<RefreshCw class="h-3.5 w-3.5" />
						Retry
					</Button>
				</div>
			{:else if plexStep === 'select'}
				{#if discoveredServers.length === 0 || availableDiscoveredServers.length === 0}
					<div class="ml-auto flex items-center gap-2">
						<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
							Close
						</Button>
						<Button type="button" variant="primary" size="sm" onclick={() => void startPlexOAuth()}>
							Try Another Account
						</Button>
					</div>
				{:else}
					<span class="truncate text-xs text-fg-muted">
						{selectedPlexServer ? `Selected: ${selectedPlexServer.name}` : 'Select a Plex server'}
					</span>
					<div class="ml-auto flex items-center gap-2">
						<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
							Cancel
						</Button>
						<Button
							type="submit"
							variant="primary"
							size="sm"
							disabled={!selectedMachineId || !selectedConnectionUri.trim() || Boolean(plexSlugError)}
						>
							Save &amp; Connect Server
						</Button>
					</div>
				{/if}
			{:else if plexStep === 'done'}
				<span class="text-xs text-fg-muted">Live telemetry ready</span>
				<Button type="button" variant="primary" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Done
				</Button>
			{:else}
				<span class="text-xs text-fg-muted">Please wait…</span>
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={plexStep === 'saving'}
					onclick={() => handleClose(false)}
					class="ml-auto"
				>
					Cancel
				</Button>
			{/if}
		{:else if activeFlow === 'jellyfin-qc'}
			{#if jellyfinStep === 'url'}
				{#if !isReconnecting}
					<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
						<ArrowLeft class="h-3.5 w-3.5" />
						Back
					</Button>
				{:else}
					<span class="text-xs text-fg-muted">Requires a Jellyfin admin account</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={Boolean(jellyfinSlugError)}>
						<Link2 class="h-3.5 w-3.5" />
						Connect
					</Button>
				</div>
			{:else if jellyfinStep === 'waiting'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					onclick={() => {
						invalidateJellyfinFlow();
						jellyfinError = null;
						jellyfinStep = 'url';
					}}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Change URL
				</Button>
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Cancel
				</Button>
			{:else if jellyfinStep === 'expired'}
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Close
					</Button>
					<Button type="button" variant="primary" size="sm" onclick={() => void startJellyfinQuickConnect()}>
						<RefreshCw class="h-3.5 w-3.5" />
						Try Again
					</Button>
				</div>
			{:else if jellyfinStep === 'error'}
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Close
					</Button>
					<Button
						type="button"
						variant="primary"
						size="sm"
						onclick={() => {
							jellyfinError = null;
							jellyfinStep = 'url';
						}}
					>
						<RefreshCw class="h-3.5 w-3.5" />
						Try Again
					</Button>
				</div>
			{:else if jellyfinStep === 'done'}
				<span class="text-xs text-fg-muted">Live telemetry ready</span>
				<Button type="button" variant="primary" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Done
				</Button>
			{:else}
				<span class="text-xs text-fg-muted">Please wait…</span>
				<Button type="button" variant="ghost" size="sm" disabled class="ml-auto">
					Cancel
				</Button>
			{/if}
		{:else if activeFlow === 'manual'}
			{#if manualStep === 'form'}
				{#if !isReconnecting}
					<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
						<ArrowLeft class="h-3.5 w-3.5" />
						Back
					</Button>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)}>
						Cancel
					</Button>
					<Button
						type="submit"
						variant="primary"
						size="sm"
						disabled={!manualUrlInput.trim() || !manualTokenInput.trim() || Boolean(manualSlugError)}
					>
						<Link2 class="h-3.5 w-3.5" />
						Connect Server
					</Button>
				</div>
			{:else if manualStep === 'done'}
				<span class="text-xs text-fg-muted">Live telemetry ready</span>
				<Button type="button" variant="primary" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Done
				</Button>
			{:else}
				<span class="text-xs text-fg-muted">Verifying connection…</span>
				<Button type="button" variant="ghost" size="sm" disabled class="ml-auto">
					Cancel
				</Button>
			{/if}
		{/if}
	{/snippet}
</Modal>
