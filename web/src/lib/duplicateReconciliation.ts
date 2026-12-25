import { api, unwrap } from './api/client';
import type {
	ReconcileApplyJobResponse,
	ReconcilePairsPageResponse,
	ReconcilePlayDetailDto,
	ReconcilePreviewResponse,
	StartReconcileApplyRequest,
	StartReconcilePreviewRequest
} from './api/types';
import { DEFAULT_MAX_TRANSIENT_POLL_RETRIES, pollAsyncJob } from './asyncJobPoller';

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
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/reconcile/previews/{previewId}', {
					params: { path: { previewId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Scan Failed', detail: 'Duplicate reconciliation preview failed.' }
	});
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
	return pollAsyncJob({
		fetchJob: (pollSignal) =>
			api
				.GET('/api/v1/admin/imports/reconcile/jobs/{jobId}', {
					params: { path: { jobId } },
					signal: pollSignal
				})
				.then(unwrap),
		onProgress,
		signal,
		intervalMs,
		maxTransientRetries,
		fallbackError: { title: 'Apply Failed', detail: 'Duplicate removal failed.' }
	});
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
