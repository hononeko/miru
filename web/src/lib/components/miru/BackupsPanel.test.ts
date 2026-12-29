import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	BackupOverviewResponse,
	BackupRecordDto,
	BackupS3ConfigResponse,
	BackupVerificationResponse
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import BackupsPanel from './BackupsPanel.svelte';

function makeBackup(overrides: Partial<BackupRecordDto> = {}): BackupRecordDto {
	return {
		id: 'miru-backup-20261214T120000Z-manual-abcd1234',
		filename: 'miru-backup-20261214T120000Z-manual-abcd1234.db.gz',
		trigger: 'manual',
		createdAtMs: 1_765_713_600_000,
		compressedSizeBytes: 2_097_152,
		uncompressedSizeBytes: 10_485_760,
		sha256: '0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef',
		uncompressedSha256: 'fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210',
		schemaVersion: '64',
		appVersion: '2.1.0',
		verified: true,
		verifiedAtMs: 1_765_713_601_000,
		note: 'Pre-upgrade snapshot',
		location: 'local',
		encrypted: false,
		s3Key: null,
		s3Error: null,
		...overrides
	};
}

function makeS3Config(overrides: Partial<BackupS3ConfigResponse> = {}): BackupS3ConfigResponse {
	return {
		configured: false,
		enabled: false,
		envManaged: false,
		endpoint: null,
		region: 'us-east-1',
		bucket: null,
		prefix: 'miru/backups/',
		accessKeyIdPreview: null,
		hasCredentials: false,
		forcePathStyle: false,
		storageMode: 'mirror',
		clientEncryption: false,
		encryptionKeyConfigured: true,
		retentionCount: null,
		retentionDays: null,
		updatedAtMs: null,
		...overrides
	};
}

function makeOverview(overrides: Partial<BackupOverviewResponse> = {}): BackupOverviewResponse {
	return {
		supported: true,
		dialect: 'sqlite',
		unsupportedReason: null,
		backupDir: '/data/backups',
		usableSpaceBytes: 10 * 1024 * 1024 * 1024,
		databaseSizeBytes: 12 * 1024 * 1024,
		totalBackupBytes: 2_097_152,
		backupInProgress: false,
		backups: [makeBackup()],
		schedule: {
			enabled: true,
			cronExpression: '0 3 * * *',
			defaultCronExpression: '0 3 * * *',
			runOnStartup: false,
			defaultRunOnStartup: false,
			isRunning: false,
			nextRunAtMs: 1_765_767_600_000,
			lastRunAtMs: 1_765_681_200_000,
			lastStatus: 'SUCCEEDED',
			lastDurationMs: 420,
			lastSummary: 'Created miru-backup-20261214T030000Z-scheduled-aaaa1111.db.gz (2.0 MiB, verified)',
			lastError: null
		},
		retention: {
			retentionCount: 7,
			defaultRetentionCount: 7,
			retentionDays: 30,
			defaultRetentionDays: 30,
			countOverridden: false,
			daysOverridden: false
		},
		s3Enabled: false,
		s3DegradedReason: null,
		...overrides
	};
}

function mockOk<T>(data: T) {
	return Promise.resolve({
		data,
		error: undefined,
		response: new Response(null, { status: 200 })
	} as never);
}

describe('BackupsPanel', () => {
	let getSpy: ReturnType<typeof vi.spyOn>;
	let postSpy: ReturnType<typeof vi.spyOn>;
	let putSpy: ReturnType<typeof vi.spyOn>;
	let patchSpy: ReturnType<typeof vi.spyOn>;
	let deleteSpy: ReturnType<typeof vi.spyOn>;

	beforeEach(() => {
		clearRouteCache();
		getSpy = vi.spyOn(api, 'GET');
		postSpy = vi.spyOn(api, 'POST');
		putSpy = vi.spyOn(api, 'PUT');
		patchSpy = vi.spyOn(api, 'PATCH');
		deleteSpy = vi.spyOn(api, 'DELETE');
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders SQLite storage summary, backup inventory, and supports creating & verifying a backup', async () => {
		const initial = makeOverview();
		const created = makeBackup({
			id: 'miru-backup-20261214T130000Z-manual-efgh5678',
			filename: 'miru-backup-20261214T130000Z-manual-efgh5678.db.gz',
			note: 'Before migration'
		});
		const afterCreate = makeOverview({ backups: [created, ...initial.backups] });
		const verification: BackupVerificationResponse = {
			id: initial.backups[0].id,
			filename: initial.backups[0].filename,
			valid: true,
			checksumMatched: true,
			computedSha256: initial.backups[0].sha256!,
			uncompressedSha256: initial.backups[0].uncompressedSha256!,
			quickCheckOk: true,
			quickCheckMessage: 'ok',
			schemaVersion: '64',
			verifiedAtMs: 1_765_714_000_000,
			durationMs: 42
		};

		let overviewCalls = 0;
		getSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups/s3') return mockOk(makeS3Config());
			if (path === '/api/v1/admin/backups') {
				overviewCalls += 1;
				return mockOk(overviewCalls === 1 ? initial : afterCreate);
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);
		postSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups') return mockOk(created);
			if (path === '/api/v1/admin/backups/{id}/verify') return mockOk(verification);
			throw new Error(`Unexpected POST ${path}`);
		}) as never);

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getAllByText(initial.backups[0].filename).length).toBeGreaterThan(0);
		});
		expect(screen.getByText('/data/backups')).toBeTruthy();
		expect(screen.getAllByText('Pre-upgrade snapshot').length).toBeGreaterThan(0);

		// Open create modal and submit with note
		const createButtons = screen.getAllByRole('button', { name: /Create Backup/i });
		await fireEvent.click(createButtons[0]);

		const noteInput = await screen.findByLabelText(/Optional note/i);
		await fireEvent.input(noteInput, { target: { value: 'Before migration' } });
		const modalSubmit = screen
			.getAllByRole('button', { name: /Create Backup/i })
			.find((btn) => btn.getAttribute('type') === 'submit');
		expect(modalSubmit).toBeTruthy();
		await fireEvent.click(modalSubmit!);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/backups', {
				body: { note: 'Before migration' }
			});
		});

		// Verify existing backup
		const verifyBtn = screen.getByRole('button', {
			name: `Verify ${initial.backups[0].filename}`
		});
		await fireEvent.click(verifyBtn);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/backups/{id}/verify', {
				params: { path: { id: initial.backups[0].id } }
			});
			expect(screen.getByText(/SHA-256 and SQLite integrity check passed/i)).toBeTruthy();
		});
	});

	it('renders PostgreSQL unsupported guidance with pg_dump and CloudNativePG snippets using horizontal OverlayScrollbar', async () => {
		vi.spyOn(window, 'matchMedia').mockImplementation(
			(query: string) =>
				({
					matches: query.includes('pointer: fine'),
					media: query,
					onchange: null,
					addEventListener: vi.fn(),
					removeEventListener: vi.fn(),
					addListener: vi.fn(),
					removeListener: vi.fn(),
					dispatchEvent: vi.fn()
				}) as unknown as MediaQueryList
		);

		getSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups/s3') return mockOk(makeS3Config());
			if (path === '/api/v1/admin/backups') {
				return mockOk(
					makeOverview({
						supported: false,
						dialect: 'postgres',
						unsupportedReason: 'Built-in backups are only available for file-backed SQLite databases.',
						backupDir: null,
						usableSpaceBytes: null,
						databaseSizeBytes: null,
						totalBackupBytes: 0,
						backups: [],
						schedule: null,
						retention: null
					})
				);
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getByText(/Built-in Backups Unavailable \(POSTGRES\)/i)).toBeTruthy();
		});
		expect(screen.getAllByText(/pg_dump --format=custom/i).length).toBeGreaterThan(0);
		expect(screen.getAllByText(/ScheduledBackup/i).length).toBeGreaterThan(0);
		expect(screen.queryByRole('button', { name: /Create Backup/i })).toBeNull();

		// Ensure PostgreSQL example cards constrain width on mobile so long pg_dump lines scroll inside <pre>
		const pgCopyBtn = screen.getByRole('button', { name: 'Copy pg_dump command' });
		const cnpgCopyBtn = screen.getByRole('button', { name: 'Copy CloudNativePG manifest' });
		expect(pgCopyBtn.className).toContain('shrink-0');
		expect(cnpgCopyBtn.className).toContain('shrink-0');

		const pgCard = pgCopyBtn.closest('div.rounded-lg');
		const cnpgCard = cnpgCopyBtn.closest('div.rounded-lg');
		expect(pgCard?.className).toContain('min-w-0');
		expect(cnpgCard?.className).toContain('min-w-0');
		expect(pgCard?.parentElement?.className).toContain('grid-cols-1');

		for (const pre of [pgCard?.querySelector('pre'), cnpgCard?.querySelector('pre')]) {
			expect(pre).toBeTruthy();
			expect(pre?.getAttribute('tabindex')).toBe('0');
			expect(pre?.className).toContain('miru-overlay-scroll');
			expect(pre?.className).toContain('overflow-x-auto');
			expect(pre?.className).toContain('max-w-full');
			expect(pre?.className).toContain('rounded-md');
			expect(pre?.className).toContain('bg-canvas');
			expect(pre?.className).not.toContain('pb-4');
			expect(pre?.parentElement?.className).toContain('relative');
			expect(pre?.parentElement?.className).not.toContain('overflow-hidden');

			Object.defineProperty(pre!, 'clientWidth', { configurable: true, value: 320 });
			Object.defineProperty(pre!, 'scrollWidth', { configurable: true, value: 760 });
			window.dispatchEvent(new Event('resize'));
			await waitFor(() => {
				const rail = pre?.parentElement?.querySelector('[data-orientation="horizontal"]');
				expect(rail?.getAttribute('data-visible')).toBe('true');
				expect(pre?.className).toContain('pb-4');
			});
		}
	});

	it('deletes a backup via ConfirmDestructiveButton', async () => {
		const initial = makeOverview();
		const afterDelete = makeOverview({ backups: [], totalBackupBytes: 0 });
		let overviewCalls = 0;
		getSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups/s3') return mockOk(makeS3Config());
			if (path === '/api/v1/admin/backups') {
				overviewCalls += 1;
				return mockOk(overviewCalls === 1 ? initial : afterDelete);
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);
		deleteSpy.mockReturnValue(mockOk(undefined));

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getAllByText(initial.backups[0].filename).length).toBeGreaterThan(0);
		});

		const deleteTrigger = screen.getAllByRole('button', {
			name: `Delete ${initial.backups[0].filename}`
		})[0];
		await fireEvent.click(deleteTrigger);

		const confirmBtn = await screen.findByRole('button', { name: /^Hold to delete backup$/i });
		await fireEvent.pointerDown(confirmBtn, { button: 0, pointerType: 'mouse', pointerId: 1 });

		await waitFor(
			() => {
				expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/backups/{id}', {
					params: { path: { id: initial.backups[0].id }, query: { location: 'local' } }
				});
			},
			{ timeout: 2500 }
		);
	});

	it('configures automatic backup schedule/retention policy and loads run history', async () => {
		const initial = makeOverview();
		const updated = makeOverview({
			schedule: {
				...initial.schedule!,
				cronExpression: '0 */12 * * *'
			},
			retention: {
				...initial.retention!,
				retentionCount: 14,
				countOverridden: true
			}
		});
		getSpy.mockImplementation(((path: string, init?: { params?: { query?: { cursor?: string } } }) => {
			if (path === '/api/v1/admin/backups/s3') return mockOk(makeS3Config());
			if (path === '/api/v1/admin/backups') return mockOk(initial);
			if (path === '/api/v1/admin/jobs/{id}/runs') {
				const cursor = init?.params?.query?.cursor;
				if (!cursor) {
					return mockOk({
						runs: [
							{
								id: 'run-1',
								jobId: 'database_backup',
								triggerType: 'CRON',
								startedAtMs: 1_765_681_200_000,
								finishedAtMs: 1_765_681_200_420,
								durationMs: 420,
								status: 'SUCCEEDED',
								summary: 'Created miru-backup-test.db.gz (2.0 MiB, verified)',
								errorDetail: null
							}
						],
						nextCursor: 'backup-cursor-1',
						hasMore: true
					});
				}
				return mockOk({
					runs: [
						{
							id: 'run-2',
							jobId: 'database_backup',
							triggerType: 'MANUAL',
							startedAtMs: 1_765_594_800_000,
							finishedAtMs: 1_765_594_800_310,
							durationMs: 310,
							status: 'SUCCEEDED',
							summary: 'Created miru-backup-older.db.gz (1.9 MiB, verified)',
							errorDetail: null
						}
					],
					nextCursor: null,
					hasMore: false
				});
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);
		patchSpy.mockReturnValue(mockOk(updated));

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getByText('Automatic Backups')).toBeTruthy();
		});
		expect(screen.getByText(/Daily at 03:00 UTC · Keep last 7 \/ 30 days/i)).toBeTruthy();

		// Open Configure sheet, select Every 12 hours preset, change count to 14, and save
		await fireEvent.click(screen.getByRole('button', { name: /^Configure$/i }));
		await fireEvent.click(await screen.findByRole('button', { name: /Every 12 hours/i }));
		const countInput = screen.getByLabelText(/Keep last N scheduled/i);
		await fireEvent.input(countInput, { target: { value: '14' } });
		await fireEvent.click(screen.getByRole('button', { name: /Save Policy/i }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/backups/policy', {
				body: {
					cronExpression: '0 */12 * * *',
					runOnStartup: false,
					retentionCount: 14,
					retentionDays: 30
				}
			});
		});

		// Open Run History sheet and load older page
		await fireEvent.click(screen.getByRole('button', { name: /Run History/i }));
		await waitFor(() => {
			expect(screen.getByText(/Created miru-backup-test\.db\.gz \(2\.0 MB, verified\)/i)).toBeTruthy();
		});
		const loadMoreBtn = screen.getByRole('button', { name: 'Load more runs' });
		await fireEvent.click(loadMoreBtn);
		await waitFor(() => {
			expect(screen.getByText(/Created miru-backup-older\.db\.gz \(1\.9 MB, verified\)/i)).toBeTruthy();
		});
		expect(screen.queryByRole('button', { name: 'Load more runs' })).toBeNull();
	});

	it('mounts horizontal OverlayScrollbar on the Docker Compose offline restore snippet', async () => {
		vi.spyOn(window, 'matchMedia').mockImplementation(
			(query: string) =>
				({
					matches: query.includes('pointer: fine'),
					media: query,
					onchange: null,
					addEventListener: vi.fn(),
					removeEventListener: vi.fn(),
					addListener: vi.fn(),
					removeListener: vi.fn(),
					dispatchEvent: vi.fn()
				}) as unknown as MediaQueryList
		);

		getSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups/s3') return mockOk(makeS3Config());
			if (path === '/api/v1/admin/backups') return mockOk(makeOverview());
			throw new Error(`Unexpected GET ${path}`);
		}) as never);

		render(BackupsPanel);
		const copyBtn = await screen.findByRole('button', { name: 'Copy offline restore commands' });
		const pre = copyBtn.closest('div.rounded-lg')?.querySelector('pre');
		expect(pre?.getAttribute('tabindex')).toBe('0');
		expect(pre?.className).toContain('miru-overlay-scroll');
		expect(pre?.className).toContain('overflow-x-auto');
		expect(pre?.className).toContain('rounded-md');
		expect(pre?.className).toContain('bg-canvas');
		expect(pre?.className).not.toContain('pb-4');
		expect(pre?.parentElement?.className).toContain('relative');
		expect(pre?.parentElement?.className).not.toContain('overflow-hidden');

		Object.defineProperty(pre!, 'clientWidth', { configurable: true, value: 280 });
		Object.defineProperty(pre!, 'scrollWidth', { configurable: true, value: 640 });
		window.dispatchEvent(new Event('resize'));
		await waitFor(() => {
			const rail = pre?.parentElement?.querySelector('[data-orientation="horizontal"]');
			expect(rail?.getAttribute('data-visible')).toBe('true');
			expect(pre?.className).toContain('pb-4');
		});
	});

	it('renders Off-Site S3 card, configures S3 target with Test Connection, shows degraded banner & Upload to S3', async () => {
		const localOnly = makeBackup({
			id: 'miru-backup-20261214T120000Z-manual-local111',
			filename: 'miru-backup-20261214T120000Z-manual-local111.db.gz',
			location: 'local'
		});
		const mirrored = makeBackup({
			id: 'miru-backup-20261214T030000Z-scheduled-both2222',
			filename: 'miru-backup-20261214T030000Z-scheduled-both2222.db.gz',
			trigger: 'scheduled',
			location: 'both',
			encrypted: true,
			s3Key: 'miru/backups/miru-backup-20261214T030000Z-scheduled-both2222.db.gz.enc'
		});
		const s3Saved = makeS3Config({
			configured: true,
			enabled: true,
			endpoint: 'https://s3.us-east-1.amazonaws.com',
			bucket: 'miru-backups',
			prefix: 'miru/backups/',
			accessKeyIdPreview: 'AKIA…90',
			hasCredentials: true,
			clientEncryption: true
		});

		getSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups/s3') return mockOk(s3Saved);
			if (path === '/api/v1/admin/backups') {
				return mockOk(
					makeOverview({
						s3Enabled: true,
						s3DegradedReason: 'S3 timeout',
						backups: [localOnly, mirrored]
					})
				);
			}
			throw new Error(`Unexpected GET ${path}`);
		}) as never);
		postSpy.mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/backups/s3/test') {
				return mockOk({ ok: true, latencyMs: 18, message: "Connected to bucket 'miru-backups'", hint: null });
			}
			if (path === '/api/v1/admin/backups/{id}/upload-s3') {
				return mockOk({ ...localOnly, location: 'both', encrypted: true });
			}
			throw new Error(`Unexpected POST ${path}`);
		}) as never);
		putSpy.mockReturnValue(mockOk(s3Saved));

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getByText('Off-Site S3 Storage')).toBeTruthy();
		});
		expect(screen.getByText(/S3 backup inventory temporarily unreachable/i)).toBeTruthy();
		expect(screen.getAllByText('Local + S3').length).toBeGreaterThan(0);
		expect(screen.getAllByText('Encrypted').length).toBeGreaterThan(0);

		// Quick test connection on card
		await fireEvent.click(screen.getByRole('button', { name: /Test Connection/i }));
		await waitFor(() => {
			expect(screen.getByText(/Connected to bucket 'miru-backups'/i)).toBeTruthy();
		});

		// Upload local-only backup to S3
		await fireEvent.click(screen.getByRole('button', { name: `Upload ${localOnly.filename} to S3` }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/backups/{id}/upload-s3', {
				params: { path: { id: localOnly.id } }
			});
		});

		// Mobile backup list buttons match the 44px destructive delete button height
		const mobileList = screen.getByRole('list', { name: 'Database backups list' });
		for (const link of Array.from(mobileList.querySelectorAll('a[download]'))) {
			expect(link.className).toContain('min-h-11');
		}
		for (const btn of Array.from(mobileList.querySelectorAll('button')).filter(
			(b) => !b.getAttribute('aria-label')?.startsWith('Copy SHA-256')
		)) {
			expect(btn.className).toContain('min-h-11');
		}

		// Open S3 config sheet and verify footer buttons match Remove S3 target mobile height
		await fireEvent.click(screen.getByRole('button', { name: /Configure S3/i }));
		const saveBtn = await screen.findByRole('button', { name: /Save S3 Target/i });
		const s3Sheet = saveBtn.closest('[role="dialog"]')!;
		for (const btn of [
			s3Sheet.querySelector('button[aria-label="Remove S3 target"]'),
			saveBtn,
			Array.from(s3Sheet.querySelectorAll('button')).find((b) => b.textContent?.includes('Test Connection')),
			Array.from(s3Sheet.querySelectorAll('button')).find((b) => b.textContent?.trim() === 'Cancel')
		]) {
			expect(btn?.className).toContain('min-h-11');
			expect(btn?.className).toContain('md:min-h-0');
		}
		await fireEvent.click(saveBtn);
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith(
				'/api/v1/admin/backups/s3',
				expect.objectContaining({
					body: expect.objectContaining({ bucket: 'miru-backups', enabled: true })
				})
			);
		});
	});
});
