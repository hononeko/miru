import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from './api/client';
import type { ReconcilePlayDetailDto } from './api/types';
import {
	formatPlayTelemetrySummary,
	formatProvenanceLabel,
	formatReconcileMediaTitle,
	listReconcilePreviewPairs,
	pollReconcileApplyJob,
	pollReconcilePreview,
	startReconcileApplyJob,
	startReconcilePreview
} from './duplicateReconciliation';

function okResult<T>(data: T, status = 200) {
	return { data, response: new Response(null, { status }) };
}

function makePlay(overrides: Partial<ReconcilePlayDetailDto> = {}): ReconcilePlayDetailDto {
	return {
		historyId: 'ph-1',
		serverId: 'srv-plex',
		serverName: 'Home Plex',
		serverType: 'plex',
		userId: 'u-1',
		username: 'alice',
		mediaType: 'movie',
		title: 'Inception',
		year: 2010,
		startedAtMs: 1_750_000_000_000,
		stoppedAtMs: 1_750_007_200_000,
		watchedDurationSec: 7200,
		completionPercent: 100,
		provenanceTier: 'LIVE_MIRU',
		hasStreamTelemetry: true,
		richnessScore: 8,
		streamDecision: 'transcode',
		videoCodec: 'h264',
		videoResolution: '1080p',
		playerName: 'Apple TV',
		playerPlatform: 'tvOS',
		...overrides
	};
}

describe('duplicateReconciliation helpers', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('formats provenance labels, telemetry summaries, and media titles cleanly', () => {
		expect(formatProvenanceLabel('LIVE_MIRU')).toBe('Live Miru');
		expect(formatProvenanceLabel('RICH_IMPORT')).toBe('Rich Import');
		expect(formatProvenanceLabel('SPARSE_NATIVE')).toBe('Sparse Native');

		expect(formatPlayTelemetrySummary(makePlay())).toBe('Transcode · H264 1080p · Apple TV · tvOS');
		expect(
			formatPlayTelemetrySummary(
				makePlay({ provenanceTier: 'SPARSE_NATIVE', streamDecision: 'direct_play' })
			)
		).toBe('Point-in-time native export (no stream telemetry)');

		expect(formatReconcileMediaTitle(makePlay())).toBe('Inception (2010)');
		expect(
			formatReconcileMediaTitle(
				makePlay({
					mediaType: 'episode',
					title: 'Kassa',
					grandparentTitle: 'Andor',
					parentIndex: 1,
					mediaIndex: 1
				})
			)
		).toBe('Andor · S01E01 Kassa');
	});

	it('polls preview until COMPLETED and throws MiruApiError on FAILED', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult(
				{
					previewId: 'prev-1',
					status: 'RUNNING',
					includeSameServer: false,
					toleranceSeconds: 300,
					progress: { viewersScanned: 0, viewersTotal: 2, playsScanned: 0, clustersFound: 0 },
					startedAtMs: 1_000
				},
				202
			) as never
		);
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockResolvedValueOnce(
				okResult({
					previewId: 'prev-1',
					status: 'RUNNING',
					includeSameServer: false,
					toleranceSeconds: 300,
					progress: { viewersScanned: 1, viewersTotal: 2, playsScanned: 50, clustersFound: 1 },
					startedAtMs: 1_000
				}) as never
			)
			.mockResolvedValueOnce(
				okResult({
					previewId: 'prev-1',
					status: 'COMPLETED',
					includeSameServer: false,
					toleranceSeconds: 300,
					progress: { viewersScanned: 2, viewersTotal: 2, playsScanned: 100, clustersFound: 2 },
					summary: {
						scannedPlays: 100,
						duplicateClusterCount: 2,
						playsToRemoveCount: 2,
						watchDurationSecToRemove: 7200,
						ambiguousClusterCount: 0,
						linkedMultiServerAccountCount: 1,
						unlinkedMultiServerUserCount: 0,
						serverBreakdown: [],
						ambiguousSamples: []
					},
					startedAtMs: 1_000,
					finishedAtMs: 2_000
				}) as never
			)
			.mockResolvedValueOnce(
				okResult({
					previewId: 'prev-1',
					offset: 0,
					limit: 50,
					total: 2,
					items: []
				}) as never
			);

		const started = await startReconcilePreview({ includeSameServer: false });
		expect(started.previewId).toBe('prev-1');
		expect(postSpy).toHaveBeenCalledTimes(1);

		const done = await pollReconcilePreview({ previewId: 'prev-1', intervalMs: 0 });
		expect(done.status).toBe('COMPLETED');
		expect(done.summary?.duplicateClusterCount).toBe(2);

		const page = await listReconcilePreviewPairs('prev-1', 0, 50);
		expect(page.total).toBe(2);
		expect(getSpy).toHaveBeenCalledTimes(3);

		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			okResult({
				previewId: 'prev-err',
				status: 'FAILED',
				includeSameServer: false,
				toleranceSeconds: 300,
				progress: { viewersScanned: 0, viewersTotal: 0, playsScanned: 0, clustersFound: 0 },
				error: { title: 'Conflict', status: 409, detail: 'Preview cancelled' },
				startedAtMs: 1_000
			}) as never
		);
		await expect(
			pollReconcilePreview({ previewId: 'prev-err', intervalMs: 0 })
		).rejects.toBeInstanceOf(MiruApiError);
	});

	it('starts and polls apply job until COMPLETED', async () => {
		vi.spyOn(api, 'POST').mockResolvedValueOnce(
			okResult(
				{
					jobId: 'job-1',
					previewId: 'prev-1',
					status: 'RUNNING',
					progress: { clustersProcessed: 0, clustersTotal: 2, playsRemoved: 0, playsSkipped: 0 },
					startedAtMs: 1_000
				},
				202
			) as never
		);
		vi.spyOn(api, 'GET').mockResolvedValueOnce(
			okResult({
				jobId: 'job-1',
				previewId: 'prev-1',
				status: 'COMPLETED',
				progress: { clustersProcessed: 2, clustersTotal: 2, playsRemoved: 2, playsSkipped: 0 },
				report: {
					previewId: 'prev-1',
					clustersApplied: 2,
					clustersExcluded: 0,
					playsRemoved: 2,
					playsSkipped: 0,
					watchDurationSecRemoved: 7200
				},
				startedAtMs: 1_000,
				finishedAtMs: 2_000
			}) as never
		);

		const started = await startReconcileApplyJob({ previewId: 'prev-1', excludedClusterIds: [] });
		expect(started.jobId).toBe('job-1');
		const done = await pollReconcileApplyJob({ jobId: 'job-1', intervalMs: 0 });
		expect(done.report?.playsRemoved).toBe(2);
	});
});
