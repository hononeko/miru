import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminServerStatusDto } from '$api/types';
import StreamystatsImportPanel from './StreamystatsImportPanel.svelte';

function makeJellyfinServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-jf-1',
		slug: 'jf-home',
		name: 'Home Jellyfin',
		serverType: 'jellyfin',
		configured: true,
		reachable: true,
		baseUrl: 'http://jf.local:8096',
		credentialSource: 'STORED_ENCRYPTED',
		machineId: 'sys-abc-123',
		websocketEnabled: true,
		websocketState: 'CONNECTED',
		capabilities: {
			supportsLibraries: true,
			supportsLibraryAccess: true,
			supportsUserRoster: true,
			supportsTermination: true,
			supportsRealtime: true,
			supportsDeepLinks: false,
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

describe('StreamystatsImportPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('defaults includeInferred OFF, inspects backup with server match & retired merge notice, and renders user summaries', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-jf-1', sparseNativePlayCount: 4 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/jobs/{jobId}') {
				return {
					data: {
						jobId: 'job-ss-1',
						uploadId: 'up-ss-1',
						dryRun: true,
						status: 'COMPLETED',
						progress: { phase: 'DONE', rowsRead: 3, historyImported: 2 },
						report: {
							dryRun: true,
							serverId: 'srv-jf-1',
							usersDiscovered: 1,
							usersUpserted: 0,
							retiredMergedUsersCount: 2,
							historyRowsRead: 3,
							historyImported: 2,
							historyUpgraded: 1,
							historySkippedDuplicate: 0,
							inferredPlaysSkipped: 1,
							malformedRows: 0,
							userSummaries: [
								{
									userId: 'u-1',
									externalUserId: 'ext-1',
									username: 'alice',
									playsRead: 3,
									playsImported: 2,
									playsUpgraded: 1,
									playsSkippedExactDuplicate: 0,
									playsSkippedSemanticDuplicate: 0
								}
							],
							warnings: []
						},
						startedAtMs: 1000,
						finishedAtMs: 2000
					},
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/streamystats/uploads') {
				return {
					data: {
						uploadId: 'up-ss-1',
						maxChunkBytes: 8_388_608,
						maxUncompressedBytes: 1_073_741_824,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-ss-1', ready: true, uncompressedBytes: 128 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/inspect') {
				return {
					data: {
						exportInfo: { version: '2.11.0' },
						server: { id: 'ss-1', name: 'Streamy JF', jellyfinSystemId: 'sys-abc-123' },
						totalSessionsScanned: 3,
						inferredPlayCount: 1,
						activeZeroDurationSkipped: 0,
						userCount: 1,
						retiredMergedUsersCount: 2,
						suggestedMiruServerId: 'srv-jf-1',
						miruServers: [
							{ id: 'srv-jf-1', name: 'Home Jellyfin', serverType: 'jellyfin', sparseNativePlayCount: 4 }
						],
						warnings: []
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/run') {
				return {
					data: {
						jobId: 'job-ss-1',
						uploadId: 'up-ss-1',
						dryRun: true,
						status: 'RUNNING',
						progress: { phase: 'OPENING' },
						startedAtMs: 1000
					},
					response: new Response(null, { status: 202 })
				};
			}
			throw new Error(`Unexpected POST ${path}`);
		}) as never);

		vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);
		vi.spyOn(globalThis, 'fetch').mockResolvedValue(
			new Response(JSON.stringify({ uploadId: 'up-ss-1', chunkIndex: 0, receivedBytes: 12 }), {
				status: 200,
				headers: { 'Content-Type': 'application/json' }
			})
		);

		render(StreamystatsImportPanel, {
			props: { servers: [makeJellyfinServer()] }
		});

		const inferredSwitch = screen.getByRole('switch', { name: /Include inferred plays/i });
		expect(inferredSwitch.getAttribute('aria-checked')).toBe('false');

		const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
		const gzFile = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'streamystats-backup.json.gz');
		await fireEvent.change(fileInput, { target: { files: [gzFile] } });

		const inspectButton = await screen.findByRole('button', { name: /Inspect Backup/i });
		await fireEvent.click(inspectButton);

		await waitFor(() => {
			expect(screen.getByText(/sys-abc-123/)).toBeTruthy();
			expect(screen.getByText(/retired merged user/i)).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: /Dry Run Preview/i }));

		await waitFor(() => {
			expect(screen.getByText('Dry-run preview')).toBeTruthy();
			expect(screen.getAllByText('alice').length).toBeGreaterThanOrEqual(2);
			expect(screen.getAllByText('Would Upgrade').length).toBeGreaterThanOrEqual(2);
		});
	});

	it('aborts active inspection before awaiting staged upload deletion on cancel', async () => {
		let inspectSignal: AbortSignal | undefined;
		let resolveDelete!: () => void;
		const events: string[] = [];

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-jf-1', sparseNativePlayCount: 2 },
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string, init?: { signal?: AbortSignal }) => {
			if (path === '/api/v1/admin/imports/streamystats/uploads') {
				return {
					data: {
						uploadId: 'up-cancel-1',
						maxChunkBytes: 8_388_608,
						maxUncompressedBytes: 1_073_741_824,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-cancel-1', ready: true, uncompressedBytes: 128 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/inspect') {
				inspectSignal = init?.signal;
				return new Promise((_resolve, reject) => {
					init?.signal?.addEventListener('abort', () => {
						events.push('inspect-aborted');
						const err = new Error('Aborted');
						err.name = 'AbortError';
						reject(err);
					});
				});
			}
			throw new Error(`Unexpected POST ${path}`);
		}) as never);

		vi.spyOn(api, 'DELETE').mockImplementation(((path: string, init?: { params?: { path?: { uploadId?: string } } }) => {
			events.push(`delete-called:${path}:${init?.params?.path?.uploadId}:aborted=${Boolean(inspectSignal?.aborted)}`);
			return new Promise((resolve) => {
				resolveDelete = () => resolve({ response: new Response(null, { status: 204 }) } as never);
			});
		}) as never);

		vi.spyOn(globalThis, 'fetch').mockResolvedValue(
			new Response(JSON.stringify({ uploadId: 'up-cancel-1', chunkIndex: 0, receivedBytes: 12 }), {
				status: 200,
				headers: { 'Content-Type': 'application/json' }
			})
		);

		render(StreamystatsImportPanel, {
			props: { servers: [makeJellyfinServer()] }
		});

		await waitFor(() => {
			expect(screen.getByText(/basic Jellyfin history rows/i)).toBeTruthy();
		});

		const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
		const gzFile = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'streamystats-backup.json.gz');
		await fireEvent.change(fileInput, { target: { files: [gzFile] } });

		await fireEvent.click(await screen.findByRole('button', { name: /Inspect Backup/i }));
		await waitFor(() => {
			expect(inspectSignal).toBeDefined();
		});

		await fireEvent.click(screen.getByRole('button', { name: /Cancel/i }));
		await waitFor(() => {
			expect(events).toEqual([
				'inspect-aborted',
				'delete-called:/api/v1/admin/imports/streamystats/uploads/{uploadId}:up-cancel-1:aborted=true'
			]);
		});

		// Form stays busy/disabled while cancel cleanup is still pending
		expect(fileInput.disabled).toBe(true);
		expect((screen.getByRole('button', { name: /Cancelling/i }) as HTMLButtonElement).disabled).toBe(true);
		expect((screen.getByRole('button', { name: /Dry Run Preview/i }) as HTMLButtonElement).disabled).toBe(true);
		expect((screen.getByRole('button', { name: /Run Import/i }) as HTMLButtonElement).disabled).toBe(true);

		resolveDelete();
		await waitFor(() => {
			expect(screen.getByText(/preview cancelled/i)).toBeTruthy();
			expect(fileInput.disabled).toBe(false);
		});
	});

	it('keeps form disabled while job cancellation awaits cleanup and deletes only the captured uploadId', async () => {
		let resolveJobDelete!: () => void;
		let resolveUploadDelete!: () => void;
		const deleteCalls: string[] = [];

		vi.spyOn(api, 'GET').mockImplementation((async (path: string, init?: { signal?: AbortSignal }) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-jf-1', sparseNativePlayCount: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/jobs/{jobId}') {
				return new Promise((_resolve, reject) => {
					init?.signal?.addEventListener('abort', () => {
						const err = new Error('Aborted');
						err.name = 'AbortError';
						reject(err);
					});
				});
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/streamystats/uploads') {
				return {
					data: {
						uploadId: 'up-job-old',
						maxChunkBytes: 8_388_608,
						maxUncompressedBytes: 1_073_741_824,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-job-old', ready: true, uncompressedBytes: 128 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}/run') {
				return {
					data: {
						jobId: 'job-old',
						uploadId: 'up-job-old',
						dryRun: false,
						status: 'RUNNING',
						progress: { phase: 'IMPORTING_HISTORY', rowsRead: 1, historyImported: 0 },
						startedAtMs: 1000
					},
					response: new Response(null, { status: 202 })
				};
			}
			throw new Error(`Unexpected POST ${path}`);
		}) as never);

		vi.spyOn(api, 'DELETE').mockImplementation(((path: string, init?: { params?: { path?: Record<string, string> } }) => {
			if (path === '/api/v1/admin/imports/streamystats/jobs/{jobId}') {
				deleteCalls.push(`job:${init?.params?.path?.jobId}`);
				return new Promise((resolve) => {
					resolveJobDelete = () => resolve({ response: new Response(null, { status: 204 }) } as never);
				});
			}
			if (path === '/api/v1/admin/imports/streamystats/uploads/{uploadId}') {
				deleteCalls.push(`upload:${init?.params?.path?.uploadId}`);
				return new Promise((resolve) => {
					resolveUploadDelete = () => resolve({ response: new Response(null, { status: 204 }) } as never);
				});
			}
			throw new Error(`Unexpected DELETE ${path}`);
		}) as never);

		vi.spyOn(globalThis, 'fetch').mockResolvedValue(
			new Response(JSON.stringify({ uploadId: 'up-job-old', chunkIndex: 0, receivedBytes: 12 }), {
				status: 200,
				headers: { 'Content-Type': 'application/json' }
			})
		);

		render(StreamystatsImportPanel, {
			props: { servers: [makeJellyfinServer()] }
		});

		const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
		const gzFile = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'streamystats-backup.json.gz');
		await fireEvent.change(fileInput, { target: { files: [gzFile] } });
		await fireEvent.click(screen.getByRole('button', { name: /Run Import/i }));

		await waitFor(() => {
			expect(screen.getByRole('button', { name: /Cancel/i })).toBeTruthy();
		});
		await waitFor(() => {
			expect(api.GET).toHaveBeenCalledWith(
				'/api/v1/admin/imports/streamystats/jobs/{jobId}',
				expect.anything()
			);
		});

		await fireEvent.click(screen.getByRole('button', { name: /Cancel/i }));
		await waitFor(() => {
			expect(deleteCalls).toEqual(['job:job-old']);
		});

		// Wait a microtask so the aborted poll's finally block executes finishRun()
		await Promise.resolve();
		expect(fileInput.disabled).toBe(true);
		expect((screen.getByRole('button', { name: /Dry Run Preview/i }) as HTMLButtonElement).disabled).toBe(true);
		expect((screen.getByRole('button', { name: /Run Import/i }) as HTMLButtonElement).disabled).toBe(true);

		resolveJobDelete();
		await waitFor(() => {
			expect(deleteCalls).toEqual(['job:job-old', 'upload:up-job-old']);
		});
		expect(fileInput.disabled).toBe(true);

		resolveUploadDelete();
		await waitFor(() => {
			expect(screen.getByText(/Upload and import cancelled/i)).toBeTruthy();
			expect(fileInput.disabled).toBe(false);
		});
	});
});
