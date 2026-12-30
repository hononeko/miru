import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminServerStatusDto } from '$api/types';
import JellystatImportPanel from './JellystatImportPanel.svelte';

function makeJellyfinServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-jf-1',
		slug: 'jf-home',
		name: 'Home Jellyfin',
		serverType: 'jellyfin',
		configured: true,
		reachable: true,
		baseUrl: 'http://jellyfin.local:8096',
		credentialSource: 'STORED_ENCRYPTED',
		machineId: 'mach-jf-1',
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		capabilities: {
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
			supportsMediaRequests: false,
			supportsReportedIssues: false,
			historyExportMode: 'LAST_PLAYED_ONLY',
			supportedMediaTypes: ['movie', 'episode']
		},
		envManaged: false,
		canDisconnect: true,
		canRemove: false,
		...overrides
	};
}

describe('JellystatImportPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
	});

	it('validates selected backup extensions and shows an error for unsupported files', async () => {
		render(JellystatImportPanel, {
			servers: [makeJellyfinServer()]
		});

		const input = document.querySelector('input[type="file"]') as HTMLInputElement;
		const badFile = new File(['hello'], 'notes.txt', { type: 'text/plain' });
		await fireEvent.change(input, { target: { files: [badFile] } });

		expect(await screen.findByRole('alert')).toBeTruthy();
		expect(screen.getByRole('alert').textContent).toContain('Unsupported file type');
		expect((screen.getByRole('button', { name: /Dry Run Preview/i }) as HTMLButtonElement).disabled).toBe(true);
	});

	it('uploads in chunks, auto-selects suggested server, previews sparse upgrades & user summaries, and commits', async () => {
		const fetchMock = vi.fn(async () =>
			new Response(
				JSON.stringify({ uploadId: 'js-up-1', chunkIndex: 0, receivedBytes: 32 }),
				{ status: 200, headers: { 'Content-Type': 'application/json' } }
			)
		);
		vi.stubGlobal('fetch', fetchMock);

		const runPayloads: Array<Record<string, unknown>> = [];
		const onImportCompleted = vi.fn();

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-jf-2', sparseNativePlayCount: 4 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/jellystat/jobs/{jobId}') {
				const isDryRun = runPayloads.length === 1;
				return {
					data: {
						jobId: isDryRun ? 'job-dry' : 'job-commit',
						uploadId: 'js-up-1',
						dryRun: isDryRun,
						status: 'COMPLETED',
						progress: {
							phase: 'DONE',
							usersIndexed: 2,
							metadataIndexed: 10,
							rowsRead: 5,
							historyImported: 3,
							historyUpgraded: 1,
							historySkippedDuplicate: 0,
							historySkippedSemanticDuplicate: 0,
							historySkippedShort: 1,
							historySkippedUnsupportedMedia: 1,
							malformedRows: 0
						},
						report: {
							dryRun: isDryRun,
							serverId: 'srv-jf-2',
							suggestedServerId: 'srv-jf-2',
							detectedFormat: 'JSONL',
							usersDiscovered: 2,
							usersUpserted: isDryRun ? 0 : 2,
							historyRowsRead: 6,
							historyImported: 3,
							historyUpgraded: 1,
							historySkippedDuplicate: 0,
							historySkippedSemanticDuplicate: 0,
							historySkippedShort: 1,
							historySkippedUnsupportedMedia: 1,
							malformedRows: 0,
							users: [
								{
									userId: 'u-1',
									externalUserId: 'ext-1',
									username: 'Alice',
									playsRead: 6,
									playsImported: 3,
									playsUpgraded: 1,
									playsSkippedExactDuplicate: 0,
									playsSkippedSemanticDuplicate: 0,
									playsSkippedShort: 1,
									playsSkippedUnsupportedMedia: 1,
									malformedPlays: 0
								}
							],
							warnings: []
						},
						startedAtMs: 1_000,
						finishedAtMs: 2_000
					},
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected api.GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string, opts?: { body?: Record<string, unknown> }) => {
			if (path === '/api/v1/admin/imports/jellystat/uploads') {
				return {
					data: {
						uploadId: 'js-up-1',
						maxChunkBytes: 8 * 1024 * 1024,
						maxUncompressedBytes: 1024 * 1024 * 1024,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/jellystat/uploads/{uploadId}/finalize') {
				return {
					data: {
						uploadId: 'js-up-1',
						ready: true,
						uncompressedBytes: 64,
						detectedFormat: 'JSONL',
						suggestedServerId: 'srv-jf-2'
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/jellystat/uploads/{uploadId}/run') {
				runPayloads.push(opts?.body ?? {});
				return {
					data: {
						jobId: runPayloads.length === 1 ? 'job-dry' : 'job-commit',
						uploadId: 'js-up-1',
						dryRun: Boolean(opts?.body?.dryRun),
						status: 'RUNNING',
						progress: {
							phase: 'INDEXING_METADATA',
							usersIndexed: 1,
							metadataIndexed: 5,
							rowsRead: 0,
							historyImported: 0,
							historySkippedDuplicate: 0,
							malformedRows: 0
						},
						startedAtMs: 1_000
					},
					response: new Response(null, { status: 202 })
				};
			}
			throw new Error(`Unexpected api.POST ${path}`);
		}) as never);

		vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);

		render(JellystatImportPanel, {
			servers: [
				makeJellyfinServer({ id: 'srv-jf-1', name: 'Primary JF' }),
				makeJellyfinServer({ id: 'srv-jf-2', name: 'Backup JF' })
			],
			onImportCompleted
		});

		const input = document.querySelector('input[type="file"]') as HTMLInputElement;
		const backupFile = new File(['{"type":"row","table":"jf_users","data":{}}'], 'jellystat-backup.jsonl', {
			type: 'application/json'
		});
		await fireEvent.change(input, { target: { files: [backupFile] } });

		await fireEvent.click(screen.getByRole('button', { name: /Dry Run Preview/i }));

		await waitFor(() => {
			expect(screen.getByText('Dry-run preview')).toBeTruthy();
		});
		expect(screen.getAllByText('JSONL').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Would Upgrade').length).toBeGreaterThan(0);
		expect(screen.getByText('Skipped Short')).toBeTruthy();
		expect(screen.getByText('Skipped Unsupported')).toBeTruthy();
		expect(screen.getAllByText('Alice').length).toBeGreaterThan(0);
		expect(runPayloads[0]?.dryRun).toBe(true);
		expect(runPayloads[0]?.serverId).toBe('srv-jf-2');
		expect(screen.queryByText(/Options changed since this preview/i)).toBeNull();

		// Commit reuses the staged upload without re-uploading chunks
		await fireEvent.click(screen.getByRole('button', { name: /Run Import/i }));
		await waitFor(() => {
			expect(screen.getByText('Import complete')).toBeTruthy();
		});
		expect(runPayloads[1]?.dryRun).toBe(false);
		expect(onImportCompleted).toHaveBeenCalledTimes(1);
		expect(fetchMock).toHaveBeenCalledTimes(1);
	});

	it('preserves an explicitly selected server when upload finalization suggests a different server', async () => {
		vi.stubGlobal(
			'fetch',
			vi.fn(async () =>
				new Response(
					JSON.stringify({ uploadId: 'js-up-2', chunkIndex: 0, receivedBytes: 32 }),
					{ status: 200, headers: { 'Content-Type': 'application/json' } }
				)
			)
		);

		const runPayloads: Array<Record<string, unknown>> = [];

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-jf-2', sparseNativePlayCount: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/jellystat/jobs/{jobId}') {
				return {
					data: {
						jobId: 'job-explicit',
						uploadId: 'js-up-2',
						dryRun: true,
						status: 'COMPLETED',
						progress: {
							phase: 'DONE',
							usersIndexed: 1,
							metadataIndexed: 1,
							rowsRead: 1,
							historyImported: 1,
							historySkippedDuplicate: 0,
							malformedRows: 0
						},
						report: {
							dryRun: true,
							serverId: 'srv-jf-2',
							suggestedServerId: 'srv-jf-1',
							detectedFormat: 'JSONL',
							usersDiscovered: 1,
							usersUpserted: 0,
							historyRowsRead: 1,
							historyImported: 1,
							historySkippedDuplicate: 0,
							malformedRows: 0,
							users: [],
							warnings: []
						},
						startedAtMs: 1_000,
						finishedAtMs: 2_000
					},
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected api.GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string, opts?: { body?: Record<string, unknown> }) => {
			if (path === '/api/v1/admin/imports/jellystat/uploads') {
				return {
					data: {
						uploadId: 'js-up-2',
						maxChunkBytes: 8 * 1024 * 1024,
						maxUncompressedBytes: 1024 * 1024 * 1024,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/jellystat/uploads/{uploadId}/finalize') {
				return {
					data: {
						uploadId: 'js-up-2',
						ready: true,
						uncompressedBytes: 64,
						detectedFormat: 'JSONL',
						suggestedServerId: 'srv-jf-1'
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/jellystat/uploads/{uploadId}/run') {
				runPayloads.push(opts?.body ?? {});
				return {
					data: {
						jobId: 'job-explicit',
						uploadId: 'js-up-2',
						dryRun: true,
						status: 'RUNNING',
						progress: {
							phase: 'OPENING',
							usersIndexed: 0,
							metadataIndexed: 0,
							rowsRead: 0,
							historyImported: 0,
							historySkippedDuplicate: 0,
							malformedRows: 0
						},
						startedAtMs: 1_000
					},
					response: new Response(null, { status: 202 })
				};
			}
			throw new Error(`Unexpected api.POST ${path}`);
		}) as never);

		vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);

		render(JellystatImportPanel, {
			servers: [
				makeJellyfinServer({ id: 'srv-jf-1', name: 'Primary JF' }),
				makeJellyfinServer({ id: 'srv-jf-2', name: 'Backup JF' })
			]
		});

		const trigger = document.querySelector('#jellystat-target-server') as HTMLButtonElement;
		await fireEvent.click(trigger);
		const backupOption = await screen.findByRole('option', { name: /Backup JF/i });
		await fireEvent.pointerUp(backupOption);
		await waitFor(() => {
			expect(trigger.textContent?.trim()).toBe('Backup JF');
		});

		const input = document.querySelector('input[type="file"]') as HTMLInputElement;
		const backupFile = new File(['{"type":"row","table":"jf_users","data":{}}'], 'jellystat-backup.jsonl', {
			type: 'application/json'
		});
		await fireEvent.change(input, { target: { files: [backupFile] } });
		await fireEvent.click(screen.getByRole('button', { name: /Dry Run Preview/i }));

		await waitFor(() => {
			expect(screen.getByText('Dry-run preview')).toBeTruthy();
		});
		expect(runPayloads[0]?.serverId).toBe('srv-jf-2');
		expect(screen.queryByText(/Options changed since this preview/i)).toBeNull();
	});
});
