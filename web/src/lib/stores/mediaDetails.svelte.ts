import { api, MiruApiError, unwrap } from '$api/client';
import type { MediaDetailsResponse } from '$api/types';

export type MediaDetailsFetcher = (ratingKey: string, serverId?: string | null) => Promise<MediaDetailsResponse>;

export interface MediaDetailsOpenOptions {
	preferSeries?: boolean;
	serverId?: string | null;
	/** Availability hint from Miru's synced library cache (`false` = known removed, `null`/undefined = unknown). */
	mediaAvailable?: boolean | null;
	/** Display title for the unavailable popover and history filter link. */
	title?: string | null;
	/** Display server name for the unavailable popover copy. */
	serverName?: string | null;
	/** Trigger element used to anchor the lightweight unavailable popover when still connected. */
	anchorEl?: HTMLElement | null;
	/** Bypass proactive availability suppression to fetch archived Miru stats in the modal. */
	forceFetch?: boolean;
}

export interface MediaUnavailableState {
	ratingKey: string;
	serverId: string | null;
	title: string | null;
	serverName: string | null;
	anchorEl: HTMLElement | null;
	preferSeries: boolean;
	/** True when Miru has recorded history for this item so the user can still inspect archived stats. */
	canViewRecordedStats: boolean;
}

async function defaultFetchMediaDetails(
	ratingKey: string,
	serverId?: string | null
): Promise<MediaDetailsResponse> {
	const normalizedServerId = serverId?.trim() || undefined;
	return unwrap(
		await api.GET('/api/v1/media/{ratingKey}', {
			params: {
				path: { ratingKey },
				...(normalizedServerId ? { query: { serverId: normalizedServerId } } : {})
			}
		})
	);
}

export class MediaDetailsModalStore {
	isOpen = $state(false);
	ratingKey = $state<string | null>(null);
	serverId = $state<string | null>(null);
	loading = $state(false);
	error = $state<string | null>(null);
	data = $state<MediaDetailsResponse | null>(null);
	unavailable = $state<MediaUnavailableState | null>(null);

	private requestToken = 0;
	private readonly missingKeys = new Set<string>();
	private readonly fetcher: MediaDetailsFetcher;

	constructor(fetcher: MediaDetailsFetcher = defaultFetchMediaDetails) {
		this.fetcher = fetcher;
	}

	private cacheKey(ratingKey: string, serverId: string | null): string {
		return `${serverId ?? ''}:${ratingKey}`;
	}

	async open(ratingKey: string, options?: MediaDetailsOpenOptions): Promise<void> {
		const trimmed = ratingKey.trim();
		if (!trimmed) return;

		const requestedServerId = options?.serverId?.trim() || null;
		const normalizedTitle = options?.title?.trim() || null;
		const normalizedServerName = options?.serverName?.trim() || null;
		const key = this.cacheKey(trimmed, requestedServerId);
		const isCachedNotFound = this.missingKeys.has(key);
		const isKnownUnavailable = options?.mediaAvailable === false;

		if (!options?.forceFetch && (isKnownUnavailable || isCachedNotFound)) {
			this.requestToken++;
			this.isOpen = false;
			this.ratingKey = trimmed;
			this.serverId = requestedServerId;
			this.loading = false;
			this.error = null;
			this.data = null;
			this.unavailable = {
				ratingKey: trimmed,
				serverId: requestedServerId,
				title: normalizedTitle,
				serverName: normalizedServerName,
				anchorEl: options?.anchorEl ?? null,
				preferSeries: Boolean(options?.preferSeries),
				canViewRecordedStats: !isCachedNotFound
			};
			return;
		}

		const token = ++this.requestToken;
		this.unavailable = null;
		this.isOpen = true;
		this.ratingKey = trimmed;
		this.serverId = requestedServerId;
		this.loading = true;
		this.error = null;
		this.data = null;

		try {
			const response = await this.fetcher(trimmed, requestedServerId);
			if (token !== this.requestToken) return;
			const resolvedServerId = response.serverId?.trim() || requestedServerId;
			const seriesKey = response.series?.ratingKey?.trim();
			if (
				options?.preferSeries &&
				!response.removedFromServer &&
				response.mediaType !== 'show' &&
				seriesKey &&
				seriesKey !== response.ratingKey
			) {
				try {
					const seriesResponse = await this.fetcher(seriesKey, resolvedServerId);
					if (token !== this.requestToken) return;
					this.ratingKey = seriesResponse.ratingKey;
					this.serverId = seriesResponse.serverId?.trim() || resolvedServerId;
					this.data = seriesResponse;
				} catch {
					if (token !== this.requestToken) return;
					this.serverId = resolvedServerId;
					this.data = response;
				}
			} else {
				this.serverId = resolvedServerId;
				this.data = response;
			}
		} catch (err) {
			if (token !== this.requestToken) return;
			if (err instanceof MiruApiError && err.status === 404) {
				this.missingKeys.add(key);
				this.isOpen = false;
				this.error = null;
				this.data = null;
				this.unavailable = {
					ratingKey: trimmed,
					serverId: requestedServerId,
					title: normalizedTitle,
					serverName: normalizedServerName,
					anchorEl: options?.anchorEl ?? null,
					preferSeries: Boolean(options?.preferSeries),
					canViewRecordedStats: false
				};
				return;
			}
			if (err instanceof MiruApiError) {
				this.error = err.detail;
			} else if (err instanceof Error && err.message.trim().length > 0) {
				this.error = err.message;
			} else {
				this.error = 'Failed to load media details';
			}
		} finally {
			if (token === this.requestToken) {
				this.loading = false;
			}
		}
	}

	dismissUnavailable(): void {
		this.unavailable = null;
	}

	close(): void {
		this.requestToken++;
		this.isOpen = false;
		this.loading = false;
		this.error = null;
		this.unavailable = null;
	}

	clearMissingCache(): void {
		this.missingKeys.clear();
	}
}

export const mediaDetailsModal = new MediaDetailsModalStore();
