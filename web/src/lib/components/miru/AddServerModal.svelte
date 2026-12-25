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
	import Info from '@lucide/svelte/icons/info';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Link2 from '@lucide/svelte/icons/link-2';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import QrCode from '@lucide/svelte/icons/qr-code';
	import RefreshCw from '@lucide/svelte/icons/refresh-cw';
	import UserRound from '@lucide/svelte/icons/user-round';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServerStatusDto,
		ConnectMediaServerResponse,
		DiscoveredServerLibraryDto,
		JellyfinQuickConnectPollResponse,
		MediaServerProviderDescriptorDto,
		PlexConnectionOptionDto,
		PlexDiscoveredServerDto,
		PlexSelectServerResponse
	} from '$api/types';
	import LibrarySelectionList from '$components/miru/LibrarySelectionList.svelte';
	import ServerProviderGlyph from '$components/miru/ServerProviderGlyph.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyTextWhenReady } from '$lib/clipboard';
	import { jellyfinQuickConnectTarget, jellyfinQuickConnectUrl } from '$lib/jellyfin';
	import { modalBanner } from '$lib/motion';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn, pluralize, safeHttpUrl } from '$lib/utils';

	export type ServerProviderType = MediaServerProviderDescriptorDto['serverType'];
	export type ServerOnboardingMethod = 'oauth' | 'quick-connect' | 'manual' | 'credentials';
	export type ServerProviderCategory = MediaServerProviderDescriptorDto['category'];

	const DEFAULT_CAPABILITIES: MediaServerProviderDescriptorDto['capabilities'] = {
		supportsLibraries: true,
		supportsLibraryAccess: true,
		supportsUserRoster: true,
		supportsTermination: true,
		supportsRealtime: true,
		supportsDeepLinks: true,
		supportsMediaChildren: true,
		supportsMediaDetails: true,
		supportsPlaybackProgress: true,
		supportsUserIdentity: true,
		supportedMediaTypes: ['movie', 'episode', 'season', 'show', 'artist', 'album', 'track', 'clip', 'live_tv'],
		historyExportMode: 'NONE'
	};

	const DEFAULT_AVAILABLE_PROVIDERS: ReadonlyArray<MediaServerProviderDescriptorDto> = [
		{
			serverType: 'plex',
			displayName: 'Plex',
			category: 'VIDEO',
			sortOrder: 0,
			authMethods: ['TOKEN'],
			capabilities: { ...DEFAULT_CAPABILITIES, historyExportMode: 'PER_PLAY_LOG' }
		},
		{
			serverType: 'jellyfin',
			displayName: 'Jellyfin',
			category: 'VIDEO',
			sortOrder: 1,
			authMethods: ['TOKEN'],
			capabilities: { ...DEFAULT_CAPABILITIES, historyExportMode: 'LAST_PLAYED_ONLY' }
		},
		{
			serverType: 'silo',
			displayName: 'Silo',
			category: 'VIDEO',
			sortOrder: 2,
			authMethods: ['TOKEN'],
			capabilities: { ...DEFAULT_CAPABILITIES, supportsMediaChildren: false, historyExportMode: 'PER_PLAY_LOG' }
		}
	];

	const CATEGORY_ORDER: ReadonlyArray<{ category: ServerProviderCategory; label: string }> = [
		{ category: 'VIDEO', label: 'Video' },
		{ category: 'MUSIC', label: 'Music' },
		{ category: 'LIVE_TV', label: 'Live TV' }
	];

	type ProviderPlaceholders = {
		url: string;
		slug: string;
		externalUrl: string;
	};

	const PROVIDER_PLACEHOLDERS: Record<string, ProviderPlaceholders> = {
		plex: {
			url: 'http://192.168.1.50:32400',
			slug: 'e.g. plex-4k',
			externalUrl: 'https://plex.example.com'
		},
		jellyfin: {
			url: 'http://192.168.1.50:8096',
			slug: 'e.g. jellyfin-studio',
			externalUrl: 'https://jellyfin.example.com'
		},
		silo: {
			url: 'http://192.168.1.50:8080',
			slug: 'e.g. silo-home',
			externalUrl: 'https://silo.example.com'
		},
		navidrome: {
			url: 'http://192.168.1.50:4533',
			slug: 'e.g. navidrome-home',
			externalUrl: 'https://navidrome.example.com'
		},
		opensubsonic: {
			url: 'http://192.168.1.50:4747',
			slug: 'e.g. opensubsonic-home',
			externalUrl: 'https://opensubsonic.example.com'
		},
		dispatcharr: {
			url: 'http://192.168.1.50:9191',
			slug: 'e.g. dispatcharr-tv',
			externalUrl: 'https://dispatcharr.example.com'
		},
		nodecasttv: {
			url: 'http://192.168.1.50:3000',
			slug: 'e.g. nodecasttv-home',
			externalUrl: 'https://nodecasttv.example.com'
		}
	};

	const DEFAULT_PROVIDER_PLACEHOLDERS: ProviderPlaceholders = {
		url: 'http://192.168.1.50:8080',
		slug: 'e.g. my-server',
		externalUrl: 'https://server.example.com'
	};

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
		availableProviders?: ReadonlyArray<MediaServerProviderDescriptorDto>;
		maxServers: number;
		activeCount: number;
		onOpenChange: (open: boolean) => void;
		onConnected: (notice: string) => void | Promise<void>;
		onOpenHistoryImport?: (serverRef: string) => void;
	};

	let {
		open = $bindable(false),
		mode,
		existingServers,
		availableProviders = DEFAULT_AVAILABLE_PROVIDERS,
		maxServers,
		activeCount,
		onOpenChange,
		onConnected,
		onOpenHistoryImport
	}: Props = $props();

	type ActiveFlow = 'choose' | 'plex-oauth' | 'jellyfin-qc' | 'manual';
	type PlexWizardStep =
		| 'starting'
		| 'waiting'
		| 'expired'
		| 'discovering'
		| 'select'
		| 'scanning-libraries'
		| 'libraries'
		| 'saving'
		| 'done';
	type JellyfinWizardStep =
		| 'url'
		| 'starting'
		| 'waiting'
		| 'expired'
		| 'error'
		| 'libraries'
		| 'saving'
		| 'done';
	type ManualStep = 'form' | 'probing' | 'libraries' | 'submitting' | 'done';

	const PLEX_WIZARD_STEPS: ReadonlyArray<{ step: number; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Authorize', shortLabel: 'Sign In' },
		{ step: 2, label: 'Select Server', shortLabel: 'Server' },
		{ step: 3, label: 'Choose Libraries', shortLabel: 'Libraries' },
		{ step: 4, label: 'Connected', shortLabel: 'Done' }
	];

	const JELLYFIN_WIZARD_STEPS: ReadonlyArray<{ step: number; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Server URL', shortLabel: 'URL' },
		{ step: 2, label: 'Approve Code', shortLabel: 'Approve' },
		{ step: 3, label: 'Choose Libraries', shortLabel: 'Libraries' },
		{ step: 4, label: 'Connected', shortLabel: 'Done' }
	];

	const MANUAL_WIZARD_STEPS: ReadonlyArray<{ step: number; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Credentials', shortLabel: 'Connect' },
		{ step: 2, label: 'Choose Libraries', shortLabel: 'Libraries' },
		{ step: 3, label: 'Connected', shortLabel: 'Done' }
	];

	const MANUAL_WIZARD_STEPS_DIRECT: ReadonlyArray<{ step: number; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Credentials', shortLabel: 'Connect' },
		{ step: 2, label: 'Connected', shortLabel: 'Done' }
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
	let jellyfinAttemptedSubmit = $state(false);
	let jellyfinPollTimerId: ReturnType<typeof setInterval> | null = null;
	let jellyfinCountdownTimerId: ReturnType<typeof setInterval> | null = null;

	// Manual connect state (API Key / Token or Username & Password)
	let manualStep = $state<ManualStep>('form');
	let manualAuthMethod = $state<'TOKEN' | 'USERNAME_PASSWORD'>('TOKEN');
	let manualUrlInput = $state('');
	let manualTokenInput = $state('');
	let manualUsernameInput = $state('');
	let manualPasswordInput = $state('');
	let manualShowToken = $state(false);
	let manualNameInput = $state('');
	let manualSlugInput = $state('');
	let manualExternalUrlInput = $state('');
	let manualError = $state<string | null>(null);
	let manualAttemptedSubmit = $state(false);
	let manualResult = $state<ConnectMediaServerResponse | null>(null);

	// Shared pre-save library discovery state
	let probedLibraries = $state.raw<DiscoveredServerLibraryDto[]>([]);
	let probedLibrariesUnavailable = $state(false);
	let probedServerName = $state('');
	let probedServerBaseUrl = $state('');
	let excludedLibraryKeys = $state<Set<string>>(new Set());
	let libraryRescanning = $state(false);
	let lastSavedMonitoredCount = $state<number | null>(null);
	let lastSavedTotalLibraries = $state<number | null>(null);
	let hadExistingServersOnOpen = $state(false);
	let bannerTransitionCount = $state(0);

	function onBannerTransitionStart() {
		bannerTransitionCount += 1;
	}

	function onBannerTransitionEnd() {
		bannerTransitionCount = Math.max(0, bannerTransitionCount - 1);
	}

	let wasOpen = false;
	let detachedFromReconnect = $state(false);

	const reconnectServer = $derived(
		mode.kind === 'reconnect' && !detachedFromReconnect ? mode.server : null
	);
	const isReconnecting = $derived(Boolean(reconnectServer?.configured));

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

	const monitoredLibraryCount = $derived(
		probedLibraries.filter((lib) => !excludedLibraryKeys.has(lib.sectionKey)).length
	);
	const excludedLibraryCount = $derived(
		probedLibraries.filter((lib) => excludedLibraryKeys.has(lib.sectionKey)).length
	);

	const plexWizardStepIndex = $derived<number>(
		plexStep === 'done'
			? 4
			: plexStep === 'scanning-libraries' || plexStep === 'libraries' || plexStep === 'saving'
				? 3
				: plexStep === 'discovering' || plexStep === 'select'
					? 2
					: 1
	);

	const jellyfinWizardStepIndex = $derived<number>(
		jellyfinStep === 'done'
			? 4
			: jellyfinStep === 'libraries' || jellyfinStep === 'saving'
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

	const manualCredentialsMissing = $derived(
		manualAuthMethod === 'USERNAME_PASSWORD'
			? !manualUsernameInput.trim() || manualPasswordInput.length === 0
			: !manualTokenInput.trim()
	);

	const modalBusy = $derived(
		(activeFlow === 'plex-oauth' && (plexStep === 'scanning-libraries' || plexStep === 'saving')) ||
			(activeFlow === 'jellyfin-qc' && (jellyfinStep === 'starting' || jellyfinStep === 'saving')) ||
			(activeFlow === 'manual' && (manualStep === 'probing' || manualStep === 'submitting')) ||
			libraryRescanning
	);

	const modalTitle = $derived.by(() => {
		if (activeFlow === 'choose') return 'Add Media Server';
		if (activeFlow === 'plex-oauth') {
			return isReconnecting ? 'Reconnect Plex Media Server' : 'Connect Plex Media Server';
		}
		if (activeFlow === 'jellyfin-qc') {
			return isReconnecting ? 'Reconnect Jellyfin Server' : 'Connect Jellyfin Server';
		}
		if (selectedProvider === 'plex') {
			return isReconnecting ? 'Reconnect Plex with Token' : 'Connect Plex with Token';
		}
		if (selectedProvider === 'jellyfin') {
			return isReconnecting ? 'Reconnect Jellyfin with API Key' : 'Connect Jellyfin with API Key';
		}
		const label = providerLabel(selectedProvider);
		return isReconnecting ? `Reconnect ${label}` : `Connect ${label}`;
	});

	const isInLibrariesStep = $derived(
		(activeFlow === 'plex-oauth' && plexStep === 'libraries') ||
			(activeFlow === 'jellyfin-qc' && jellyfinStep === 'libraries') ||
			(activeFlow === 'manual' && manualStep === 'libraries')
	);

	const isScanningLibraries = $derived(
		(activeFlow === 'plex-oauth' && plexStep === 'scanning-libraries') ||
			(activeFlow === 'manual' && manualStep === 'probing')
	);

	const effectiveProviders = $derived<ReadonlyArray<MediaServerProviderDescriptorDto>>(
		availableProviders.length > 0 ? availableProviders : DEFAULT_AVAILABLE_PROVIDERS
	);

	const groupedProviders = $derived.by(() =>
		CATEGORY_ORDER.map((cat) => ({
			category: cat.category,
			label: cat.label,
			providers: effectiveProviders
				.filter((p) => p.category === cat.category)
				.sort((a, b) => a.sortOrder - b.sortOrder || a.serverType.localeCompare(b.serverType))
		})).filter((group) => group.providers.length > 0)
	);

	const orderedProviderTypes = $derived<ReadonlyArray<ServerProviderType>>(
		groupedProviders.flatMap((group) => group.providers.map((p) => p.serverType))
	);

	const selectedProviderDescriptor = $derived(
		effectiveProviders.find((p) => p.serverType === selectedProvider) ?? effectiveProviders[0] ?? DEFAULT_AVAILABLE_PROVIDERS[0]
	);

	const manualSupportsLibraries = $derived(selectedProviderDescriptor.capabilities.supportsLibraries);
	const manualWizardSteps = $derived(
		manualSupportsLibraries ? MANUAL_WIZARD_STEPS : MANUAL_WIZARD_STEPS_DIRECT
	);
	const manualWizardStepIndex = $derived<number>(
		manualStep === 'done'
			? manualSupportsLibraries
				? 3
				: 2
			: manualSupportsLibraries && (manualStep === 'libraries' || manualStep === 'submitting')
				? 2
				: 1
	);

	const manualAuthOptions = $derived<ReadonlyArray<SegmentOption<'TOKEN' | 'USERNAME_PASSWORD'>>>(
		selectedProviderDescriptor.authMethods.map((method) =>
			method === 'USERNAME_PASSWORD'
				? { value: 'USERNAME_PASSWORD', label: 'Username & Password', icon: UserRound }
				: { value: 'TOKEN', label: 'API Key / Token', icon: KeyRound }
		)
	);

	const manualAuthTip = $derived.by<{ recommended: boolean; text: string } | null>(() => {
		if (selectedProviderDescriptor.authMethods.length <= 1) return null;
		if (selectedProvider === 'navidrome') {
			return manualAuthMethod === 'USERNAME_PASSWORD'
				? {
						recommended: true,
						text: 'Native Navidrome API with real-time SSE updates and full metadata.'
					}
				: {
						recommended: false,
						text: 'Uses a Navidrome Subsonic API key with periodic polling (no real-time SSE).'
					};
		}
		if (selectedProvider === 'opensubsonic') {
			return manualAuthMethod === 'TOKEN'
				? {
						recommended: true,
						text: 'Uses OpenSubsonic API key auth without storing an account password.'
					}
				: {
						recommended: false,
						text: 'Fallback for Subsonic servers without API key support (salted MD5).'
					};
		}
		if (selectedProvider === 'dispatcharr') {
			return manualAuthMethod === 'TOKEN'
				? {
						recommended: true,
						text: 'Uses a Dispatcharr Personal API Key (X-API-Key) without storing an account password. Dispatcharr streams and history are visible to admins only.'
					}
				: {
						recommended: false,
						text: 'Signs in with a Dispatcharr admin account (JWT with automatic refresh). Dispatcharr streams and history are visible to admins only.'
					};
		}
		return null;
	});

	const manualPlaceholders = $derived(
		PROVIDER_PLACEHOLDERS[selectedProvider] ?? DEFAULT_PROVIDER_PLACEHOLDERS
	);

	const modalDescription = $derived.by(() => {
		if (activeFlow === 'choose') {
			return `Choose a media server to connect (${activeCount} of ${maxServers} active)`;
		}
		if (isInLibrariesStep) {
			return 'Choose which libraries Miru monitors before saving. Excluded libraries skip initial syncs and live tracking.';
		}
		if (isScanningLibraries) {
			return 'Verifying server connectivity and scanning available library sections.';
		}
		if (activeFlow === 'plex-oauth') {
			return 'Sign in with Plex PIN OAuth to auto-retrieve credentials and discover servers';
		}
		if (activeFlow === 'jellyfin-qc') {
			return 'Pair your Jellyfin server with Quick Connect — requires a Jellyfin administrator account';
		}
		if (selectedProviderDescriptor.authMethods.length > 1) {
			return `Connect directly using your ${providerLabel(selectedProvider)} server URL and credentials`;
		}
		if (manualAuthMethod === 'USERNAME_PASSWORD') {
			return `Connect directly using your ${providerLabel(selectedProvider)} server URL, username, and password`;
		}
		if (selectedProvider === 'plex') {
			return 'Connect directly using your Plex server URL and X-Plex-Token';
		}
		if (selectedProvider === 'silo') {
			return 'Connect directly using your Silo server URL and an administrator or monitoring API key';
		}
		if (selectedProvider === 'jellyfin') {
			return 'Connect directly using your Jellyfin server URL and an administrator API key';
		}
		return `Connect directly using your ${providerLabel(selectedProvider)} server URL and API key or token`;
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
				void handleProbePlexLibraries();
			};
		}
		if (activeFlow === 'plex-oauth' && plexStep === 'libraries') {
			return (e: SubmitEvent) => {
				e.preventDefault();
				void handleConfirmPlexSelection(true);
			};
		}
		if (activeFlow === 'jellyfin-qc' && jellyfinStep === 'url') {
			return startJellyfinQuickConnect;
		}
		if (activeFlow === 'jellyfin-qc' && jellyfinStep === 'libraries') {
			return (e: SubmitEvent) => {
				e.preventDefault();
				void handleConfirmJellyfinConnect();
			};
		}
		if (activeFlow === 'manual' && manualStep === 'form') {
			return handleManualProbeSubmit;
		}
		if (activeFlow === 'manual' && manualStep === 'libraries') {
			return (e: SubmitEvent) => {
				e.preventDefault();
				void handleManualConfirmConnect(true);
			};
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
		const descriptor = effectiveProviders.find((p) => p.serverType === normalized);
		if (descriptor) return descriptor.displayName;
		if (normalized === 'plex') return 'Plex';
		if (normalized === 'silo') return 'Silo';
		if (normalized === 'navidrome') return 'Navidrome';
		if (normalized === 'opensubsonic') return 'OpenSubsonic';
		if (normalized === 'dispatcharr') return 'Dispatcharr';
		if (normalized === 'nodecasttv') return 'NodeCast TV';
		return 'Jellyfin';
	}

	function providerDescription(provider: MediaServerProviderDescriptorDto): string {
		switch (provider.serverType) {
			case 'plex':
				return 'Plex Media Server for movies, shows, and music.';
			case 'jellyfin':
				return 'Self-hosted Jellyfin media server.';
			case 'silo':
				return 'Silo media server with real-time WebSocket updates.';
			case 'navidrome':
				return 'Navidrome music server with live playback tracking.';
			case 'opensubsonic':
				return 'Subsonic & OpenSubsonic-compatible music servers.';
			case 'dispatcharr':
				return 'Dispatcharr IPTV proxy and live TV server.';
			case 'nodecasttv':
				return 'NodeCast TV live television server.';
			default:
				return `${provider.displayName} media server.`;
		}
	}

	function methodsForProvider(provider: ServerProviderType): ReadonlyArray<ServerOnboardingMethod> {
		if (provider === 'plex') return ['oauth', 'manual'];
		if (provider === 'jellyfin') return ['quick-connect', 'manual'];
		// Direct-credential providers have a single onboarding flow; when a provider
		// supports multiple credential types (e.g. Navidrome, OpenSubsonic, Dispatcharr),
		// the authentication method is chosen once on the credentials step.
		const descriptor = effectiveProviders.find((p) => p.serverType === provider);
		const defaultAuth = descriptor?.authMethods[0] ?? 'TOKEN';
		return [defaultAuth === 'USERNAME_PASSWORD' ? 'credentials' : 'manual'];
	}

	function defaultMethodForProvider(provider: ServerProviderType): ServerOnboardingMethod {
		return methodsForProvider(provider)[0] ?? 'manual';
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

	function resetProbedLibraryState() {
		probedLibraries = [];
		probedLibrariesUnavailable = false;
		probedServerName = '';
		probedServerBaseUrl = '';
		excludedLibraryKeys = new Set();
		libraryRescanning = false;
		lastSavedMonitoredCount = null;
		lastSavedTotalLibraries = null;
	}

	function cancelPendingJellyfinAttempt() {
		const attemptId = jellyfinAttemptId;
		if (!attemptId) return;
		if (jellyfinStep !== 'libraries') return;
		jellyfinAttemptId = null;
		void api
			.DELETE('/api/v1/admin/jellyfin/quick-connect/{attemptId}', {
				params: { path: { attemptId } }
			})
			.catch(() => {
				// best-effort cleanup of pending Quick Connect attempt
			});
	}

	function resetManualState(server?: AdminServerStatusDto | null, authMethod?: 'TOKEN' | 'USERNAME_PASSWORD') {
		manualStep = 'form';
		manualAuthMethod =
			authMethod ??
			(server?.authMethod === 'USERNAME_PASSWORD' ? 'USERNAME_PASSWORD' : 'TOKEN');
		manualUrlInput = server?.baseUrl ?? '';
		manualTokenInput = '';
		manualUsernameInput = server?.authUsername ?? '';
		manualPasswordInput = '';
		manualShowToken = false;
		manualNameInput = '';
		manualSlugInput = '';
		manualExternalUrlInput = server?.externalUrl ?? '';
		manualError = null;
		manualAttemptedSubmit = false;
		manualResult = null;
		resetProbedLibraryState();
	}

	function resetJellyfinState(server?: AdminServerStatusDto | null) {
		cancelPendingJellyfinAttempt();
		invalidateJellyfinFlow();
		jellyfinStep = 'url';
		jellyfinUrlInput = server?.baseUrl ?? '';
		jellyfinExternalUrlInput = server?.externalUrl ?? '';
		jellyfinSlugInput = '';
		jellyfinError = null;
		jellyfinAttemptedSubmit = false;
		jellyfinAttemptId = null;
		jellyfinCode = '';
		jellyfinCodeCopied = false;
		jellyfinServerName = '';
		jellyfinServerVersion = null;
		jellyfinConnectResult = null;
		jellyfinQuickConnectHref = null;
		jellyfinQuickConnectTargetUrl = '';
		resetProbedLibraryState();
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
		resetProbedLibraryState();
	}

	function initializeForMode(nextMode: AddServerMode) {
		bannerTransitionCount = 0;
		detachedFromReconnect = false;
		hadExistingServersOnOpen = existingServers.length > 0;
		stopAllTimers();
		resetPlexState();
		resetJellyfinState(nextMode.kind === 'reconnect' ? nextMode.server : null);
		resetManualState(nextMode.kind === 'reconnect' ? nextMode.server : null);

		if (nextMode.kind === 'reconnect') {
			const rawType = nextMode.server.serverType.toLowerCase() as ServerProviderType;
			const provider: ServerProviderType =
				effectiveProviders.some((p) => p.serverType === rawType)
					? rawType
					: rawType === 'jellyfin' || rawType === 'silo' || rawType === 'navidrome' || rawType === 'opensubsonic' || rawType === 'dispatcharr' || rawType === 'nodecasttv'
						? rawType
						: 'plex';
			selectedProvider = provider;
			if (provider === 'plex') {
				selectedMethod = 'oauth';
				activeFlow = 'plex-oauth';
				void startPlexOAuth();
			} else if (provider === 'jellyfin') {
				selectedMethod = 'quick-connect';
				activeFlow = 'jellyfin-qc';
			} else {
				const reconnectAuth: 'TOKEN' | 'USERNAME_PASSWORD' =
					nextMode.server.authMethod === 'USERNAME_PASSWORD'
						? 'USERNAME_PASSWORD'
						: defaultMethodForProvider(provider) === 'credentials' && nextMode.server.authMethod !== 'TOKEN'
							? 'USERNAME_PASSWORD'
							: 'TOKEN';
				selectedMethod = reconnectAuth === 'USERNAME_PASSWORD' ? 'credentials' : 'manual';
				resetManualState(nextMode.server, reconnectAuth);
				activeFlow = 'manual';
			}
			return;
		}

		const fallbackProvider = orderedProviderTypes[0] ?? 'plex';
		const initialProvider =
			nextMode.initialProvider && orderedProviderTypes.includes(nextMode.initialProvider)
				? nextMode.initialProvider
				: (nextMode.initialProvider ?? fallbackProvider);
		selectedProvider = initialProvider;
		selectedMethod = nextMode.initialMethod ?? defaultMethodForProvider(initialProvider);

		if (nextMode.initialMethod === 'oauth') {
			activeFlow = 'plex-oauth';
			void startPlexOAuth();
		} else if (nextMode.initialMethod === 'quick-connect') {
			activeFlow = 'jellyfin-qc';
		} else if (nextMode.initialMethod === 'manual' || nextMode.initialMethod === 'credentials') {
			resetManualState(null, nextMode.initialMethod === 'credentials' ? 'USERNAME_PASSWORD' : 'TOKEN');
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
			bannerTransitionCount = 0;
			cancelPendingJellyfinAttempt();
			stopAllTimers();
			manualTokenInput = '';
			manualPasswordInput = '';
		}
	});

	onDestroy(() => {
		cancelPendingJellyfinAttempt();
		stopAllTimers();
		manualTokenInput = '';
		manualPasswordInput = '';
	});

	const availableMethods = $derived<ReadonlyArray<ServerOnboardingMethod>>(
		methodsForProvider(selectedProvider)
	);

	function selectProvider(provider: ServerProviderType) {
		selectedProvider = provider;
		selectedMethod = defaultMethodForProvider(provider);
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
		if (selectedMethod === 'manual' || selectedMethod === 'credentials') {
			resetManualState(null, selectedMethod === 'credentials' ? 'USERNAME_PASSWORD' : 'TOKEN');
			activeFlow = 'manual';
			return;
		}
		if (selectedMethod === 'oauth' && selectedProvider === 'plex') {
			activeFlow = 'plex-oauth';
			void startPlexOAuth();
		} else if (selectedMethod === 'quick-connect' && selectedProvider === 'jellyfin') {
			resetJellyfinState(null);
			activeFlow = 'jellyfin-qc';
		} else {
			resetManualState(null, 'TOKEN');
			activeFlow = 'manual';
		}
	}

	function returnToChoice() {
		cancelPendingJellyfinAttempt();
		stopAllTimers();
		detachedFromReconnect = true;
		manualTokenInput = '';
		manualPasswordInput = '';
		plexError = null;
		jellyfinError = null;
		manualError = null;
		resetProbedLibraryState();
		activeFlow = 'choose';
	}

	function switchToManualConnect() {
		const carriedBaseUrl =
			activeFlow === 'jellyfin-qc' ? jellyfinUrlInput.trim() : '';
		const carriedExternalUrl =
			activeFlow === 'jellyfin-qc' ? jellyfinExternalUrlInput.trim() : '';
		cancelPendingJellyfinAttempt();
		stopAllTimers();
		plexError = null;
		jellyfinError = null;
		resetManualState(reconnectServer, 'TOKEN');
		if (carriedBaseUrl) manualUrlInput = carriedBaseUrl;
		if (carriedExternalUrl) manualExternalUrlInput = carriedExternalUrl;
		selectedMethod = 'manual';
		activeFlow = 'manual';
	}

	function handleClose(nextOpen: boolean) {
		if (!nextOpen && modalBusy) return;
		open = nextOpen;
		if (!nextOpen) {
			cancelPendingJellyfinAttempt();
			stopAllTimers();
			manualTokenInput = '';
			manualPasswordInput = '';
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

	function selectedExclusionPayload(includeExclusions: boolean): { excludedSectionKeys?: string[] } {
		if (!includeExclusions) return {};
		if (probedLibrariesUnavailable && probedLibraries.length === 0) return {};
		return { excludedSectionKeys: [...excludedLibraryKeys] };
	}

	async function handleProbePlexLibraries(isRetry = false) {
		if (!oauthPinId || !selectedMachineId || !selectedConnectionUri.trim()) return;
		if (plexSlugError) {
			plexError = plexSlugError;
			return;
		}
		const token = plexFlowToken;
		if (isRetry) {
			libraryRescanning = true;
		} else {
			plexStep = 'scanning-libraries';
		}
		plexError = null;
		const trimmedExternalUrl = plexExternalUrlInput.trim();
		const trimmedSlug = normalizeServerSlug(plexSlugInput);
		try {
			const probed = unwrap(
				await api.POST('/api/v1/admin/plex/oauth/libraries', {
					body: {
						pinId: oauthPinId,
						machineId: selectedMachineId,
						connectionUri: selectedConnectionUri.trim(),
						...(trimmedExternalUrl ? { externalUrl: trimmedExternalUrl } : {}),
						...(trimmedSlug ? { slug: trimmedSlug } : {})
					}
				})
			);
			if (!isActivePlexFlow(token)) return;
			if (!probed.supportsLibraries) {
				resetProbedLibraryState();
				await handleConfirmPlexSelection(false);
				return;
			}
			probedLibraries = probed.libraries;
			probedLibrariesUnavailable = probed.librariesFetchUnavailable;
			probedServerName = probed.serverName;
			probedServerBaseUrl = probed.baseUrl;
			excludedLibraryKeys = new Set(probed.existingExcludedSectionKeys);
			plexStep = 'libraries';
		} catch (err) {
			if (!isActivePlexFlow(token)) return;
			plexError = formatApiError(err, 'Failed to scan Plex server libraries');
			if (!isRetry) {
				plexStep = 'select';
			}
		} finally {
			libraryRescanning = false;
		}
	}

	async function handleConfirmPlexSelection(includeExclusions = true) {
		if (!oauthPinId || !selectedMachineId || !selectedConnectionUri.trim()) return;
		if (plexSlugError) {
			plexError = plexSlugError;
			return;
		}
		const token = plexFlowToken;
		const totalLibraries = includeExclusions && !probedLibrariesUnavailable ? probedLibraries.length : null;
		const monitoredCount = totalLibraries !== null ? monitoredLibraryCount : null;
		plexStep = 'saving';
		plexError = null;
		const trimmedExternalUrl = plexExternalUrlInput.trim();
		const trimmedSlug = normalizeServerSlug(plexSlugInput);
		try {
			const result = unwrap(
				await api.POST('/api/v1/admin/plex/oauth/select', {
					body: {
						pinId: oauthPinId,
						machineId: selectedMachineId,
						connectionUri: selectedConnectionUri.trim(),
						...(trimmedExternalUrl ? { externalUrl: trimmedExternalUrl } : {}),
						...(trimmedSlug ? { slug: trimmedSlug } : {}),
						...selectedExclusionPayload(includeExclusions)
					}
				})
			);
			if (!isActivePlexFlow(token)) return;
			plexSelectResult = result;
			lastSavedTotalLibraries = totalLibraries;
			lastSavedMonitoredCount = monitoredCount;
			await onConnected(
				`Connected Plex server '${result.serverName}' (${result.slug}).`
			);
			if (!isActivePlexFlow(token)) return;
			plexStep = 'done';
		} catch (err) {
			if (!isActivePlexFlow(token)) return;
			plexError = formatApiError(err, 'Failed to save Plex server selection');
			plexStep = includeExclusions ? 'libraries' : 'select';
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
		jellyfinAttemptedSubmit = true;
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
		jellyfinAttemptedSubmit = false;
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
						deferSave: true,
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
			if (poll.status === 'LIBRARIES_READY') {
				stopJellyfinTimers();
				probedLibraries = poll.libraries ?? [];
				probedLibrariesUnavailable = poll.librariesFetchUnavailable ?? false;
				probedServerName = poll.serverName ?? jellyfinServerName;
				probedServerBaseUrl = poll.baseUrl ?? jellyfinUrlInput.trim();
				excludedLibraryKeys = new Set(poll.existingExcludedSectionKeys ?? []);
				jellyfinError = null;
				jellyfinStep = 'libraries';
			} else if (poll.status === 'AUTHORIZED') {
				stopJellyfinTimers();
				jellyfinAttemptId = null;
				jellyfinConnectResult = poll;
				const name = poll.serverName ?? jellyfinServerName;
				const slugSuffix = poll.slug ? ` (${poll.slug})` : '';
				await onConnected(`Connected Jellyfin server '${name}'${slugSuffix}.`);
				if (!isActiveJellyfinFlow(token)) return;
				jellyfinStep = 'done';
			} else if (poll.status === 'EXPIRED') {
				stopJellyfinTimers();
				jellyfinAttemptId = null;
				jellyfinError =
					poll.message ?? 'Quick Connect code expired. Start again to generate a new code.';
				jellyfinStep = 'expired';
			} else if (poll.status === 'NOT_ADMIN' || poll.status === 'FAILED') {
				stopJellyfinTimers();
				jellyfinAttemptId = null;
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

	async function handleRetryJellyfinLibraryScan() {
		const attemptId = jellyfinAttemptId;
		if (!attemptId) return;
		const token = jellyfinFlowToken;
		libraryRescanning = true;
		jellyfinError = null;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/jellyfin/quick-connect/{attemptId}/libraries', {
					params: { path: { attemptId } }
				})
			);
			if (!isActiveJellyfinFlow(token)) return;
			probedLibraries = res.libraries ?? [];
			probedLibrariesUnavailable = res.librariesFetchUnavailable ?? false;
			probedServerName = res.serverName ?? jellyfinServerName;
			probedServerBaseUrl = res.baseUrl ?? jellyfinUrlInput.trim();
			excludedLibraryKeys = new Set(res.existingExcludedSectionKeys ?? []);
		} catch (err) {
			if (!isActiveJellyfinFlow(token)) return;
			if (err instanceof MiruApiError && err.status === 409 && /expired/i.test(err.detail)) {
				jellyfinAttemptId = null;
				jellyfinError = err.detail;
				jellyfinStep = 'expired';
			} else {
				jellyfinError = formatApiError(err, 'Failed to scan Jellyfin libraries');
			}
		} finally {
			libraryRescanning = false;
		}
	}

	async function handleConfirmJellyfinConnect() {
		const attemptId = jellyfinAttemptId;
		if (!attemptId) return;
		const token = jellyfinFlowToken;
		const totalLibraries = !probedLibrariesUnavailable ? probedLibraries.length : null;
		const monitoredCount = totalLibraries !== null ? monitoredLibraryCount : null;
		jellyfinStep = 'saving';
		jellyfinError = null;
		try {
			const completed = unwrap(
				await api.POST('/api/v1/admin/jellyfin/quick-connect/{attemptId}/complete', {
					params: { path: { attemptId } },
					body: selectedExclusionPayload(true)
				})
			);
			if (!isActiveJellyfinFlow(token)) return;
			jellyfinAttemptId = null;
			jellyfinConnectResult = completed;
			lastSavedTotalLibraries = totalLibraries;
			lastSavedMonitoredCount = monitoredCount;
			const name = completed.serverName ?? jellyfinServerName;
			const slugSuffix = completed.slug ? ` (${completed.slug})` : '';
			await onConnected(`Connected Jellyfin server '${name}'${slugSuffix}.`);
			if (!isActiveJellyfinFlow(token)) return;
			jellyfinStep = 'done';
		} catch (err) {
			if (!isActiveJellyfinFlow(token)) return;
			const message = formatApiError(err, 'Failed to save Jellyfin server');
			jellyfinError = message;
			if (err instanceof MiruApiError && err.status === 409 && /expired/i.test(err.detail)) {
				jellyfinAttemptId = null;
				jellyfinStep = 'expired';
			} else {
				jellyfinStep = 'libraries';
			}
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

	// --- Manual Token / API Key & Username/Password Connect flow ---

	function buildManualCredentialPayload():
		| { authMethod: 'USERNAME_PASSWORD'; username: string; password: string }
		| { token: string } {
		if (manualAuthMethod === 'USERNAME_PASSWORD') {
			return {
				authMethod: 'USERNAME_PASSWORD',
				username: manualUsernameInput.trim(),
				password: manualPasswordInput
			};
		}
		return { token: manualTokenInput.trim() };
	}

	async function handleManualProbeSubmit(e?: SubmitEvent, isRetry = false) {
		e?.preventDefault();
		manualAttemptedSubmit = true;
		const baseUrl = manualUrlInput.trim();
		const externalUrl = manualExternalUrlInput.trim();
		const slug = normalizeServerSlug(manualSlugInput);
		const name = manualNameInput.trim();

		if (!baseUrl) {
			manualError = `Enter your ${providerLabel(selectedProvider)} server URL.`;
			return;
		}
		if (manualAuthMethod === 'USERNAME_PASSWORD') {
			if (!manualUsernameInput.trim()) {
				manualError = `Enter your ${providerLabel(selectedProvider)} username.`;
				return;
			}
			if (manualPasswordInput.length === 0) {
				manualError = `Enter your ${providerLabel(selectedProvider)} password.`;
				return;
			}
		} else if (!manualTokenInput.trim()) {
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
		manualAttemptedSubmit = false;

		if (isRetry) {
			libraryRescanning = true;
		} else {
			manualStep = 'probing';
		}
		manualError = null;
		try {
			const probed = unwrap(
				await api.POST('/api/v1/admin/servers/probe', {
					body: {
						serverType: selectedProvider,
						baseUrl,
						...buildManualCredentialPayload(),
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {}),
						...(name ? { name } : {})
					}
				})
			);
			if (!probed.supportsLibraries) {
				resetProbedLibraryState();
				await handleManualConfirmConnect(false);
				return;
			}
			probedLibraries = probed.libraries;
			probedLibrariesUnavailable = probed.librariesFetchUnavailable;
			probedServerName = probed.serverName;
			probedServerBaseUrl = probed.baseUrl;
			excludedLibraryKeys = new Set(probed.existingExcludedSectionKeys);
			manualStep = 'libraries';
		} catch (err) {
			manualError = formatApiError(err, 'Failed to verify media server connection');
			if (!isRetry) {
				manualStep = 'form';
			}
		} finally {
			libraryRescanning = false;
		}
	}

	async function handleManualConfirmConnect(includeExclusions = true) {
		const baseUrl = manualUrlInput.trim();
		const externalUrl = manualExternalUrlInput.trim();
		const slug = normalizeServerSlug(manualSlugInput);
		const name = manualNameInput.trim();

		const totalLibraries = includeExclusions && !probedLibrariesUnavailable ? probedLibraries.length : null;
		const monitoredCount = totalLibraries !== null ? monitoredLibraryCount : null;

		manualStep = 'submitting';
		manualError = null;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/servers/connect', {
					body: {
						serverType: selectedProvider,
						baseUrl,
						...buildManualCredentialPayload(),
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {}),
						...(name ? { name } : {}),
						...selectedExclusionPayload(includeExclusions)
					}
				})
			);
			manualResult = res;
			manualTokenInput = '';
			manualPasswordInput = '';
			lastSavedTotalLibraries = totalLibraries;
			lastSavedMonitoredCount = monitoredCount;
			await onConnected(`Connected ${providerLabel(res.serverType)} server '${res.serverName}' (${res.slug}).`);
			manualStep = 'done';
		} catch (err) {
			manualError = formatApiError(err, 'Failed to connect media server');
			manualStep = includeExclusions ? 'libraries' : 'form';
		}
	}
</script>

{#snippet radioIndicator(checked: boolean)}
	<span
		aria-hidden="true"
		class={cn(
			'mt-0.5 inline-flex h-4 w-4 shrink-0 items-center justify-center rounded-full border transition-colors duration-150',
			checked ? 'border-accent bg-accent text-accent-fg' : 'border-input-border bg-surface'
		)}
	>
		{#if checked}
			<Check class="h-2.5 w-2.5 stroke-[3]" />
		{/if}
	</span>
{/snippet}

{#snippet wizardStepBar(
	steps: ReadonlyArray<{ step: number; label: string; shortLabel: string }>,
	currentStep: number,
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

{#snippet historyImportHandoffNote(serverName: string)}
	{@const supportsHistoryExport = selectedProviderDescriptor.capabilities.historyExportMode !== 'NONE'}
	{#if !reconnectServer && supportsHistoryExport}
		<p class="mt-2.5 border-t border-success/20 pt-2.5 text-xs leading-relaxed text-fg-secondary text-pretty">
			{#if hadExistingServersOnOpen}
				Migrating from an older server? Import that server first and link users in
				<a
					href="/users"
					onclick={() => handleClose(false)}
					class="rounded-xs font-medium text-fg-primary underline decoration-border-strong underline-offset-2 transition-colors hover:text-accent-hi focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>People</a>
				before importing {serverName}.
			{:else}
				You can backfill past plays from {serverName} now or anytime under Admin → Import.
			{/if}
		</p>
	{/if}
{/snippet}

{#snippet doneFooterActions(serverRef: string | null | undefined)}
	{@const resolvedRef = serverRef?.trim() || ''}
	{@const supportsHistoryExport = selectedProviderDescriptor.capabilities.historyExportMode !== 'NONE'}
	<span class="text-xs text-fg-muted">Live telemetry ready</span>
	<div class="ml-auto flex flex-wrap items-center gap-2">
		{#if !reconnectServer && supportsHistoryExport && resolvedRef}
			<a
				href={`/admin?section=import&source=server&server=${encodeURIComponent(resolvedRef)}`}
				onclick={(e) => {
					if (onOpenHistoryImport && !e.metaKey && !e.ctrlKey && !e.shiftKey && !e.altKey && e.button === 0) {
						e.preventDefault();
						handleClose(false);
						onOpenHistoryImport(resolvedRef);
					} else {
						handleClose(false);
					}
				}}
				class={buttonVariants({ variant: 'outline', size: 'sm' })}
			>
				Import Watch History
			</a>
		{/if}
		<Button type="button" variant="primary" size="sm" onclick={() => handleClose(false)}>
			Done
		</Button>
	</div>
{/snippet}

{#snippet libraryScanningSkeleton(heading: string, subtitle: string)}
	<div role="status" aria-busy="true" class="flex flex-col gap-4 py-1">
		<div class="flex items-center gap-2.5">
			<Loader2 class="h-4 w-4 shrink-0 animate-spin text-accent-hi motion-reduce:animate-none" aria-hidden="true" />
			<div class="min-w-0">
				<p class="font-heading text-sm font-semibold text-fg-primary">{heading}</p>
				<p class="text-xs text-fg-muted">{subtitle}</p>
			</div>
		</div>
		<div class="overflow-hidden rounded-xl bg-elevated/45 divide-y divide-border/70">
			{#each [0, 1, 2, 3] as idx (idx)}
				<div class="flex items-center justify-between gap-3 px-3.5 py-3">
					<div class="flex items-center gap-3">
						<Skeleton rounded="lg" class="h-8 w-8" />
						<div class="flex flex-col gap-1.5">
							<Skeleton class="h-3.5 w-36" />
							<Skeleton tone="muted" class="h-3 w-24" />
						</div>
					</div>
					<Skeleton rounded="full" class="h-5 w-9" />
				</div>
			{/each}
		</div>
	</div>
{/snippet}

{#snippet librarySelectionStep(onRetryScan: () => void)}
	<div class="flex flex-col gap-4">
		<div class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-elevated/70 px-3.5 py-2.5">
			<div class="min-w-0 flex-1">
				<p class="truncate font-heading text-sm font-semibold text-fg-primary">
					{probedServerName || 'Media Server'}
				</p>
				{#if probedServerBaseUrl}
					<p class="truncate font-mono text-xs text-fg-muted">{probedServerBaseUrl}</p>
				{/if}
			</div>
			{#if !probedLibrariesUnavailable && probedLibraries.length > 0}
				<Tag tone="accent">
					<span class="font-mono tabular-nums">{probedLibraries.length}</span>
					{pluralize(probedLibraries.length, 'library', 'libraries')}
				</Tag>
			{/if}
		</div>

		{#if probedLibrariesUnavailable}
			<div
				transition:modalBanner={{ duration: 220 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="status"
				class="flex flex-wrap items-start justify-between gap-3 rounded-lg border border-warning/35 bg-warning-soft px-3.5 py-2.5 text-xs leading-relaxed text-fg-primary"
			>
				<div class="flex min-w-0 flex-1 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<span class="text-pretty">
						Could not fetch libraries from {probedServerName || 'this server'}. You can retry the scan or connect now and configure library exclusions later in Admin → Servers → Libraries.
					</span>
				</div>
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={libraryRescanning}
					onclick={onRetryScan}
				>
					<RefreshCw class={cn('h-3.5 w-3.5', libraryRescanning && 'animate-spin motion-reduce:animate-none')} />
					{libraryRescanning ? 'Scanning…' : 'Retry scan'}
				</Button>
			</div>
		{/if}

		{#if libraryRescanning}
			{@render libraryScanningSkeleton(
				`Scanning libraries on ${probedServerName || 'server'}…`,
				'Fetching library sections and item counts.'
			)}
		{:else if !probedLibrariesUnavailable || probedLibraries.length > 0}
			<LibrarySelectionList
				libraries={probedLibraries}
				excludedKeys={excludedLibraryKeys}
				serverName={probedServerName || null}
				mode="onboarding"
				disabled={modalBusy}
				liveFetchUnavailable={probedLibrariesUnavailable}
				idPrefix="onboard-library"
				emptyTitle="No libraries found on this server"
				emptyDescription="You can still save the connection now; Miru will monitor libraries once they are added."
				onRetry={onRetryScan}
				onChangeExcludedKeys={(next) => {
					excludedLibraryKeys = next;
				}}
			/>
		{/if}
	</div>
{/snippet}

{#snippet connectedLibrarySummary(excludedFromServer: number | undefined)}
	{#if lastSavedTotalLibraries !== null && lastSavedTotalLibraries > 0 && lastSavedMonitoredCount !== null}
		{@const excluded = lastSavedTotalLibraries - lastSavedMonitoredCount}
		<p class="mt-1.5 font-mono text-xs text-fg-secondary tabular-nums">
			{`Monitoring ${lastSavedMonitoredCount} of ${lastSavedTotalLibraries} ${pluralize(lastSavedTotalLibraries, 'library', 'libraries')}${excluded > 0 ? ` · ${excluded} excluded` : ''}`}
		</p>
		<p class="mt-1 text-xs text-fg-muted">
			You can adjust library exclusions anytime in Admin → Servers → Libraries.
		</p>
	{:else if excludedFromServer != null && excludedFromServer > 0}
		<p class="mt-1.5 font-mono text-xs text-fg-secondary tabular-nums">
			{`${excludedFromServer} ${pluralize(excludedFromServer, 'library', 'libraries')} excluded`}
		</p>
	{/if}
{/snippet}

{#snippet wizardHeader()}
	{#if activeFlow === 'plex-oauth'}
		{@render wizardStepBar(PLEX_WIZARD_STEPS, plexWizardStepIndex, 'Plex connection steps')}
	{:else if activeFlow === 'jellyfin-qc'}
		{@render wizardStepBar(JELLYFIN_WIZARD_STEPS, jellyfinWizardStepIndex, 'Jellyfin connection steps')}
	{:else if activeFlow === 'manual'}
		{@render wizardStepBar(
			manualWizardSteps,
			manualWizardStepIndex,
			`${providerLabel(selectedProvider)} connection steps`
		)}
	{/if}
{/snippet}

<Modal
	bind:open
	onOpenChange={handleClose}
	size="lg"
	busy={modalBusy}
	smoothHeight={bannerTransitionCount === 0}
	onsubmit={modalSubmitHandler}
	autoFocusSelector={modalAutoFocus}
	title={modalTitle}
	description={modalDescription}
	headerExtra={activeFlow !== 'choose' ? wizardHeader : undefined}
>

	{#snippet banner()}
		{#if activeBannerError}
			<div
				transition:modalBanner={{ duration: 220, slideY: 0 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				role="alert"
				class="shrink-0 border-b border-danger/35 bg-danger-soft px-5 py-2.5 text-xs text-danger"
			>
				{activeBannerError}
			</div>
		{/if}
	{/snippet}

	{#if activeFlow === 'choose'}
		<div class="flex flex-col gap-5">
			<div class="flex flex-col gap-2.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Media server</span>
				<div role="radiogroup" aria-label="Media server type" class="flex flex-col gap-4">
					{#each groupedProviders as group (group.category)}
						<div class="flex flex-col gap-2" data-provider-category={group.category}>
							{#if groupedProviders.length > 1}
								<span class="font-heading text-xs font-semibold tracking-wide text-fg-muted uppercase">
									{group.label}
								</span>
							{/if}
							<div
								class={cn(
									'grid grid-cols-1 gap-2.5',
									group.providers.length === 2 ? 'sm:grid-cols-2' : 'sm:grid-cols-3'
								)}
							>
								{#each group.providers as provider (provider.serverType)}
									{@const checked = selectedProvider === provider.serverType}
									<button
										type="button"
										role="radio"
										aria-checked={checked}
										tabindex={checked ? 0 : -1}
										onclick={() => selectProvider(provider.serverType)}
										onkeydown={(e) =>
											moveRadioSelection(e, orderedProviderTypes, selectedProvider, selectProvider)}
										class={cn(
											'flex cursor-pointer flex-col gap-2 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform,translate,scale] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
											checked
												? 'border-accent bg-accent-soft/75 ring-1 ring-accent'
												: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
										)}
									>
										<span class="flex w-full items-center justify-between gap-2">
											<span class="flex min-w-0 items-center gap-2">
												<ServerProviderGlyph
													serverType={provider.serverType}
													class={cn('h-4 w-4 shrink-0', checked ? 'text-accent-hi' : 'text-fg-secondary')}
												/>
												<span class="font-heading text-sm font-semibold text-fg-primary">
													{provider.displayName}
												</span>
											</span>
											{@render radioIndicator(checked)}
										</span>
										<span class="block text-xs leading-relaxed text-fg-secondary text-pretty">
											{providerDescription(provider)}
										</span>
									</button>
								{/each}
							</div>
						</div>
					{/each}
				</div>
			</div>

			{#if availableMethods.length > 1}
				<div class="flex flex-col gap-2.5 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-primary">Connection method</span>
					<div role="radiogroup" aria-label="Connection method" class="flex flex-col gap-2">
						{#each availableMethods as method, idx (method)}
							{@const checked = selectedMethod === method}
							{@const recommended = idx === 0}
							<button
								type="button"
								role="radio"
								aria-checked={checked}
								tabindex={checked ? 0 : -1}
								onclick={() => (selectedMethod = method)}
								onkeydown={(e) =>
									moveRadioSelection(e, availableMethods, selectedMethod, (next) => (selectedMethod = next))}
								class={cn(
									'flex cursor-pointer items-start justify-between gap-3 rounded-xl border p-3.5 text-left transition-[border-color,background-color,transform,translate,scale] duration-150 active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
									checked
										? 'border-accent bg-accent-soft/75 ring-1 ring-accent'
										: 'border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
								)}
							>
								<span class="flex min-w-0 items-start gap-2.5">
									{#if method === 'oauth'}
										<Link2 class={cn('mt-0.5 h-4 w-4 shrink-0', checked ? 'text-accent-hi' : 'text-fg-secondary')} />
									{:else if method === 'quick-connect'}
										<QrCode class={cn('mt-0.5 h-4 w-4 shrink-0', checked ? 'text-accent-hi' : 'text-fg-secondary')} />
									{:else}
										<KeyRound class={cn('mt-0.5 h-4 w-4 shrink-0', checked ? 'text-accent-hi' : 'text-fg-secondary')} />
									{/if}
									<span class="min-w-0">
										<span class="flex flex-wrap items-center gap-1.5 font-heading text-xs font-semibold text-fg-primary">
											{#if method === 'oauth'}
												Plex OAuth
											{:else if method === 'quick-connect'}
												Quick Connect
											{:else if selectedProvider === 'plex'}
												Manual Token Connect
											{:else}
												Manual API Key Connect
											{/if}
											{#if recommended}
												<Tag tone="accent">Recommended</Tag>
											{/if}
										</span>
										<span class="mt-1 block text-xs leading-relaxed text-fg-secondary text-pretty">
											{#if method === 'oauth'}
												Sign in with plex.tv and choose from the Plex servers on your account.
											{:else if method === 'quick-connect'}
												Pair with a one-time code approved by a Jellyfin administrator.
											{:else if selectedProvider === 'plex'}
												Connect directly with your Plex server URL and X-Plex-Token.
											{:else}
												Connect directly with your Jellyfin server URL and an administrator API key.
											{/if}
										</span>
									</span>
								</span>
								{@render radioIndicator(checked)}
							</button>
						{/each}
					</div>
				</div>
			{/if}
		</div>
	{:else if activeFlow === 'plex-oauth'}
		{#if plexStep === 'scanning-libraries'}
			{@render libraryScanningSkeleton(
				`Scanning libraries on ${selectedPlexServer?.name ?? 'Plex server'}…`,
				'Checking connection reachability and fetching library sections with item counts.'
			)}
		{:else if plexStep === 'starting' || plexStep === 'discovering' || plexStep === 'saving'}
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
						<Loader2 class="h-3.5 w-3.5 animate-spin text-accent-hi motion-reduce:animate-none" />
						Waiting for Plex authorization…
					</span>
					<Tag tone="accent" mono>{remainingPlexCountdown}</Tag>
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
						<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
							<span class="miru-icon-swap-layer" data-active={authUrlCopied ? 'true' : 'false'}>
								<Check class="h-3.5 w-3.5 text-success" />
							</span>
							<span class="miru-icon-swap-layer" data-active={!authUrlCopied ? 'true' : 'false'}>
								<Copy class="h-3.5 w-3.5" />
							</span>
						</span>
						<span>{authUrlCopied ? 'Link Copied' : 'Copy Sign-In URL'}</span>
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
								class="rounded-xl border border-accent/35 bg-accent-soft/50 px-3.5 py-2.5 text-xs text-fg-secondary"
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
												? 'cursor-pointer border-accent bg-accent-soft/75 ring-1 ring-accent'
												: 'cursor-pointer border-border bg-elevated/50 hover:border-border-strong hover:bg-elevated'
									)}
								>
									<span class="flex min-w-0 flex-1 flex-col gap-1">
										<span class="flex flex-wrap items-center justify-between gap-2">
											<span class="font-heading text-sm font-semibold text-fg-primary">{srv.name}</span>
											<span class="flex flex-wrap items-center gap-1">
												{#if alreadyConnected}
													<Tag tone="accent">Already connected</Tag>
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
											checked ? 'border-accent bg-accent-soft/50' : 'border-transparent bg-elevated hover:border-border-strong'
										)}
									>
										<div class="flex min-w-0 items-center gap-2.5">
											<input
												type="radio"
												name="plex-connection-uri"
												value={conn.uri}
												{checked}
												onchange={() => (selectedConnectionUri = conn.uri)}
												class="shrink-0 accent-accent"
											/>
											<span class="truncate font-mono text-xs text-fg-primary" title={conn.uri}>{conn.uri}</span>
										</div>
										<div class="flex shrink-0 items-center gap-1">
											<Tag tone={conn.local ? 'accent' : conn.relay ? 'warning' : 'neutral'}>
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
								{#if !reconnectServer}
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
										autocomplete="url"
										spellcheck="false"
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
		{:else if plexStep === 'libraries'}
			{@render librarySelectionStep(() => void handleProbePlexLibraries(true))}
		{:else if plexStep === 'done' && plexSelectResult}
			<div
				class="animate-panel-in flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center"
			>
				<CheckCircle2 class="animate-icon-pop h-8 w-8 text-success" />
				<div class="max-w-md">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{plexSelectResult.serverName} Connected
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">
						{plexSelectResult.baseUrl} · {plexSelectResult.slug}
					</p>
					<p class="mt-2 text-xs text-fg-secondary text-pretty">
						{#if plexSelectResult.hotReloaded}
							Live monitoring is active — no restart needed.
						{:else}
							Credentials saved.
						{/if}
					</p>
					{@render connectedLibrarySummary(plexSelectResult.excludedLibraryCount)}
					{@render historyImportHandoffNote(plexSelectResult.serverName)}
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
						name="jellyfin-server-url"
						autocomplete="url"
						spellcheck="false"
						required
						placeholder="http://192.168.1.50:8096"
						bind:value={jellyfinUrlInput}
						aria-invalid={jellyfinAttemptedSubmit && !jellyfinUrlInput.trim() ? 'true' : undefined}
						class={cn(
							'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
							jellyfinAttemptedSubmit && !jellyfinUrlInput.trim()
								? 'border-danger focus:border-danger focus:ring-danger/40'
								: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
						)}
					/>
					<span class="text-xs text-fg-muted text-pretty">
						Enter the base URL Miru should use to reach your Jellyfin server (<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">http://</code> or <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://</code>).
					</span>
				</label>

				<div class="flex flex-col gap-3.5 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
					{#if !reconnectServer}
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
							name="jellyfin-external-url"
							autocomplete="url"
							spellcheck="false"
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
							<Loader2 class="h-3 w-3 animate-spin text-accent-hi motion-reduce:animate-none" />
							Waiting for administrator approval…
						</span>
					</div>
					<Tag tone="accent" mono>{remainingJellyfinCountdown}</Tag>
				</div>

				<div class="flex flex-col items-center gap-2.5 rounded-xl border border-border bg-canvas px-4 py-5 text-center">
					<span class="font-heading text-xs font-semibold text-fg-muted">Quick Connect code</span>
					<p
						data-testid="jellyfin-qc-code"
						class="select-all font-mono text-3xl font-bold tracking-[0.28em] tabular-nums text-accent-hi sm:text-4xl"
					>
						{jellyfinCode}
					</p>
					<Button variant="outline" size="sm" onclick={copyJellyfinCode}>
						<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
							<span class="miru-icon-swap-layer" data-active={jellyfinCodeCopied ? 'true' : 'false'}>
								<Check class="h-3.5 w-3.5 text-success" />
							</span>
							<span class="miru-icon-swap-layer" data-active={!jellyfinCodeCopied ? 'true' : 'false'}>
								<Copy class="h-3.5 w-3.5" />
							</span>
						</span>
						<span>{jellyfinCodeCopied ? 'Code Copied' : 'Copy Code'}</span>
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
			<div
				class="animate-panel-in flex flex-col items-center gap-3 rounded-xl bg-danger-soft px-5 py-6 text-center"
			>
				<AlertTriangle class="h-6 w-6 text-danger" />
				<div class="max-w-sm">
					<p class="font-heading text-sm font-semibold text-fg-primary">Jellyfin Authorization Failed</p>
					<p role="alert" class="mt-1 text-xs text-danger text-pretty">
						{jellyfinError ?? 'Failed to connect Jellyfin server.'}
					</p>
				</div>
			</div>
		{:else if jellyfinStep === 'libraries'}
			{@render librarySelectionStep(() => void handleRetryJellyfinLibraryScan())}
		{:else if jellyfinStep === 'saving'}
			<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
				<div class="space-y-1">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						Saving encrypted credentials &amp; reloading…
					</p>
					<p class="text-xs text-fg-muted">
						Applying server configuration, library exclusions, and live telemetry.
					</p>
				</div>
			</div>
		{:else if jellyfinStep === 'done' && jellyfinConnectResult}
			<div
				class="animate-panel-in flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center"
			>
				<CheckCircle2 class="animate-icon-pop h-8 w-8 text-success" />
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
							Live monitoring is active — no restart needed.
						{:else}
							Credentials saved.
						{/if}
					</p>
					{@render connectedLibrarySummary(jellyfinConnectResult.excludedLibraryCount ?? undefined)}
					{@render historyImportHandoffNote(jellyfinConnectResult.serverName ?? jellyfinServerName)}
				</div>
			</div>
		{/if}
	{:else if activeFlow === 'manual'}
		{#if manualStep === 'probing'}
			{@render libraryScanningSkeleton(
				manualSupportsLibraries
					? `Verifying ${providerLabel(selectedProvider)} credentials & scanning libraries…`
					: `Verifying ${providerLabel(selectedProvider)} credentials…`,
				manualSupportsLibraries
					? 'Checking server health and discovering available library sections.'
					: 'Checking server reachability and authenticating credentials.'
			)}
		{:else if manualStep === 'libraries'}
			{@render librarySelectionStep(() => void handleManualProbeSubmit(undefined, true))}
		{:else if manualStep === 'submitting'}
			<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
				<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
				<div class="space-y-1">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						Saving {providerLabel(selectedProvider)} server connection…
					</p>
					<p class="text-xs text-fg-muted">
						{manualSupportsLibraries
							? 'Encrypting credentials, saving library exclusions, and activating live monitoring.'
							: 'Encrypting credentials and activating live monitoring.'}
					</p>
				</div>
			</div>
		{:else if manualStep === 'done' && manualResult}
			<div
				class="animate-panel-in flex flex-col items-center gap-3 rounded-xl bg-success-soft px-5 py-6 text-center"
			>
				<CheckCircle2 class="animate-icon-pop h-8 w-8 text-success" />
				<div class="max-w-md">
					<p class="font-heading text-sm font-semibold text-fg-primary">
						{manualResult.serverName} Connected
					</p>
					<p class="mt-1 font-mono text-xs text-fg-secondary">
						{manualResult.baseUrl} · {manualResult.slug}
					</p>
					<p class="mt-2 text-xs text-fg-secondary text-pretty">
						{#if manualResult.hotReloaded}
							Live monitoring is active — no restart needed.
						{:else}
							Credentials saved encrypted at rest.
						{/if}
					</p>
					{@render connectedLibrarySummary(manualResult.excludedLibraryCount)}
					{@render historyImportHandoffNote(manualResult.serverName)}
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
						name="server-base-url"
						autocomplete="url"
						spellcheck="false"
						data-1p-ignore
						data-lpignore="true"
						data-bwignore="true"
						required
						placeholder={manualPlaceholders.url}
						bind:value={manualUrlInput}
						aria-invalid={manualAttemptedSubmit && !manualUrlInput.trim() ? 'true' : undefined}
						class={cn(
							'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
							manualAttemptedSubmit && !manualUrlInput.trim()
								? 'border-danger focus:border-danger focus:ring-danger/40'
								: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
						)}
					/>
					<span class="text-xs text-fg-muted text-pretty">
						Direct HTTP/HTTPS address Miru uses to reach the server.
					</span>
				</label>

				{#if selectedProviderDescriptor.authMethods.length > 1}
					<div class="flex flex-col gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Authentication Method</span>
						<SegmentedControl
							options={manualAuthOptions}
							value={manualAuthMethod}
							onchange={(next) => {
								manualAuthMethod = next;
								manualShowToken = false;
								manualError = null;
								manualAttemptedSubmit = false;
							}}
							label="Authentication method"
							fullWidth
							size="md"
							surface="canvas"
							mobileTouchTarget
						/>
						{#if manualAuthTip}
							<div
								data-testid="auth-method-tip"
								class={cn(
									'flex items-start gap-2 rounded-lg border px-3 py-2 text-xs leading-relaxed text-fg-secondary transition-colors duration-150',
									manualAuthTip.recommended
										? 'border-accent/30 bg-accent-soft/35'
										: 'border-border/70 bg-elevated/60'
								)}
							>
								<Info
									aria-hidden="true"
									class={cn(
										'mt-0.5 h-3.5 w-3.5 shrink-0',
										manualAuthTip.recommended ? 'text-accent-hi' : 'text-fg-muted'
									)}
								/>
								<p class="min-w-0 text-pretty">
									{#if manualAuthTip.recommended}
										<span class="font-semibold text-fg-primary">Recommended.</span>{' '}
									{/if}
									{manualAuthTip.text}
								</p>
							</div>
						{/if}
					</div>
				{/if}

				{#if manualAuthMethod === 'USERNAME_PASSWORD'}
					<div class="flex flex-col gap-1">
						<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
							<label class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Username
								</span>
								<input
									id="manual-server-username-input"
									type="text"
									name="server-username"
									required
									autocomplete="username"
									placeholder="Enter username"
									bind:value={manualUsernameInput}
									aria-invalid={manualAttemptedSubmit && !manualUsernameInput.trim() ? 'true' : undefined}
									class={cn(
										'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
										manualAttemptedSubmit && !manualUsernameInput.trim()
											? 'border-danger focus:border-danger focus:ring-danger/40'
											: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
									)}
								/>
							</label>

							<div class="flex flex-col gap-1">
								<label for="manual-server-password-input" class="font-heading text-xs font-semibold text-fg-primary">
									Password
								</label>
								<div class="relative">
									<input
										id="manual-server-password-input"
										type={manualShowToken ? 'text' : 'password'}
										name="server-password"
										required
										autocomplete="current-password"
										placeholder="Enter password"
										bind:value={manualPasswordInput}
										aria-invalid={manualAttemptedSubmit && manualPasswordInput.length === 0 ? 'true' : undefined}
										class={cn(
											'w-full rounded-lg border bg-canvas py-2 pr-11 pl-3 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
											manualAttemptedSubmit && manualPasswordInput.length === 0
												? 'border-danger focus:border-danger focus:ring-danger/40'
												: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
										)}
									/>
									<button
										type="button"
										aria-label={manualShowToken ? 'Hide password' : 'Show password'}
										aria-pressed={manualShowToken}
										onclick={() => (manualShowToken = !manualShowToken)}
										class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
									>
										<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
											<span class="miru-icon-swap-layer" data-active={manualShowToken ? 'true' : 'false'}>
												<EyeOff class="h-4 w-4" />
											</span>
											<span class="miru-icon-swap-layer" data-active={!manualShowToken ? 'true' : 'false'}>
												<Eye class="h-4 w-4" />
											</span>
										</span>
									</button>
								</div>
							</div>
						</div>
						<span class="text-xs text-fg-muted text-pretty">
							Encrypted with AES-256-GCM at rest and never logged.
						</span>
					</div>
				{:else}
					<div class="flex flex-col gap-1">
						<label for="manual-server-token-input" class="font-heading text-xs font-semibold text-fg-primary">
							{selectedProvider === 'plex'
								? 'Plex Token (X-Plex-Token)'
								: selectedProvider === 'silo'
									? 'Silo API Key'
									: selectedProvider === 'jellyfin'
										? 'Jellyfin API Key'
										: selectedProvider === 'navidrome'
											? 'Navidrome API Key'
											: selectedProvider === 'opensubsonic'
												? 'OpenSubsonic API Key'
												: `${providerLabel(selectedProvider)} API Key / Token`}
						</label>
						<div class="relative">
							<input
								id="manual-server-token-input"
								type={manualShowToken ? 'text' : 'password'}
								name="server-api-token"
								required
								autocomplete="off"
								spellcheck="false"
								data-1p-ignore
								data-lpignore="true"
								data-bwignore="true"
								placeholder={selectedProvider === 'plex'
									? 'Paste X-Plex-Token'
									: selectedProvider === 'silo'
										? 'Paste Silo API key (sa_…)'
										: selectedProvider === 'jellyfin'
											? 'Paste Jellyfin administrator API key'
											: selectedProvider === 'navidrome'
												? 'Paste Navidrome API key'
												: selectedProvider === 'opensubsonic'
													? 'Paste OpenSubsonic API key'
													: `Paste ${providerLabel(selectedProvider)} API key or token`}
								bind:value={manualTokenInput}
								aria-invalid={manualAttemptedSubmit && !manualTokenInput.trim() ? 'true' : undefined}
								class={cn(
									'w-full rounded-lg border bg-canvas py-2 pr-11 pl-3 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
									manualAttemptedSubmit && !manualTokenInput.trim()
										? 'border-danger focus:border-danger focus:ring-danger/40'
										: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
								)}
							/>
							<button
								type="button"
								aria-label={manualShowToken ? 'Hide credential' : 'Show credential'}
								aria-pressed={manualShowToken}
								onclick={() => (manualShowToken = !manualShowToken)}
								class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
							>
								<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
									<span class="miru-icon-swap-layer" data-active={manualShowToken ? 'true' : 'false'}>
										<EyeOff class="h-4 w-4" />
									</span>
									<span class="miru-icon-swap-layer" data-active={!manualShowToken ? 'true' : 'false'}>
										<Eye class="h-4 w-4" />
									</span>
								</span>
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
								Encrypted with AES-256-GCM at rest and never logged.
							{/if}
						</span>
					</div>
				{/if}

				<div class="flex flex-col gap-4 border-t border-border pt-4">
					<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
					{#if !reconnectServer}
						<div class="grid grid-cols-1 gap-4 sm:grid-cols-2">
							<label class="flex flex-col gap-1">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
								</span>
								<input
									id="manual-server-slug-input"
									type="text"
									name="server-slug"
									autocomplete="off"
									spellcheck="false"
									placeholder={manualPlaceholders.slug}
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
									name="server-display-name"
									autocomplete="off"
									placeholder="Defaults to server name"
									bind:value={manualNameInput}
									class="rounded-lg border border-input-border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
								/>
								<span class="text-xs text-fg-muted">Overrides upstream server name.</span>
							</label>
						</div>
					{/if}

					<label class="flex flex-col gap-1">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							External URL <span class="font-normal text-fg-muted">(optional)</span>
						</span>
						<input
							id="manual-server-external-url-input"
							type="url"
							name="server-external-url"
							autocomplete="url"
							spellcheck="false"
							data-1p-ignore
							data-lpignore="true"
							data-bwignore="true"
							placeholder={manualPlaceholders.externalUrl}
							bind:value={manualExternalUrlInput}
							class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
						/>
						<span class="text-xs text-fg-muted text-pretty">
							{#if selectedProviderDescriptor.capabilities.supportsDeepLinks}
								Browser-reachable URL used for &ldquo;Open in {providerLabel(selectedProvider)}&rdquo; links and webhooks.
							{:else}
								Optional browser-reachable URL used for server links and outbound webhooks.
							{/if}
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
				<div class="flex flex-wrap items-center gap-2">
					{#if !isReconnecting}
						<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
					{/if}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
				</div>
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Cancel
				</Button>
			{:else if plexStep === 'expired'}
				<div class="flex flex-wrap items-center gap-2">
					{#if !isReconnecting}
						<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
					{/if}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
				</div>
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
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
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
							Continue to Libraries
						</Button>
					</div>
				{/if}
			{:else if plexStep === 'libraries'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={libraryRescanning}
					onclick={() => {
						plexError = null;
						plexStep = 'select';
					}}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Back
				</Button>
				{#if !probedLibrariesUnavailable && probedLibraries.length > 0}
					<span class="hidden text-xs text-fg-muted tabular-nums sm:inline">
						{monitoredLibraryCount} monitored · {excludedLibraryCount} excluded
					</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={libraryRescanning}
						onclick={() => handleClose(false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={libraryRescanning}>
						{isReconnecting ? 'Reconnect Server' : 'Save & Connect Server'}
					</Button>
				</div>
			{:else if plexStep === 'done'}
				{@render doneFooterActions(plexSelectResult?.slug ?? plexSelectResult?.serverId)}
			{:else}
				{#if plexStep === 'starting'}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use manual token instead
					</Button>
				{:else}
					<span class="text-xs text-fg-muted">
						{plexStep === 'scanning-libraries' ? 'Scanning libraries…' : 'Please wait…'}
					</span>
				{/if}
				<Button
					type="button"
					variant="ghost"
					size="sm"
					disabled={plexStep === 'saving' || plexStep === 'scanning-libraries'}
					onclick={() => handleClose(false)}
					class="ml-auto"
				>
					Cancel
				</Button>
			{/if}
		{:else if activeFlow === 'jellyfin-qc'}
			{#if jellyfinStep === 'url'}
				<div class="flex flex-wrap items-center gap-2">
					{#if !isReconnecting}
						<Button type="button" variant="outline" size="sm" onclick={returnToChoice}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
					{/if}
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use API key instead
					</Button>
				</div>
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
				<div class="flex flex-wrap items-center gap-2">
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => {
							cancelPendingJellyfinAttempt();
							invalidateJellyfinFlow();
							jellyfinError = null;
							jellyfinStep = 'url';
						}}
					>
						<ArrowLeft class="h-3.5 w-3.5" />
						Change URL
					</Button>
					<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
						<KeyRound class="h-3.5 w-3.5" />
						Use API key instead
					</Button>
				</div>
				<Button type="button" variant="ghost" size="sm" onclick={() => handleClose(false)} class="ml-auto">
					Cancel
				</Button>
			{:else if jellyfinStep === 'libraries'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={libraryRescanning}
					onclick={() => {
						cancelPendingJellyfinAttempt();
						invalidateJellyfinFlow();
						resetProbedLibraryState();
						jellyfinError = null;
						jellyfinStep = 'url';
					}}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Change URL
				</Button>
				{#if !probedLibrariesUnavailable && probedLibraries.length > 0}
					<span class="hidden text-xs text-fg-muted tabular-nums sm:inline">
						{monitoredLibraryCount} monitored · {excludedLibraryCount} excluded
					</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={libraryRescanning}
						onclick={() => handleClose(false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={libraryRescanning}>
						{isReconnecting ? 'Reconnect Server' : 'Save & Connect Server'}
					</Button>
				</div>
			{:else if jellyfinStep === 'expired'}
				<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
					<KeyRound class="h-3.5 w-3.5" />
					Use API key instead
				</Button>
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
				<Button type="button" variant="outline" size="sm" onclick={switchToManualConnect}>
					<KeyRound class="h-3.5 w-3.5" />
					Use API key instead
				</Button>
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
				{@render doneFooterActions(jellyfinConnectResult?.slug ?? jellyfinConnectResult?.serverId)}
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
						disabled={!manualUrlInput.trim() || manualCredentialsMissing || Boolean(manualSlugError)}
					>
						<Link2 class="h-3.5 w-3.5" />
						{manualSupportsLibraries
							? 'Continue to Libraries'
							: isReconnecting
								? 'Reconnect Server'
								: 'Save & Connect Server'}
					</Button>
				</div>
			{:else if manualStep === 'libraries'}
				<Button
					type="button"
					variant="outline"
					size="sm"
					disabled={libraryRescanning}
					onclick={() => {
						manualError = null;
						manualStep = 'form';
					}}
				>
					<ArrowLeft class="h-3.5 w-3.5" />
					Back
				</Button>
				{#if !probedLibrariesUnavailable && probedLibraries.length > 0}
					<span class="hidden text-xs text-fg-muted tabular-nums sm:inline">
						{monitoredLibraryCount} monitored · {excludedLibraryCount} excluded
					</span>
				{/if}
				<div class="ml-auto flex items-center gap-2">
					<Button
						type="button"
						variant="ghost"
						size="sm"
						disabled={libraryRescanning}
						onclick={() => handleClose(false)}
					>
						Cancel
					</Button>
					<Button type="submit" variant="primary" size="sm" disabled={libraryRescanning}>
						{isReconnecting ? 'Reconnect Server' : 'Save & Connect Server'}
					</Button>
				</div>
			{:else if manualStep === 'done'}
				{@render doneFooterActions(manualResult?.slug ?? manualResult?.serverId)}
			{:else}
				<span class="text-xs text-fg-muted">
					{manualStep === 'probing'
						? manualSupportsLibraries
							? 'Scanning libraries…'
							: 'Verifying connection…'
						: 'Saving connection…'}
				</span>
				<Button type="button" variant="ghost" size="sm" disabled class="ml-auto">
					Cancel
				</Button>
			{/if}
		{/if}
	{/snippet}
</Modal>
