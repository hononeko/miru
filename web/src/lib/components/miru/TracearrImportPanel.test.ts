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
});
