import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { AdminServerStatusDto } from '$api/types';
import PlaybackReportingImportPanel from './PlaybackReportingImportPanel.svelte';

function makeJellyfinServer(id = 'srv-jf-1', name = 'Home Jellyfin'): AdminServerStatusDto {
	return {
		id,
		slug: id,
		name,
		serverType: 'jellyfin',
		configured: true,
		reachable: true,
		baseUrl: 'http://jellyfin.local:8096',
		credentialSource: 'STORED_ENCRYPTED',
		machineId: `mach-${id}`,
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
		canRemove: false
	};
}

describe('PlaybackReportingImportPanel', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('uploads a file, previews user summaries and sparse-play upgrades, and flags stale preview after TZ change', async () => {
		const originalCompressionStream = globalThis.CompressionStream;
		Object.defineProperty(globalThis, 'CompressionStream', { value: undefined, configurable: true });
		try {
			vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
				if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
					return {
						data: { serverId: 'srv-jf-1', sparseNativePlayCount: 12 },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/jobs/{jobId}') {
					return {
						data: {
							jobId: 'job-pr-1',
							uploadId: 'up-pr-1',
							dryRun: true,
							status: 'COMPLETED',
							progress: { phase: 'DONE', rowsRead: 3, historyImported: 2, historyUpgraded: 1 },
							report: {
								dryRun: true,
								serverId: 'srv-jf-1',
								format: 'TSV',
								sourceTimezone: 'UTC',
								usersDiscovered: 2,
								usersUpserted: 0,
								historyRowsRead: 3,
								historyImported: 2,
								historyUpgraded: 1,
								historySkippedDuplicate: 0,
								historySkippedSemanticDuplicate: 0,
								historySkippedShort: 4,
								historySkippedUnsupportedMedia: 2,
								malformedRows: 0,
								warnings: [],
								userSummaries: [
									{
										userId: 'u1',
										externalUserId: 'abcd-1234',
										username: 'alice',
										resolvedFromServer: true,
										playsRead: 2,
										playsImported: 1,
										playsUpgraded: 1,
										playsSkippedExactDuplicate: 0,
										playsSkippedSemanticDuplicate: 0,
										playsSkippedShort: 4,
										playsSkippedUnsupportedMedia: 2,
										malformedPlays: 0
									},
									{
										userId: 'u2',
										externalUserId: '99998888',
										username: 'jellyfin-user-99998888',
										resolvedFromServer: false,
										playsRead: 1,
										playsImported: 1,
										playsUpgraded: 0,
										playsSkippedExactDuplicate: 0,
										playsSkippedSemanticDuplicate: 0,
										malformedPlays: 0
									}
								]
							},
							startedAtMs: 1_000,
							finishedAtMs: 2_000
						},
						response: new Response(null, { status: 200 })
					};
				}
				throw new Error(`Unexpected GET ${path}`);
			}) as never);

			vi.spyOn(api, 'POST').mockImplementation((async (path: string) => {
				if (path === '/api/v1/admin/imports/playback-reporting/uploads') {
					return {
						data: {
							uploadId: 'up-pr-1',
							maxChunkBytes: 8 * 1024 * 1024,
							maxUncompressedBytes: 1024 * 1024 * 1024,
							expiresAtMs: Date.now() + 60_000
						},
						response: new Response(null, { status: 201 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/finalize') {
					return {
						data: { uploadId: 'up-pr-1', ready: true, uncompressedBytes: 64, format: 'TSV' },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/run') {
					return {
						data: {
							jobId: 'job-pr-1',
							uploadId: 'up-pr-1',
							dryRun: true,
							status: 'RUNNING',
							progress: { phase: 'OPENING' },
							startedAtMs: 1_000
						},
						response: new Response(null, { status: 202 })
					};
				}
				throw new Error(`Unexpected POST ${path}`);
			}) as never);

			vi.spyOn(globalThis, 'fetch').mockResolvedValue(
				new Response(JSON.stringify({ uploadId: 'up-pr-1', chunkIndex: 0, receivedBytes: 10 }), {
					status: 200,
					headers: { 'Content-Type': 'application/json' }
				})
			);
			vi.spyOn(api, 'DELETE').mockResolvedValue({ response: new Response(null, { status: 204 }) } as never);

			const { container } = render(PlaybackReportingImportPanel, {
				props: { servers: [makeJellyfinServer()] }
			});

			await waitFor(() => {
				expect(screen.getByText(/basic server history rows/i)).toBeTruthy();
			});

			const fileInput = container.querySelector('input[type="file"]') as HTMLInputElement;
			const file = new File(['2025-01-01\tu1\ti1\tMovie\tDune\tDirectPlay\tWeb\tPC\t3600\n'], 'backup.tsv');
			await fireEvent.change(fileInput, { target: { files: [file] } });

			await fireEvent.click(screen.getByRole('button', { name: /Dry Run Preview/i }));

			await waitFor(() => {
				expect(screen.getByText('Dry-run preview')).toBeTruthy();
				expect(screen.getByText('TSV')).toBeTruthy();
				expect(screen.getAllByText('alice').length).toBeGreaterThanOrEqual(2);
				expect(screen.getAllByText('Matched').length).toBeGreaterThanOrEqual(2);
				expect(screen.getAllByText('jellyfin-user-99998888').length).toBeGreaterThanOrEqual(2);
				expect(screen.getAllByText('Legacy ID').length).toBeGreaterThanOrEqual(2);
				expect(screen.getByText('Skipped Short')).toBeTruthy();
				expect(screen.getByText('Unsupported Media')).toBeTruthy();
				expect(screen.getAllByText('Would Upgrade').length).toBeGreaterThanOrEqual(2);
			});

			const tzInput = screen.getByLabelText(/Jellyfin Server Timezone/i);
			await fireEvent.click(tzInput);
			await fireEvent.input(tzInput, { target: { value: 'America/New_York' } });
			await fireEvent.pointerUp(await screen.findByRole('option', { name: /^America\/New_York/ }));

			await waitFor(() => {
				expect(screen.getByText(/Options changed since this preview/i)).toBeTruthy();
			});
		} finally {
			Object.defineProperty(globalThis, 'CompressionStream', {
				value: originalCompressionStream,
				configurable: true
			});
		}
	});

	it('clears the previous server sparse count while switching servers or on error', async () => {
		let resolveSecond: ((value: unknown) => void) | null = null;
		let rejectSecond: ((reason: unknown) => void) | null = null;

		vi.spyOn(api, 'GET').mockImplementation((async (
			path: string,
			opts?: { params?: { path?: { serverRef?: string } } }
		) => {
			if (path !== '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
				throw new Error(`Unexpected GET ${path}`);
			}
			const serverRef = opts?.params?.path?.serverRef;
			if (serverRef === 'srv-jf-1') {
				return {
					data: { serverId: 'srv-jf-1', sparseNativePlayCount: 12 },
					response: new Response(null, { status: 200 })
				};
			}
			return new Promise((resolve, reject) => {
				resolveSecond = resolve;
				rejectSecond = reject;
			});
		}) as never);

		render(PlaybackReportingImportPanel, {
			props: {
				servers: [
					makeJellyfinServer('srv-jf-1', 'Home Jellyfin'),
					makeJellyfinServer('srv-jf-2', 'Office Jellyfin')
				]
			}
		});

		await waitFor(() => {
			expect(screen.getByText(/basic server history rows/i)).toBeTruthy();
			expect(screen.getByText('12')).toBeTruthy();
		});

		const serverSelect = screen.getByLabelText(/Target Jellyfin Server/i);
		await fireEvent.click(serverSelect);
		const officeOption = await screen.findByRole('option', { name: /Office Jellyfin/i });
		await fireEvent.pointerUp(officeOption);
		expect(serverSelect.textContent).toContain('Office Jellyfin');

		await waitFor(() => {
			expect(screen.queryByText(/basic server history rows/i)).toBeNull();
		});

		rejectSecond!(new Error('network error'));
		await waitFor(() => {
			expect(screen.queryByText(/basic server history rows/i)).toBeNull();
		});
		expect(resolveSecond).toBeTruthy();
	});

	it('keeps timezone selection constrained to valid IANA zones via combobox and cancels active backend jobs cleanly', async () => {
		const originalCompressionStream = globalThis.CompressionStream;
		Object.defineProperty(globalThis, 'CompressionStream', { value: undefined, configurable: true });
		try {
			const deleteCalls: string[] = [];
			let submittedTimezone: string | null = null;
			vi.spyOn(api, 'GET').mockImplementation((async (path: string, opts?: { signal?: AbortSignal }) => {
				if (path === '/api/v1/admin/imports/servers/{serverRef}/sparse-count') {
					return {
						data: { serverId: 'srv-jf-1', sparseNativePlayCount: 0 },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/jobs/{jobId}') {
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

			vi.spyOn(api, 'POST').mockImplementation((async (
				path: string,
				opts?: { body?: { sourceTimezone?: string } }
			) => {
				if (path === '/api/v1/admin/imports/playback-reporting/uploads') {
					return {
						data: {
							uploadId: 'up-pr-cancel',
							maxChunkBytes: 8 * 1024 * 1024,
							maxUncompressedBytes: 1024 * 1024 * 1024,
							expiresAtMs: Date.now() + 60_000
						},
						response: new Response(null, { status: 201 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/finalize') {
					return {
						data: { uploadId: 'up-pr-cancel', ready: true, uncompressedBytes: 64, format: 'TSV' },
						response: new Response(null, { status: 200 })
					};
				}
				if (path === '/api/v1/admin/imports/playback-reporting/uploads/{uploadId}/run') {
					submittedTimezone = opts?.body?.sourceTimezone ?? null;
					return {
						data: {
							jobId: 'job-pr-cancel',
							uploadId: 'up-pr-cancel',
							dryRun: false,
							status: 'RUNNING',
							progress: { phase: 'IMPORTING_HISTORY', rowsRead: 1, historyImported: 0 },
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
				new Response(JSON.stringify({ uploadId: 'up-pr-cancel', chunkIndex: 0, receivedBytes: 10 }), {
					status: 200,
					headers: { 'Content-Type': 'application/json' }
				})
			);

			const { container } = render(PlaybackReportingImportPanel, {
				props: { servers: [makeJellyfinServer()] }
			});

			const fileInput = container.querySelector('input[type="file"]') as HTMLInputElement;
			const file = new File(['2025-01-01\tu1\ti1\tMovie\tDune\tDirectPlay\tWeb\tPC\t3600\n'], 'backup.tsv');
			await fireEvent.change(fileInput, { target: { files: [file] } });

			// Unmatched search shows empty status and snaps back on Escape so invalid strings cannot be submitted
			const tzInput = screen.getByLabelText(/Jellyfin Server Timezone/i) as HTMLInputElement;
			await fireEvent.click(tzInput);
			await fireEvent.input(tzInput, { target: { value: 'Mars/Phobos' } });
			expect((await screen.findByRole('status')).textContent).toContain('No matching timezones');
			await fireEvent.keyDown(tzInput, { key: 'Escape' });
			await waitFor(() => {
				expect(tzInput.value).toBe('UTC (UTC+0)');
			});

			// Select Europe/Berlin via combobox, start import, verify payload timezone, then cancel -> DELETEs job + staged upload
			await fireEvent.click(tzInput);
			await fireEvent.input(tzInput, { target: { value: 'Berlin' } });
			await fireEvent.pointerUp(await screen.findByRole('option', { name: /^Europe\/Berlin/ }));

			await fireEvent.click(screen.getByRole('button', { name: /Run Import/i }));
			await waitFor(() => {
				expect(submittedTimezone).toBe('Europe/Berlin');
				expect(api.GET).toHaveBeenCalledWith(
					'/api/v1/admin/imports/playback-reporting/jobs/{jobId}',
					expect.anything()
				);
			});
			await fireEvent.click(screen.getByRole('button', { name: /^Cancel$/i }));
			await waitFor(() => {
				expect(deleteCalls).toContain('/api/v1/admin/imports/playback-reporting/jobs/{jobId}:job-pr-cancel');
				expect(deleteCalls).toContain('/api/v1/admin/imports/playback-reporting/uploads/{uploadId}:up-pr-cancel');
			});
		} finally {
			Object.defineProperty(globalThis, 'CompressionStream', {
				value: originalCompressionStream,
				configurable: true
			});
		}
	});
});
