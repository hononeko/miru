import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	BackupOverviewResponse,
	BackupRecordDto,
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
	let deleteSpy: ReturnType<typeof vi.spyOn>;

	beforeEach(() => {
		clearRouteCache();
		getSpy = vi.spyOn(api, 'GET');
		postSpy = vi.spyOn(api, 'POST');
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

		getSpy.mockResolvedValueOnce(await mockOk(initial)).mockResolvedValue(await mockOk(afterCreate));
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

	it('renders PostgreSQL unsupported guidance with pg_dump and CloudNativePG snippets', async () => {
		getSpy.mockReturnValue(
			mockOk(
				makeOverview({
					supported: false,
					dialect: 'postgres',
					unsupportedReason: 'Built-in backups are only available for file-backed SQLite databases.',
					backupDir: null,
					usableSpaceBytes: null,
					databaseSizeBytes: null,
					totalBackupBytes: 0,
					backups: []
				})
			)
		);

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getByText(/Built-in Backups Unavailable \(POSTGRES\)/i)).toBeTruthy();
		});
		expect(screen.getAllByText(/pg_dump --format=custom/i).length).toBeGreaterThan(0);
		expect(screen.getAllByText(/ScheduledBackup/i).length).toBeGreaterThan(0);
		expect(screen.queryByRole('button', { name: /Create Backup/i })).toBeNull();
	});

	it('deletes a backup via ConfirmDestructiveButton', async () => {
		const initial = makeOverview();
		const afterDelete = makeOverview({ backups: [], totalBackupBytes: 0 });
		getSpy
			.mockReturnValueOnce(mockOk(initial))
			.mockReturnValue(mockOk(afterDelete));
		deleteSpy.mockReturnValue(mockOk(undefined));

		render(BackupsPanel);

		await waitFor(() => {
			expect(screen.getAllByText(initial.backups[0].filename).length).toBeGreaterThan(0);
		});

		const deleteTrigger = screen.getAllByRole('button', {
			name: `Delete ${initial.backups[0].filename}`
		})[0];
		await fireEvent.click(deleteTrigger);

		const confirmBtn = await screen.findByRole('button', { name: /^Delete backup$/i });
		await fireEvent.click(confirmBtn);

		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/backups/{id}', {
				params: { path: { id: initial.backups[0].id } }
			});
		});
	});
});
