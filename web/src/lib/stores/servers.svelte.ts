import { api } from '$api/client';
import type { MediaServerCapabilitiesDto, MediaServerSummaryDto } from '$api/types';
import { formatDisambiguatedServerName } from '$lib/serverLabels';

/** How often the shell refreshes server status while the app is visible */
export const SERVER_STATUS_POLL_INTERVAL_MS = 30_000;

function sameCapabilities(
	a: MediaServerCapabilitiesDto | undefined,
	b: MediaServerCapabilitiesDto | undefined
): boolean {
	if (a === b) return true;
	if (!a || !b) return false;
	if (
		a.supportsLibraries !== b.supportsLibraries ||
		a.supportsLibraryAccess !== b.supportsLibraryAccess ||
		a.supportsUserRoster !== b.supportsUserRoster ||
		a.supportsTermination !== b.supportsTermination ||
		a.supportsRealtime !== b.supportsRealtime ||
		a.supportsDeepLinks !== b.supportsDeepLinks ||
		a.supportsMediaChildren !== b.supportsMediaChildren ||
		a.supportsMediaDetails !== b.supportsMediaDetails ||
		a.supportsPlaybackProgress !== b.supportsPlaybackProgress ||
		a.supportsUserIdentity !== b.supportsUserIdentity ||
		a.historyExportMode !== b.historyExportMode ||
		a.supportedMediaTypes.length !== b.supportedMediaTypes.length
	) {
		return false;
	}
	for (let i = 0; i < a.supportedMediaTypes.length; i++) {
		if (a.supportedMediaTypes[i] !== b.supportedMediaTypes[i]) return false;
	}
	return true;
}

function sameServerSummary(a: MediaServerSummaryDto, b: MediaServerSummaryDto): boolean {
	return (
		a.id === b.id &&
		a.slug === b.slug &&
		a.name === b.name &&
		a.serverType === b.serverType &&
		a.configured === b.configured &&
		a.reachable === b.reachable &&
		a.websocketEnabled === b.websocketEnabled &&
		a.websocketState === b.websocketState &&
		a.externalUrl === b.externalUrl &&
		sameCapabilities(a.capabilities, b.capabilities)
	);
}

function sameServerList(
	prev: ReadonlyArray<MediaServerSummaryDto>,
	next: ReadonlyArray<MediaServerSummaryDto>
): boolean {
	if (prev === next) return true;
	if (prev.length !== next.length) return false;
	for (let i = 0; i < prev.length; i++) {
		if (!sameServerSummary(prev[i], next[i])) return false;
	}
	return true;
}

/** Fallback capability hints used only when a stream/play renders before `/api/v1/servers` resolves. */
const FALLBACK_CAPS_BY_TYPE: Record<
	string,
	Partial<
		Pick<
			MediaServerCapabilitiesDto,
			| 'supportsTermination'
			| 'supportsLibraries'
			| 'supportsRealtime'
			| 'supportsMediaDetails'
			| 'supportsPlaybackProgress'
			| 'supportsUserIdentity'
		>
	>
> = {
	navidrome: {
		supportsTermination: false,
		supportsPlaybackProgress: false
	},
	opensubsonic: {
		supportsTermination: false,
		supportsPlaybackProgress: false
	},
	dispatcharr: {
		supportsTermination: false,
		supportsLibraries: false,
		supportsRealtime: false,
		supportsMediaDetails: false,
		supportsPlaybackProgress: false,
		supportsUserIdentity: false
	},
	nodecasttv: {
		supportsTermination: false,
		supportsLibraries: false,
		supportsRealtime: false,
		supportsMediaDetails: false,
		supportsPlaybackProgress: false,
		supportsUserIdentity: false
	}
};

function fallbackCapability(
	serverType: string | null | undefined,
	key: keyof (typeof FALLBACK_CAPS_BY_TYPE)[string]
): boolean {
	const type = serverType?.trim().toLowerCase();
	if (!type) return true;
	return FALLBACK_CAPS_BY_TYPE[type]?.[key] ?? true;
}

export class ServersStore {
	servers = $state.raw<MediaServerSummaryDto[]>([]);
	loading = $state(false);
	loaded = $state(false);
	/** True when the last refresh failed, so the loaded statuses may be out of date */
	stale = $state(false);

	readonly serversById = $derived.by(() => {
		const map = new Map<string, MediaServerSummaryDto>();
		for (const server of this.servers) {
			map.set(server.id, server);
		}
		return map;
	});
	readonly disambiguatedNamesById = $derived.by(() => {
		const map = new Map<string, string>();
		for (const server of this.servers) {
			map.set(server.id, formatDisambiguatedServerName(server, this.servers));
		}
		return map;
	});
	readonly configuredServers = $derived(this.servers.filter((server) => server.configured));
	readonly libraryServers = $derived(
		this.servers.filter((server) => server.capabilities?.supportsLibraries ?? true)
	);
	readonly configuredLibraryServers = $derived(
		this.configuredServers.filter((server) => server.capabilities?.supportsLibraries ?? true)
	);
	readonly userIdentityServers = $derived(
		this.servers.filter((server) => server.capabilities?.supportsUserIdentity ?? true)
	);
	readonly hasMultipleServers = $derived(this.configuredServers.length > 1);
	readonly allOffline = $derived(
		!this.stale &&
			this.configuredServers.length > 0 &&
			this.configuredServers.every((server) => !server.reachable)
	);
	readonly hasPartialOutage = $derived(
		!this.stale &&
			this.configuredServers.length > 1 &&
			this.configuredServers.some((server) => !server.reachable) &&
			!this.allOffline
	);

	private inflight: Promise<void> | null = null;
	/** Bumped by reset() so a request that finishes after a reset is ignored */
	private generation = 0;
	/** Monotonic write counter so an older in-flight GET cannot overwrite a newer SSE push */
	private version = 0;
	private pollTimer: ReturnType<typeof setInterval> | null = null;
	private visibilityHandler: (() => void) | null = null;

	byId(serverId: string | null | undefined): MediaServerSummaryDto | null {
		const id = serverId?.trim();
		if (!id) return null;
		return this.serversById.get(id) ?? null;
	}

	isDisconnected(serverId: string | null | undefined): boolean {
		const srv = this.byId(serverId);
		return srv !== null && !srv.configured;
	}

	supportsTermination(serverId: string | null | undefined, serverType?: string | null): boolean {
		const srv = this.byId(serverId);
		if (srv?.capabilities) return srv.capabilities.supportsTermination;
		return fallbackCapability(serverType, 'supportsTermination');
	}

	supportsLibraries(serverId: string | null | undefined, serverType?: string | null): boolean {
		const srv = this.byId(serverId);
		if (srv?.capabilities) return srv.capabilities.supportsLibraries;
		return fallbackCapability(serverType, 'supportsLibraries');
	}

	supportsRealtime(serverId: string | null | undefined, serverType?: string | null): boolean {
		const srv = this.byId(serverId);
		if (srv?.capabilities) return srv.capabilities.supportsRealtime;
		return fallbackCapability(serverType, 'supportsRealtime');
	}

	supportsMediaDetails(serverId: string | null | undefined, serverType?: string | null): boolean {
		const srv = this.byId(serverId);
		if (srv?.capabilities) return srv.capabilities.supportsMediaDetails;
		return fallbackCapability(serverType, 'supportsMediaDetails');
	}

	supportsPlaybackProgress(serverId: string | null | undefined, serverType?: string | null): boolean {
		const srv = this.byId(serverId);
		if (srv?.capabilities) return srv.capabilities.supportsPlaybackProgress;
		return fallbackCapability(serverType, 'supportsPlaybackProgress');
	}

	supportsUserIdentity(serverId: string | null | undefined, serverType?: string | null): boolean {
		const srv = this.byId(serverId);
		if (srv?.capabilities) return srv.capabilities.supportsUserIdentity;
		return fallbackCapability(serverType, 'supportsUserIdentity');
	}

	/** Applies an authoritative server status snapshot pushed over SSE, superseding older in-flight polls. */
	applyServers(servers: MediaServerSummaryDto[]): void {
		this.version += 1;
		if (!sameServerList(this.servers, servers)) {
			this.servers = servers;
		}
		this.loaded = true;
		this.stale = false;
	}

	async refresh(force = false): Promise<void> {
		if (!force && this.loaded) return;
		if (this.inflight) return this.inflight;

		const generation = this.generation;
		const requestVersion = ++this.version;
		this.loading = true;
		this.inflight = (async () => {
			try {
				const res = await api.GET('/api/v1/servers');
				if (generation !== this.generation || requestVersion !== this.version) return;
				if (res.data && Array.isArray(res.data.servers)) {
					if (!sameServerList(this.servers, res.data.servers)) {
						this.servers = res.data.servers;
					}
					this.loaded = true;
					this.stale = false;
				} else if (this.loaded) {
					this.stale = true;
				}
			} catch {
				// Best-effort metadata fetch; keep existing state but flag it as possibly outdated
				if (generation === this.generation && requestVersion === this.version && this.loaded) {
					this.stale = true;
				}
			} finally {
				if (generation === this.generation) {
					this.loading = false;
					this.inflight = null;
				}
			}
		})();

		return this.inflight;
	}

	/**
	 * Keeps the server list and statuses fresh while the app is open. Polling pauses while the
	 * tab is hidden or while [shouldPoll] returns `false` (e.g. when live SSE is delivering
	 * `server_status` events), and refreshes when the tab becomes visible again. Calling it again is a no-op.
	 */
	startPolling(intervalMs = SERVER_STATUS_POLL_INTERVAL_MS, shouldPoll: () => boolean = () => true): void {
		if (this.pollTimer || typeof window === 'undefined') return;

		this.pollTimer = setInterval(() => {
			if (typeof document !== 'undefined' && document.visibilityState === 'hidden') return;
			if (!shouldPoll()) return;
			void this.refresh(true);
		}, intervalMs);

		if (typeof document !== 'undefined') {
			const handler = () => {
				if (document.visibilityState === 'visible' && shouldPoll()) void this.refresh(true);
			};
			document.addEventListener('visibilitychange', handler);
			this.visibilityHandler = handler;
		}
	}

	stopPolling(): void {
		if (this.pollTimer) {
			clearInterval(this.pollTimer);
			this.pollTimer = null;
		}
		if (this.visibilityHandler && typeof document !== 'undefined') {
			document.removeEventListener('visibilitychange', this.visibilityHandler);
		}
		this.visibilityHandler = null;
	}

	get polling(): boolean {
		return this.pollTimer !== null;
	}

	reset(): void {
		this.stopPolling();
		this.generation += 1;
		this.version += 1;
		this.servers = [];
		this.loading = false;
		this.loaded = false;
		this.stale = false;
		this.inflight = null;
	}
}

export const serversStore = new ServersStore();
