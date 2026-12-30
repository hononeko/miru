import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminServerStatusDto } from '$api/types';
import { testApiKey } from '$testing/testCredentials';
import TautulliImportPanel from './TautulliImportPanel.svelte';

function makePlexServer(overrides: Partial<AdminServerStatusDto> = {}): AdminServerStatusDto {
	return {
		id: 'srv-plex-1',
		slug: 'plex-home',
		name: 'Home Plex',
		serverType: 'plex',
		configured: true,
		reachable: true,
		baseUrl: 'http://plex.local:32400',
		credentialSource: 'STORED_ENCRYPTED',
		machineId: 'mach-plex-1',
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
			historyExportMode: 'PER_PLAY_LOG',
			supportedMediaTypes: ['movie', 'episode']
		},
		envManaged: false,
		canDisconnect: true,
		canRemove: false,
		...overrides
	};
}

describe('TautulliImportPanel bug-hunt regressions (B-18, B-27)', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('disables file input during active import and preserves server-side import on unmount (B-18)', async () => {
		const deletedUploadIds: string[] = [];
		let pollStarted!: () => void;
		const pollStartedPromise = new Promise<void>((resolve) => {
			pollStarted = resolve;
		});

		vi.spyOn(api, 'GET').mockImplementation((async (path: string, opts?: { signal?: AbortSignal }) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-plex-1', sparseNativePlayCount: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
				pollStarted();
				return new Promise((_resolve, reject) => {
					opts?.signal?.addEventListener(
						'abort',
						() => reject(new DOMException('Aborted', 'AbortError')),
						{ once: true }
					);
				});
			}
			throw new Error(`Unexpected api.GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads') {
				return {
					data: {
						uploadId: 'up-active',
						maxChunkBytes: 8 * 1024 * 1024,
						maxUncompressedBytes: 1024 * 1024 * 1024,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-active', ready: true, uncompressedBytes: 16 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/run') {
				return {
					data: {
						jobId: 'job-active',
						uploadId: 'up-active',
						dryRun: false,
						status: 'RUNNING',
						progress: {
							phase: 'IMPORTING_HISTORY',
							rowsRead: 10,
							historyImported: 5,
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

		vi.spyOn(api, 'DELETE').mockImplementation((async (
			path: string,
			opts?: { params?: { path?: { uploadId?: string } } }
		) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}' && opts?.params?.path?.uploadId) {
				deletedUploadIds.push(opts.params.path.uploadId);
			}
			return { response: new Response(null, { status: 204 }) };
		}) as never);

		vi.spyOn(globalThis, 'fetch').mockImplementation((async (input: RequestInfo | URL, init?: RequestInit) => {
			const url = String(input);
			const method = init?.method ?? 'GET';
			if (url.includes('/chunks/') && method === 'PUT') {
				return new Response(
					JSON.stringify({ uploadId: 'up-active', chunkIndex: 0, receivedBytes: 16 }),
					{ status: 200 }
				);
			}
			throw new Error(`Unexpected fetch ${method} ${url}`);
		}) as never);

		const { container, unmount } = render(TautulliImportPanel, {
			props: { servers: [makePlexServer()] }
		});

		const fileInput = container.querySelector('input[type="file"]') as HTMLInputElement;
		const dbFile = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'tautulli.db.gz');
		Object.defineProperty(fileInput, 'files', { value: [dbFile], configurable: true });
		await fireEvent.change(fileInput);

		await fireEvent.click(screen.getByRole('button', { name: 'Run Import' }));
		await pollStartedPromise;

		// File input must be disabled while import is actively running
		expect(fileInput.disabled).toBe(true);

		// Unmounting (e.g., switching admin sub-tab) must abort polling WITHOUT deleting the active server upload/job
		unmount();
		expect(deletedUploadIds).toEqual([]);
	});

	it('clears previous dry-run report when selecting a different valid database file (B-27)', async () => {
		const completedJob = {
			jobId: 'job-dry',
			uploadId: 'up-dry',
			dryRun: true,
			status: 'COMPLETED',
			progress: {
				phase: 'DONE',
				rowsRead: 12,
				historyImported: 9,
				historySkippedDuplicate: 3,
				malformedRows: 0
			},
			report: {
				dryRun: true,
				serverId: 'srv-plex-1',
				usersDiscovered: 2,
				usersUpserted: 0,
				historyRowsRead: 12,
				historyImported: 9,
				historySkippedDuplicate: 3,
				malformedRows: 0,
				warnings: []
			},
			startedAtMs: 1_000,
			finishedAtMs: 1_500
		};

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-plex-1', sparseNativePlayCount: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
				return { data: completedJob, response: new Response(null, { status: 200 }) };
			}
			throw new Error(`Unexpected api.GET ${path}`);
		}) as never);

		vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/tautulli/uploads') {
				return {
					data: {
						uploadId: 'up-dry',
						maxChunkBytes: 8 * 1024 * 1024,
						maxUncompressedBytes: 1024 * 1024 * 1024,
						expiresAtMs: Date.now() + 60_000
					},
					response: new Response(null, { status: 201 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize') {
				return {
					data: { uploadId: 'up-dry', ready: true, uncompressedBytes: 16 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/run') {
				return { data: completedJob, response: new Response(null, { status: 202 }) };
			}
			throw new Error(`Unexpected api.POST ${path}`);
		}) as never);

		vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);

		vi.spyOn(globalThis, 'fetch').mockImplementation((async (input: RequestInfo | URL, init?: RequestInit) => {
			const url = String(input);
			const method = init?.method ?? 'GET';
			if (url.includes('/chunks/') && method === 'PUT') {
				return new Response(
					JSON.stringify({ uploadId: 'up-dry', chunkIndex: 0, receivedBytes: 4 }),
					{ status: 200 }
				);
			}
			throw new Error(`Unexpected fetch ${method} ${url}`);
		}) as never);

		const { container } = render(TautulliImportPanel, {
			props: { servers: [makePlexServer()] }
		});
		const fileInput = container.querySelector('input[type="file"]') as HTMLInputElement;
		const fileA = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'file-a.db.gz');
		Object.defineProperty(fileInput, 'files', { value: [fileA], configurable: true });
		await fireEvent.change(fileInput);

		await fireEvent.click(screen.getByRole('button', { name: 'Dry Run Preview' }));
		await waitFor(() => {
			expect(screen.getByText('Dry-run preview')).toBeTruthy();
		});

		// Picking a different valid file must immediately clear the stale report
		const fileB = new File([new Uint8Array([0x1f, 0x8b, 0x08, 0x00])], 'file-b.db.gz');
		Object.defineProperty(fileInput, 'files', { value: [fileB], configurable: true });
		await fireEvent.change(fileInput);

		expect(screen.queryByText('Dry-run preview')).toBeNull();
	});

	it('supports live Tautulli HTTP API import with trade-off notice, determinate progress, and final report', async () => {
		let pollCalls = 0;
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-plex-1', sparseNativePlayCount: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
				pollCalls += 1;
				if (pollCalls === 1) {
					return {
						data: {
							jobId: 'job-api-99',
							dryRun: false,
							status: 'RUNNING',
							progress: {
								phase: 'IMPORTING_HISTORY',
								rowsRead: 500,
								totalRows: 1000,
								historyImported: 480,
								historySkippedDuplicate: 20,
								malformedRows: 0
							},
							startedAtMs: 1_000
						},
						response: new Response(null, { status: 200 })
					};
				}
				return {
					data: {
						jobId: 'job-api-99',
						dryRun: false,
						status: 'COMPLETED',
						progress: {
							phase: 'DONE',
							rowsRead: 1000,
							totalRows: 1000,
							historyImported: 980,
							historySkippedDuplicate: 20,
							malformedRows: 0
						},
						report: {
							dryRun: false,
							serverId: 'srv-plex-1',
							usersDiscovered: 4,
							usersUpserted: 4,
							historyRowsRead: 1000,
							historyImported: 980,
							historySkippedDuplicate: 20,
							malformedRows: 0,
							warnings: []
						},
						startedAtMs: 1_000,
						finishedAtMs: 2_500
					},
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected api.GET ${path}`);
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				jobId: 'job-api-99',
				dryRun: false,
				status: 'RUNNING',
				progress: {
					phase: 'IMPORTING_HISTORY',
					rowsRead: 500,
					totalRows: 1000,
					historyImported: 480,
					historySkippedDuplicate: 20,
					malformedRows: 0
				},
				startedAtMs: 1_000
			},
			response: new Response(null, { status: 202 })
		} as never);

		const onImportCompleted = vi.fn();
		render(TautulliImportPanel, {
			props: { servers: [makePlexServer()], onImportCompleted }
		});

		await fireEvent.click(screen.getByRole('radio', { name: 'Live Tautulli API' }));

		// Explicit trade-off notice is visible in Live API mode
		expect(screen.getByText(/omits detailed codec, resolution, subtitle, and hardware-transcode metadata/i)).toBeTruthy();

		const urlInput = screen.getByLabelText('Tautulli Base URL') as HTMLInputElement;
		const keyInput = screen.getByLabelText('Tautulli API Key') as HTMLInputElement;
		expect(keyInput.type).toBe('password');

		await fireEvent.input(urlInput, { target: { value: 'http://tautulli.lan:8181' } });
		await fireEvent.input(keyInput, { target: { value: 'tautulli-secret-key' } });

		await fireEvent.click(screen.getByRole('button', { name: 'Run Import' }));

		await waitFor(() => {
			expect(screen.getByText('50%')).toBeTruthy();
			expect(screen.getByText(/500 \/ 1,000 rows read/)).toBeTruthy();
		});

		await waitFor(
			() => {
				expect(screen.getByText('Import complete')).toBeTruthy();
			},
			{ timeout: 3000 }
		);

		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/tautulli/api/jobs',
			expect.objectContaining({
				body: expect.objectContaining({
					baseUrl: 'http://tautulli.lan:8181',
					apiKey: 'tautulli-secret-key',
					dryRun: false,
					upgradeSparsePlays: true,
					deduplicateExistingPlays: true
				})
			})
		);
		expect(screen.getByText('980')).toBeTruthy();
		expect(onImportCompleted).toHaveBeenCalledTimes(1);
	});

	it('keeps Run Import label unchanged during dry run, warns on stale options, and submits Live API via form Enter', async () => {
		let releasePoll!: () => void;
		const pollPaused = new Promise<void>((resolve) => {
			releasePoll = resolve;
		});

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				jobId: 'job-dry-1',
				dryRun: true,
				status: 'RUNNING',
				progress: {
					phase: 'FETCHING_HISTORY',
					rowsRead: 5,
					totalRows: 10,
					historyImported: 0,
					historySkippedDuplicate: 0,
					malformedRows: 0
				},
				startedAtMs: 1_000
			},
			response: new Response(null, { status: 202 })
		} as never);

		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				return {
					data: { serverId: 'srv-plex-1', sparseNativePlayCount: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
				await pollPaused;
				return {
					data: {
						jobId: 'job-dry-1',
						dryRun: true,
						status: 'COMPLETED',
						progress: {
							phase: 'DONE',
							rowsRead: 10,
							totalRows: 10,
							historyImported: 4,
							historySkippedDuplicate: 6,
							malformedRows: 0
						},
						report: {
							dryRun: true,
							serverId: 'srv-plex-1',
							usersDiscovered: 2,
							usersUpserted: 0,
							historyRowsRead: 10,
							historyImported: 4,
							historySkippedDuplicate: 6,
							malformedRows: 0,
							warnings: []
						},
						startedAtMs: 1_000,
						finishedAtMs: 1_500
					},
					response: new Response(null, { status: 200 })
				};
			}
			throw new Error(`Unexpected api.GET ${path}`);
		}) as never);

		render(TautulliImportPanel, {
			props: { servers: [makePlexServer()] }
		});

		await fireEvent.click(screen.getByRole('radio', { name: 'Live Tautulli API' }));
		const urlInput = screen.getByLabelText('Tautulli Base URL') as HTMLInputElement;
		const keyInput = screen.getByLabelText('Tautulli API Key') as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'http://tautulli.lan:8181' } });
		await fireEvent.input(keyInput, { target: { value: 'secret-key' } });

		// Submitting the <form> triggers Dry Run Preview
		await fireEvent.submit(urlInput.closest('form') as HTMLFormElement);

		// While dry run is in progress, Dry Run button says Previewing… and Run Import stays Run Import (never Importing…)
		await waitFor(() => expect(screen.getByRole('button', { name: /Previewing…/ })).toBeTruthy());
		expect(screen.getByRole('button', { name: 'Run Import' })).toBeTruthy();
		expect(screen.queryByRole('button', { name: /Importing…/ })).toBeNull();
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/imports/tautulli/api/jobs',
			expect.objectContaining({
				body: expect.objectContaining({ dryRun: true })
			})
		);

		releasePoll();
		await waitFor(() => expect(screen.getByText('Dry-run preview')).toBeTruthy());

		// Toggling an import option after dry run surfaces a stale-preview warning
		await fireEvent.click(screen.getByRole('button', { name: /Import options/i }));
		await fireEvent.click(screen.getByRole('switch', { name: 'Upgrade basic server history plays' }));
		await waitFor(() => expect(screen.getByText(/Options changed since this preview/i)).toBeTruthy());
	});

	it('shows a clear notice when no Plex servers are connected', () => {
		render(TautulliImportPanel, { props: { servers: [] } });
		expect(screen.getByText(/No Plex server is connected yet/i)).toBeTruthy();
	});

	it('wipes API key and resets reveal toggle when switching from Live Tautulli API back to SQLite File mode', async () => {
		const sampleKey = testApiKey('tautulli');
		render(TautulliImportPanel, { props: { servers: [makePlexServer()] } });
		await fireEvent.click(screen.getByRole('radio', { name: 'Live Tautulli API' }));
		const keyInput = screen.getByLabelText('Tautulli API Key') as HTMLInputElement;
		await fireEvent.input(keyInput, { target: { value: sampleKey } });
		expect(keyInput.value).toBe(sampleKey);
		expect(keyInput.type).toBe('password');

		await fireEvent.click(screen.getByRole('button', { name: 'Show Tautulli API key' }));
		expect(keyInput.type).toBe('text');

		await fireEvent.click(screen.getByRole('radio', { name: 'SQLite File' }));
		await fireEvent.click(screen.getByRole('radio', { name: 'Live Tautulli API' }));
		const keyInputAfter = screen.getByLabelText('Tautulli API Key') as HTMLInputElement;
		expect(keyInputAfter.value).toBe('');
		expect(keyInputAfter.type).toBe('password');
	});

	it('cancels active SQLite backend import job and deletes staged upload on Cancel', async () => {
		const originalCompressionStream = globalThis.CompressionStream;
		Object.defineProperty(globalThis, 'CompressionStream', { value: undefined, configurable: true });
		try {
			const deleteCalls: string[] = [];
			vi.spyOn(api, 'GET').mockImplementation((async (path: string, opts?: { signal?: AbortSignal }) => {
				if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
					return {
						data: { serverId: 'srv-plex-1', sparseNativePlayCount: 0 },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/tautulli/jobs/{jobId}') {
					return new Promise((_resolve, reject) => {
						opts?.signal?.addEventListener('abort', () => {
							const err = new Error('Aborted');
							err.name = 'AbortError';
							reject(err);
						});
					});
				}
				throw new Error(`Unexpected GET ${path}`);
			}) as never);

			vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
				if (path === '/api/v1/admin/imports/tautulli/uploads') {
					return {
						data: {
							uploadId: 'up-tt-cancel',
							maxChunkBytes: 8 * 1024 * 1024,
							maxUncompressedBytes: 1024 * 1024 * 1024,
							expiresAtMs: Date.now() + 60_000
						},
						response: new Response(null, { status: 201 })
					};
				}
				if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/finalize') {
					return {
						data: { uploadId: 'up-tt-cancel', ready: true, uncompressedBytes: 128 },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/tautulli/uploads/{uploadId}/run') {
					return {
						data: {
							jobId: 'job-tt-sqlite-cancel',
							uploadId: 'up-tt-cancel',
							dryRun: false,
							status: 'RUNNING',
							progress: { phase: 'IMPORTING_HISTORY', rowsRead: 2, historyImported: 0, historySkippedDuplicate: 0, malformedRows: 0 },
							startedAtMs: 1_000
						},
						response: new Response(null, { status: 202 })
					};
				}
				throw new Error(`Unexpected POST ${path}`);
			}) as never);

			vi.spyOn(api, 'DELETE').mockImplementation((async (path: string, opts?: { params?: { path?: Record<string, string> } }) => {
				deleteCalls.push(`${path}:${opts?.params?.path?.jobId ?? opts?.params?.path?.uploadId}`);
				return { response: new Response(null, { status: 204 }) };
			}) as never);

			vi.spyOn(globalThis, 'fetch').mockResolvedValue(
				new Response(JSON.stringify({ uploadId: 'up-tt-cancel', chunkIndex: 0, receivedBytes: 16 }), {
					status: 200,
					headers: { 'Content-Type': 'application/json' }
				})
			);

			render(TautulliImportPanel, { props: { servers: [makePlexServer()] } });
			const fileInput = document.querySelector('input[type="file"]') as HTMLInputElement;
			const dbFile = new File(['SQLite format 3\0'], 'tautulli.db');
			await fireEvent.change(fileInput, { target: { files: [dbFile] } });
			await fireEvent.click(screen.getByRole('button', { name: 'Run Import' }));

			await waitFor(() => {
				expect(api.GET).toHaveBeenCalledWith(
					'/api/v1/admin/imports/tautulli/jobs/{jobId}',
					expect.anything()
				);
			});
			await fireEvent.click(screen.getByRole('button', { name: /^Cancel$/i }));

			await waitFor(() => {
				expect(deleteCalls).toContain('/api/v1/admin/imports/tautulli/jobs/{jobId}:job-tt-sqlite-cancel');
				expect(deleteCalls).toContain('/api/v1/admin/imports/tautulli/uploads/{uploadId}:up-tt-cancel');
			});
		} finally {
			Object.defineProperty(globalThis, 'CompressionStream', {
				value: originalCompressionStream,
				configurable: true
			});
		}
	});
});
