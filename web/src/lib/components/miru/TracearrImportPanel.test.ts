import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import TracearrImportPanel from './TracearrImportPanel.svelte';

function okResult<T>(data: T, status = 200) {
	return { data, response: new Response(null, { status }) };
}

describe('TracearrImportPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('connects & inspects Tracearr, displays supported vs unsupported servers, runs dry-run and real import', async () => {
		const onImportCompleted = vi.fn();

		vi.spyOn(api, 'POST').mockImplementation((async (path: string, opts?: { body?: { dryRun?: boolean } }) => {
			if (path === '/api/v1/admin/imports/tracearr/inspect') {
				return okResult({
					tracearrVersion: '2.5.0',
					servers: [
						{
							tracearrServerId: 't-plex',
							name: 'Home Plex',
							serverType: 'plex',
							historical: false,
							version: '1.41',
							supported: true,
							unsupportedReason: null,
							suggestedMiruServerId: 'miru-plex-1'
						},
						{
							tracearrServerId: 't-emby',
							name: 'Old Emby',
							serverType: 'emby',
							historical: false,
							version: '4.8',
							supported: false,
							unsupportedReason: 'Miru currently supports Plex and Jellyfin servers only.',
							suggestedMiruServerId: null
						}
					],
					miruServers: [{ id: 'miru-plex-1', name: 'Home Plex', serverType: 'plex' }]
				});
			}

			const dryRun = Boolean(opts?.body?.dryRun);
			return okResult(
				{
					jobId: dryRun ? 'job-dry' : 'job-real',
					dryRun,
					status: 'RUNNING',
					progress: {
						phase: 'CONNECTING',
						serversCompleted: 0,
						serversTotal: 1,
						currentServerName: null,
						rowsRead: 0,
						historyImported: 0,
						historySkippedDuplicate: 0,
						historySkippedUnsupportedMedia: 0,
						historySkippedActive: 0,
						malformedRows: 0,
						rateLimitWaitMs: 0
					},
					startedAtMs: 1000
				},
				202
			);
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async (_path: string, opts?: { params?: { path?: { jobId?: string } } }) => {
			const jobId = opts?.params?.path?.jobId ?? 'job-dry';
			const dryRun = jobId === 'job-dry';
			return okResult({
				jobId,
				dryRun,
				status: 'COMPLETED',
				progress: {
					phase: 'DONE',
					serversCompleted: 1,
					serversTotal: 1,
					currentServerName: null,
					rowsRead: 25,
					historyImported: 20,
					historySkippedDuplicate: 2,
					historySkippedUnsupportedMedia: 3,
					historySkippedActive: 0,
					malformedRows: 0,
					rateLimitWaitMs: 0
				},
				report: {
					dryRun,
					tracearrVersion: '2.5.0',
					usersDiscovered: 4,
					usersUpserted: dryRun ? 0 : 4,
					historyRowsRead: 25,
					historyImported: 20,
					historySkippedDuplicate: 2,
					historySkippedUnsupportedMedia: 3,
					historySkippedActive: 0,
					malformedRows: 0,
					servers: [
						{
							tracearrServerId: 't-plex',
							tracearrServerName: 'Home Plex',
							serverType: 'plex',
							miruServerId: 'miru-plex-1',
							createdPlaceholder: false,
							usersDiscovered: 4,
							usersUpserted: dryRun ? 0 : 4,
							historyRowsRead: 25,
							historyImported: 20,
							historySkippedDuplicate: 2,
							historySkippedUnsupportedMedia: 3,
							historySkippedActive: 0,
							malformedRows: 0
						}
					],
					warnings: ['Skipped 3 unsupported media play(s) on Home Plex.']
				},
				startedAtMs: 1000,
				finishedAtMs: 1500
			});
		}) as never);

		render(TracearrImportPanel, { props: { onImportCompleted } });

		await fireEvent.input(screen.getByLabelText('Tracearr Base URL'), {
			target: { value: 'http://tracearr:3000' }
		});
		await fireEvent.input(screen.getByLabelText('Public API Token'), {
			target: { value: 'trr_pub_testtoken' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Connect & Inspect/ }));

		await waitFor(() => expect(screen.getByText('Map Tracearr Servers')).toBeTruthy());
		expect(screen.getByText('Old Emby')).toBeTruthy();
		expect(screen.getByText('Unsupported')).toBeTruthy();

		// Dry Run Preview
		await fireEvent.click(screen.getByRole('button', { name: /Dry Run Preview/ }));
		await waitFor(() => expect(screen.getByText('Dry-run preview')).toBeTruthy());
		expect(onImportCompleted).not.toHaveBeenCalled();

		// Run Import
		await fireEvent.click(screen.getByRole('button', { name: /Run Import/ }));
		await waitFor(() => expect(screen.getByText('Import complete')).toBeTruthy());
		expect(onImportCompleted).toHaveBeenCalledTimes(1);
	});

	it('clears apiToken on Change Connection, renders friendly placeholder label, and aborts active polling on unmount (B-16, B-27)', async () => {
		let pollSignalAborted = false;
		let pollStarted!: () => void;
		const pollStartedPromise = new Promise<void>((resolve) => {
			pollStarted = resolve;
		});

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/tracearr/inspect') {
				return okResult({
					tracearrVersion: '2.5.0',
					servers: [
						{
							tracearrServerId: 't-old',
							name: 'Retired Plex',
							serverType: 'plex',
							historical: true,
							version: '1.30',
							supported: true,
							unsupportedReason: null,
							suggestedMiruServerId: null
						}
					],
					miruServers: []
				});
			}
			return okResult(
				{
					jobId: 'job-ph',
					dryRun: false,
					status: 'RUNNING',
					progress: {
						phase: 'CONNECTING',
						serversCompleted: 0,
						serversTotal: 1,
						currentServerName: null,
						rowsRead: 0,
						historyImported: 0,
						historySkippedDuplicate: 0,
						historySkippedUnsupportedMedia: 0,
						historySkippedActive: 0,
						malformedRows: 0,
						rateLimitWaitMs: 0
					},
					startedAtMs: 1_000
				},
				202
			);
		}) as never);

		let firstPoll = true;
		vi.spyOn(api, 'GET').mockImplementation((async (_path: string, opts?: { signal?: AbortSignal }) => {
			if (firstPoll) {
				firstPoll = false;
				return okResult({
					jobId: 'job-ph',
					dryRun: false,
					status: 'COMPLETED',
					progress: {
						phase: 'DONE',
						serversCompleted: 1,
						serversTotal: 1,
						currentServerName: null,
						rowsRead: 5,
						historyImported: 5,
						historySkippedDuplicate: 0,
						historySkippedUnsupportedMedia: 0,
						historySkippedActive: 0,
						malformedRows: 0,
						rateLimitWaitMs: 0
					},
					report: {
						dryRun: false,
						tracearrVersion: '2.5.0',
						usersDiscovered: 1,
						usersUpserted: 1,
						historyRowsRead: 5,
						historyImported: 5,
						historySkippedDuplicate: 0,
						historySkippedUnsupportedMedia: 0,
						historySkippedActive: 0,
						malformedRows: 0,
						servers: [
							{
								tracearrServerId: 't-old',
								tracearrServerName: 'Retired Plex',
								serverType: 'plex',
								miruServerId: '11111111-2222-3333-4444-555555555555',
								createdPlaceholder: true,
								usersDiscovered: 1,
								usersUpserted: 1,
								historyRowsRead: 5,
								historyImported: 5,
								historySkippedDuplicate: 0,
								historySkippedUnsupportedMedia: 0,
								historySkippedActive: 0,
								malformedRows: 0
							}
						],
						warnings: []
					},
					startedAtMs: 1_000,
					finishedAtMs: 1_200
				});
			}
			pollStarted();
			return new Promise((_resolve, reject) => {
				opts?.signal?.addEventListener(
					'abort',
					() => {
						pollSignalAborted = true;
						reject(new DOMException('Aborted', 'AbortError'));
					},
					{ once: true }
				);
			});
		}) as never);

		const { unmount } = render(TracearrImportPanel);

		await fireEvent.input(screen.getByLabelText('Tracearr Base URL'), {
			target: { value: 'http://tracearr-a:3000' }
		});
		await fireEvent.input(screen.getByLabelText('Public API Token'), {
			target: { value: 'trr_pub_secret_a' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Connect & Inspect/ }));
		await waitFor(() => expect(screen.getByText('Map Tracearr Servers')).toBeTruthy());

		// Real import creating a placeholder server shows friendly label, NOT raw UUID
		await fireEvent.click(screen.getByRole('button', { name: /Run Import/ }));
		await waitFor(() =>
			expect(screen.getAllByText('Retired Plex (new offline server)').length).toBeGreaterThan(0)
		);
		expect(screen.queryByText('11111111-2222-3333-4444-555555555555')).toBeNull();

		// Start a second import and unmount -> polling signal MUST be aborted by onDestroy
		await waitFor(() => expect(screen.getByRole('button', { name: /Run Import/ })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: /Run Import/ }));
		await pollStartedPromise;
		unmount();
		expect(pollSignalAborted).toBe(true);

		// Fresh render -> Change Connection clears apiToken so it cannot leak to a new host
		render(TracearrImportPanel);
		await fireEvent.input(screen.getByLabelText('Tracearr Base URL'), {
			target: { value: 'http://tracearr-a:3000' }
		});
		await fireEvent.input(screen.getByLabelText('Public API Token'), {
			target: { value: 'trr_pub_secret_a' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Connect & Inspect/ }));
		await waitFor(() => expect(screen.getByRole('button', { name: 'Change Connection' })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Change Connection' }));
		const tokenInput = screen.getByLabelText('Public API Token') as HTMLInputElement;
		expect(tokenInput.value).toBe('');
	});

	it('keeps Run Import label unchanged during dry run and announces cancellation cleanly', async () => {
		let releasePoll!: () => void;
		const pollPaused = new Promise<void>((resolve) => {
			releasePoll = resolve;
		});

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/tracearr/inspect') {
				return okResult({
					tracearrVersion: '2.5.0',
					servers: [
						{
							tracearrServerId: 't-plex',
							name: 'Home Plex',
							serverType: 'plex',
							historical: false,
							version: '1.41',
							supported: true,
							unsupportedReason: null,
							suggestedMiruServerId: 'miru-plex-1'
						}
					],
					miruServers: [{ id: 'miru-plex-1', name: 'Home Plex', serverType: 'plex' }]
				});
			}
			return okResult(
				{
					jobId: 'job-dry-cancel',
					dryRun: true,
					status: 'RUNNING',
					progress: {
						phase: 'IMPORTING_SERVER',
						serversCompleted: 0,
						serversTotal: 1,
						currentServerName: 'Home Plex',
						rowsRead: 12,
						historyImported: 0,
						historySkippedDuplicate: 0,
						historySkippedUnsupportedMedia: 0,
						historySkippedActive: 0,
						malformedRows: 0,
						rateLimitWaitMs: 0
					},
					startedAtMs: 1_000
				},
				202
			);
		}) as never);

		vi.spyOn(api, 'GET').mockImplementation((async () => {
			await pollPaused;
			return okResult({ jobId: 'job-dry-cancel', dryRun: true, status: 'CANCELLED', progress: null });
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(okResult(undefined, 204) as never);

		render(TracearrImportPanel);
		await fireEvent.input(screen.getByLabelText('Tracearr Base URL'), {
			target: { value: 'http://tracearr:3000' }
		});
		await fireEvent.input(screen.getByLabelText('Public API Token'), {
			target: { value: 'trr_pub_123' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Connect & Inspect/ }));
		await waitFor(() => expect(screen.getByText('Map Tracearr Servers')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));
		await waitFor(() => expect(screen.getByRole('button', { name: /Previewing…/ })).toBeTruthy());
		expect(screen.getByRole('button', { name: 'Run Import' })).toBeTruthy();
		expect(screen.queryByRole('button', { name: /Importing…/ })).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: /Cancel/ }));
		releasePoll();
		await waitFor(() => expect(screen.getByRole('status').textContent).toMatch(/dry-run preview cancelled/i));
	});
});
