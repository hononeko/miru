import { api, MiruApiError, unwrap } from './api/client';
import type {
	ReconcileApplyJobResponse,
	ReconcilePairsPageResponse,
	ReconcilePlayDetailDto,
	ReconcilePreviewResponse,
	StartReconcileApplyRequest,
	StartReconcilePreviewRequest
} from './api/types';

export interface PollReconcilePreviewOptions {
	previewId: string;
	onProgress?: (preview: ReconcilePreviewResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
}

export interface PollReconcileApplyJobOptions {
	jobId: string;
	onProgress?: (job: ReconcileApplyJobResponse) => void;
	signal?: AbortSignal;
	intervalMs?: number;
	maxTransientRetries?: number;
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

/** Starts an asynchronous post-hoc duplicate reconciliation preview scan. */
export async function startReconcilePreview(
	body: StartReconcilePreviewRequest,
	signal?: AbortSignal
): Promise<ReconcilePreviewResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/reconcile/preview', {
			body,
			signal
		})
	);
}

/** Polls `GET /api/v1/admin/imports/reconcile/previews/{previewId}` until `COMPLETED` or `FAILED`. */
export async function pollReconcilePreview({
	previewId,
	onProgress,
	signal,
	intervalMs = 600,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollReconcilePreviewOptions): Promise<ReconcilePreviewResponse> {
	let consecutiveTransientErrors = 0;
	while (true) {
		throwIfAborted(signal);
		let preview: ReconcilePreviewResponse;
		try {
			preview = unwrap(
				await api.GET('/api/v1/admin/imports/reconcile/previews/{previewId}', {
					params: { path: { previewId } },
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
		onProgress?.(preview);
		if (preview.status === 'COMPLETED') {
			return preview;
		}
		if (preview.status === 'FAILED') {
			throw new MiruApiError(
				preview.error?.status ?? 500,
				preview.error ?? { title: 'Scan Failed', detail: 'Duplicate reconciliation preview failed.' }
			);
		}
		await abortableDelay(intervalMs, signal);
	}
}

/** Hydrates one paginated page of Keep-vs-Remove clusters for a completed preview. */
export async function listReconcilePreviewPairs(
	previewId: string,
	offset = 0,
	limit = 50,
	signal?: AbortSignal
): Promise<ReconcilePairsPageResponse> {
	return unwrap(
		await api.GET('/api/v1/admin/imports/reconcile/previews/{previewId}/pairs', {
			params: { path: { previewId }, query: { offset, limit } },
			signal
		})
	);
}

/** Best-effort cancels a running preview scan or discards a cached preview snapshot. */
export async function cancelOrDeleteReconcilePreview(previewId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/reconcile/previews/{previewId}', {
			params: { path: { previewId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Starts an asynchronous apply job deleting non-excluded duplicate plays from a completed preview. */
export async function startReconcileApplyJob(
	body: StartReconcileApplyRequest,
	signal?: AbortSignal
): Promise<ReconcileApplyJobResponse> {
	return unwrap(
		await api.POST('/api/v1/admin/imports/reconcile/apply', {
			body,
			signal
		})
	);
}

/** Polls `GET /api/v1/admin/imports/reconcile/jobs/{jobId}` until `COMPLETED` or `FAILED`. */
export async function pollReconcileApplyJob({
	jobId,
	onProgress,
	signal,
	intervalMs = 600,
	maxTransientRetries = DEFAULT_MAX_TRANSIENT_POLL_RETRIES
}: PollReconcileApplyJobOptions): Promise<ReconcileApplyJobResponse> {
	let consecutiveTransientErrors = 0;
	while (true) {
		throwIfAborted(signal);
		let job: ReconcileApplyJobResponse;
		try {
			job = unwrap(
				await api.GET('/api/v1/admin/imports/reconcile/jobs/{jobId}', {
					params: { path: { jobId } },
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
				job.error ?? { title: 'Apply Failed', detail: 'Duplicate removal failed.' }
			);
		}
		await abortableDelay(intervalMs, signal);
	}
}

/** Best-effort cancels a running apply job or removes a completed job snapshot. */
export async function cancelOrDeleteReconcileApplyJob(jobId: string): Promise<void> {
	try {
		await api.DELETE('/api/v1/admin/imports/reconcile/jobs/{jobId}', {
			params: { path: { jobId } }
		});
	} catch {
		// Best-effort cleanup
	}
}

/** Human-readable provenance label matching `PlayProvenanceTier`. */
export function formatProvenanceLabel(tier: ReconcilePlayDetailDto['provenanceTier']): string {
	switch (tier) {
		case 'LIVE_MIRU':
			return 'Live Miru';
		case 'RICH_IMPORT':
			return 'Rich Import';
		case 'SPARSE_NATIVE':
			return 'Sparse Native';
	}
}

/** Concise one-line telemetry summary for Keep-vs-Remove pair cards. */
export function formatPlayTelemetrySummary(play: ReconcilePlayDetailDto): string {
	if (play.provenanceTier === 'SPARSE_NATIVE') {
		return 'Point-in-time native export (no stream telemetry)';
	}
	const parts: string[] = [];
	if (play.streamDecision) {
		const formattedDecision = play.streamDecision.replace(/_/g, ' ');
		parts.push(formattedDecision.charAt(0).toUpperCase() + formattedDecision.slice(1));
	}
	const videoBits = [play.videoCodec?.toUpperCase(), play.videoResolution].filter(Boolean).join(' ');
	if (videoBits) parts.push(videoBits);
	const playerBits = [play.playerName, play.playerPlatform].filter(Boolean).join(' · ');
	if (playerBits) parts.push(playerBits);
	return parts.length > 0 ? parts.join(' · ') : 'Basic playback metadata';
}

/** Formats episode or movie title compactly for reconciliation rows. */
export function formatReconcileMediaTitle(play: ReconcilePlayDetailDto): string {
	if (play.mediaType === 'episode') {
		const epCode =
			play.parentIndex != null && play.mediaIndex != null
				? `S${String(play.parentIndex).padStart(2, '0')}E${String(play.mediaIndex).padStart(2, '0')}`
				: null;
		const show = play.grandparentTitle ? `${play.grandparentTitle} · ` : '';
		return epCode ? `${show}${epCode} ${play.title}` : `${show}${play.title}`;
	}
	return play.year ? `${play.title} (${play.year})` : play.title;
}
