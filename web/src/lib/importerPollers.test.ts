import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from './api/client';
import { pollReconcileApplyJob, pollReconcilePreview } from './duplicateReconciliation';
import { formatServerHistoryError, pollServerHistoryImportJob } from './serverHistoryImport';
import { pollTautulliImportJob } from './tautulliUpload';
import { pollTracearrImportJob } from './tracearrImport';

describe('Importer polling helpers transient retry resilience (B-17)', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it.each([
		{ label: '502 Bad Gateway', status: 502 },
		{ label: '503 Service Unavailable', status: 503 },
		{ label: '504 Gateway Timeout', status: 504 },
		{ label: 'network TypeError', status: null }
	])('retries transient $label before succeeding across all 4 pollers', async ({ status }) => {
		const failOnce = () => {
			if (status === null) {
				return Promise.reject(new TypeError('Failed to fetch'));
			}
			return Promise.resolve({
				data: undefined,
				error: { title: 'Transient', status, detail: 'Temporary upstream hiccup' },
				response: new Response(null, { status })
			});
		};

		let tracearrCalls = 0;
		let serverCalls = 0;
		let previewCalls = 0;
		let applyCalls = 0;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/tracearr/jobs/{jobId}') {
				tracearrCalls += 1;
				if (tracearrCalls === 1) return failOnce();
				return { data: { jobId: 'tr-1', status: 'COMPLETED' }, response: new Response(null, { status: 200 }) };
			}
			if (path === '/api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}') {
				serverCalls += 1;
				if (serverCalls === 1) return failOnce();
				return { data: { jobId: 'sh-1', status: 'COMPLETED' }, response: new Response(null, { status: 200 }) };
			}
			if (path === '/api/v1/admin/imports/reconcile/previews/{previewId}') {
				previewCalls += 1;
				if (previewCalls === 1) return failOnce();
				return { data: { previewId: 'pr-1', status: 'COMPLETED' }, response: new Response(null, { status: 200 }) };
			}
			applyCalls += 1;
			if (applyCalls === 1) return failOnce();
			return { data: { jobId: 'ap-1', status: 'COMPLETED' }, response: new Response(null, { status: 200 }) };
		}) as never);

		let tautulliCalls = 0;
		vi.spyOn(globalThis, 'fetch').mockImplementation((async () => {
			tautulliCalls += 1;
			if (tautulliCalls === 1) {
				if (status === null) throw new TypeError('Network lost');
				return new Response(JSON.stringify({ title: 'Transient', status, detail: 'Hiccup' }), { status });
			}
			return new Response(JSON.stringify({ jobId: 'tau-1', status: 'COMPLETED' }), { status: 200 });
		}) as never);

		const [t1, t2, t3, t4, t5] = await Promise.all([
			pollTautulliImportJob({ jobId: 'tau-1', intervalMs: 1, maxTransientRetries: 2 }),
			pollTracearrImportJob({ jobId: 'tr-1', intervalMs: 1, maxTransientRetries: 2 }),
			pollServerHistoryImportJob({ serverRef: 'plex', jobId: 'sh-1', intervalMs: 1, maxTransientRetries: 2 }),
			pollReconcilePreview({ previewId: 'pr-1', intervalMs: 1, maxTransientRetries: 2 }),
			pollReconcileApplyJob({ jobId: 'ap-1', intervalMs: 1, maxTransientRetries: 2 })
		]);

		expect(t1.status).toBe('COMPLETED');
		expect(t2.status).toBe('COMPLETED');
		expect(t3.status).toBe('COMPLETED');
		expect(t4.status).toBe('COMPLETED');
		expect(t5.status).toBe('COMPLETED');
		expect(tautulliCalls).toBe(2);
		expect(tracearrCalls).toBe(2);
		expect(serverCalls).toBe(2);
		expect(previewCalls).toBe(2);
		expect(applyCalls).toBe(2);
	});

	it.each([400, 404, 500])('does not retry non-transient HTTP %i in pollServerHistoryImportJob', async (status) => {
		let calls = 0;
		vi.spyOn(api, 'GET').mockImplementation((async () => {
			calls += 1;
			return {
				data: undefined,
				error: { title: 'Fatal', status, detail: `HTTP ${status}` },
				response: new Response(null, { status })
			};
		}) as never);

		await expect(
			pollServerHistoryImportJob({ serverRef: 'plex', jobId: 'sh-err', intervalMs: 1, maxTransientRetries: 3 })
		).rejects.toBeInstanceOf(MiruApiError);
		expect(calls).toBe(1);
	});
});

describe('formatServerHistoryError server-type & endpoint context matrix (B-27)', () => {
	it.each([
		{
			label: 'Plex 403 does not blame Silo',
			err: new MiruApiError(403, { detail: 'Plex returned HTTP 403 Forbidden' }),
			serverName: 'Home Plex',
			opts: { serverType: 'plex' },
			expectedMatch: /Plex returned HTTP 403/,
			unexpectedMatch: /Silo denied access/
		},
		{
			label: 'Silo 403 provides actionable Silo API key guidance',
			err: new MiruApiError(403, { detail: 'HTTP 403 admin:monitor:read required' }),
			serverName: 'Home Silo',
			opts: { serverType: 'silo' },
			expectedMatch: /Silo denied access/,
			unexpectedMatch: null
		},
		{
			label: 'Preflight 503 preserves upstream detail instead of blaming leader standby',
			err: new MiruApiError(503, { detail: 'Plex server is temporarily starting up' }),
			serverName: 'Home Plex',
			opts: { serverType: 'plex', isPreflight: true },
			expectedMatch: /starting up/,
			unexpectedMatch: /leader node/
		},
		{
			label: 'Job 503 still surfaces leader-node retry guidance',
			err: new MiruApiError(503, { detail: 'Standing by during rolling update' }),
			serverName: 'Home Plex',
			opts: { serverType: 'plex', isPreflight: false },
			expectedMatch: /active Miru leader node/,
			unexpectedMatch: null
		}
	])('$label', ({ err, serverName, opts, expectedMatch, unexpectedMatch }) => {
		const msg = formatServerHistoryError(err, serverName, opts);
		expect(msg).toMatch(expectedMatch);
		if (unexpectedMatch) {
			expect(msg).not.toMatch(unexpectedMatch);
		}
	});
});
