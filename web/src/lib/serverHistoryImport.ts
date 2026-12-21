import { api, MiruApiError, unwrap } from './api/client';
import type {
	AdminServerStatusDto,
	LibrarySyncResponse,
	ServerHistoryImportJobResponse,
	ServerHistoryPreflightResponse,
	StartServerHistoryImportRequest
} from './api/types';

export interface PollServerHistoryImportJobOptions {
	serverRef: string;
	jobId: string;
	onProgress?: (job: ServerHistoryImportJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

export interface FormatServerHistoryErrorOptions {
	serverType?: string | null;
	isPreflight?: boolean;
}

const DEFAULT_MAX_TRANSIENT_POLL_RETRIES = 5;
const TRANSIENT_POLL_STATUSES = new Set([502, 503, 504]);

function isTransientPollError(err: unknown): boolean {
	if (err instanceof Error && err.name === 'AbortError') return false;
	if (err instanceof MiruApiError) return TRANSIENT_POLL_STATUSES.has(err.status);
	return true;
}

function createAbortError(): Error {
	if (typeof DOMException !== 'undefined') {
		return new DOMException('The operation was aborted.', 'AbortError');
	}
	const err = new Error('The operation was aborted.');
	err.name = 'AbortError';
	return err;
}

function throwIfAborted(signal?: AbortSignal): void {
	if (signal?.aborted) {
		throw createAbortError();
	}
}

function abortableDelay(ms: number, signal?: AbortSignal): Promise<void> {
	if (ms <= 0) {
		throwIfAborted(signal);
		return Promise.resolve();
	}
	return new Promise((resolve, reject) => {
		if (signal?.aborted) {
			reject(createAbortError());
			return;
		}
		const timer = setTimeout(() => {
			signal?.removeEventListener('abort', onAbort);
			resolve();
		}, ms);
		const onAbort = () => {
			clearTimeout(timer);
			reject(createAbortError());
		};
		signal?.addEventListener('abort', onAbort, { once: true });
	});
}

/** Returns true when a server is connected/configured and advertises native watch-history export. */
export function isHistoryExportEligible(
	server: Pick<AdminServerStatusDto, 'id' | 'configured' | 'capabilities'>
): boolean {
	return Boolean(server.id && server.configured && server.capabilities?.historyExportMode !== 'NONE');
}

/** Preferred stable server reference (`slug` when present, otherwise UUID `id`). */
export function serverHistoryRef(server: Pick<AdminServerStatusDto, 'id' | 'slug'>): string {
	return server.slug?.trim() || server.id?.trim() || '';
}

/** Formats user-facing actionable error copy for preflight and job failures per ADR-004 §6.4. */
export function formatServerHistoryError(
	err: unknown,
	serverName?: string,
	options?: FormatServerHistoryErrorOptions
): string {
	const name = serverName?.trim() || 'this server';
	const normalizedServerType = options?.serverType?.trim().toLowerCase() || null;
	if (err instanceof MiruApiError) {
		const lowerDetail = err.detail.toLowerCase();
		if (err.status === 409) {
			if (lowerDetail.includes('already running')) {
				return 'Another history import is already running. Wait for it to finish or cancel it before starting a new one.';
			}
			return err.detail;
		}
		if (err.status === 503) {
			if (options?.isPreflight && err.detail.trim() && err.detail !== 'Service Unavailable') {
				return err.detail;
			}
			return 'History imports run on the active Miru leader node. Retry in a moment.';
		}
		const looksLikeForbidden =
			err.status === 403 ||
			err.detail.includes('403') ||
			lowerDetail.includes('admin:monitor:read') ||
			lowerDetail.includes('denied access');
		if (looksLikeForbidden) {
			const isSiloError =
				normalizedServerType === 'silo' ||
				(normalizedServerType === null &&
					(lowerDetail.includes('admin:monitor:read') ||
						lowerDetail.includes('silo') ||
						err.detail.includes('403') ||
						lowerDetail.includes('denied access')));
			if (isSiloError) {
				return 'Silo denied access to watch history. Your API key may lack history read permission — update the key in Silo and reconnect this server.';
			}
			return err.detail?.trim()
				? err.detail
				: `${name} denied access to watch history. Verify your credentials have admin permission and reconnect this server.`;
		}
		if (err.status === 502) {
			const detail = err.detail?.trim();
			return detail && detail !== 'Bad Gateway'
				? detail
				: `Could not reach ${name}. Verify the server is online in Admin → Servers, then try again.`;
		}
		return err.detail;
	}
	return `Could not reach ${name}. Verify the server is online in Admin → Servers, then try again.`;
}

/** Inspects pre-flight readiness (fidelity, deep sync, excluded libraries, unlinked users) for a server. */
export async function inspectServerHistoryPreflight(
	serverRef: string,
	signal?: AbortSignal
): Promise<ServerHistoryPreflightResponse> {
	return unwrap(
		await api.GET('/api/v1/admin/imports/servers/{serverRef}/preflight', {
			params: { path: { serverRef } },
			signal
		})
	);
}

/** Triggers a deep library sync for a single server so external GUIDs and durations populate `media_items_cache`. */
export async function triggerServerDeepLibrarySync(
	serverId: string,
	signal?: AbortSignal
): Promise<LibrarySyncResponse> {
	return unwrap(
		await api.POST('/api/v1/libraries/sync', {
			params: { query: { deep: true, serverId } },
			signal
		})
	);
}

/** Starts an asynchronous native media server watch-history import (or dry-run preview) job. */
export async function startServerHistoryImportJob(
	serverRef: string,
	body: StartServerHistoryImportRequest,
	signal?: AbortSignal
): Promise<ServerHistoryImportJobResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/servers/{serverRef}/jobs', {
			params: { path: { serverRef } },
			body,
			signal
		})
	);
}

/** Best-effort cancels an active native server history import job or evicts a finished snapshot. */
export async function cancelServerHistoryImportJob(serverRef: string, jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}', {
			params: { path: { serverRef, jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Polls `GET /api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}` until `COMPLETED` or `FAILED`. */
export async function pollServerHistoryImportJob({
	serverRef,
	jobId,
	onProgress,
	signal,
	intervalMs = 1000,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollServerHistoryImportJobOptions): Promise<ServerHistoryImportJobResponse> {
	let consecutiveTransientErrors = 0;
	while (true) {
		throwIfAborted(signal);
		let job: ServerHistoryImportJobResponse;
		try {
			job = unwrap(
				await api.GET('/api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}', {
					params: { path: { serverRef, jobId } },
					signal
				})
			);
			consecutiveTransientErrors = 0;
		} catch (err) {
			if (isTransientPollError(err) && consecutiveTransientErrors < maxTransientRetries) {
				consecutiveTransientErrors += 1;
				await abortableDelay(intervalMs * Math.min(4, consecutiveTransientErrors), signal);
				continue;
			}
			throw err;
		}
		onProgress?.(job);
		if (job.status === 'COMPLETED') {
			return job;
		}
		if (job.status === 'FAILED') {
			throw new MiruApiError(
				job.error?.status ?? 500,
				job.error ?? { title: 'Import Failed', detail: 'Media server history import failed.' }
			);
		}
		await abortableDelay(intervalMs, signal);
	}
}
