import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { BackupS3ConfigResponse } from '$api/types';
import { testS3AccessKeyId, testS3SecretKey } from '$testing/testCredentials';
import BackupS3ConfigSheet from './BackupS3ConfigSheet.svelte';

function makeS3Config(overrides: Partial<BackupS3ConfigResponse> = {}): BackupS3ConfigResponse {
	return {
		configured: true,
		enabled: true,
		envManaged: false,
		endpoint: 'https://s3.us-east-1.amazonaws.com',
		region: 'us-east-1',
		bucket: 'miru-backups',
		prefix: 'miru/backups/',
		accessKeyIdPreview: 'AKIA…1234',
		hasCredentials: true,
		forcePathStyle: false,
		storageMode: 'mirror',
		clientEncryption: false,
		encryptionKeyConfigured: true,
		retentionCount: 7,
		retentionDays: 30,
		updatedAtMs: 1_765_713_600_000,
		...overrides
	};
}

describe('BackupS3ConfigSheet', () => {
	afterEach(() => {
		cleanup();
	});

	it('preserves typed credentials and edits across background config revalidation while open, then re-hydrates on reopen', async () => {
		const initialConfig = makeS3Config();
		const onOpenChange = vi.fn();
		const onSaved = vi.fn();
		const onDeleted = vi.fn();

		const view = render(BackupS3ConfigSheet, {
			props: {
				open: true,
				config: initialConfig,
				onOpenChange,
				onSaved,
				onDeleted
			}
		});

		const endpointInput = screen.getByLabelText('Endpoint URL') as HTMLInputElement;
		const bucketInput = screen.getByLabelText('Bucket') as HTMLInputElement;
		const accessKeyInput = screen.getByLabelText('Access Key ID') as HTMLInputElement;
		const secretKeyInput = screen.getByLabelText('Secret Access Key') as HTMLInputElement;

		expect(endpointInput.value).toBe('https://s3.us-east-1.amazonaws.com');
		expect(bucketInput.value).toBe('miru-backups');
		expect(accessKeyInput.value).toBe('');
		expect(secretKeyInput.value).toBe('');

		const typedAccessKey = testS3AccessKeyId('s3-access-key');
		const typedSecretKey = testS3SecretKey('s3-secret-key');

		await fireEvent.input(endpointInput, { target: { value: 'https://r2.example.invalid' } });
		await fireEvent.input(bucketInput, { target: { value: 'custom-bucket' } });
		await fireEvent.input(accessKeyInput, { target: { value: typedAccessKey } });
		await fireEvent.input(secretKeyInput, { target: { value: typedSecretKey } });

		// Simulate background SWR revalidation delivering a fresh config reference while the sheet is open
		const refreshedConfig = makeS3Config({
			endpoint: 'https://s3.eu-west-1.amazonaws.com',
			bucket: 'refreshed-bucket',
			updatedAtMs: 1_765_713_999_000
		});
		await view.rerender({
			open: true,
			config: refreshedConfig,
			onOpenChange,
			onSaved,
			onDeleted
		});

		expect(endpointInput.value).toBe('https://r2.example.invalid');
		expect(bucketInput.value).toBe('custom-bucket');
		expect(accessKeyInput.value).toBe(typedAccessKey);
		expect(secretKeyInput.value).toBe(typedSecretKey);

		// Closing and reopening hydrates cleanly from the latest config and resets write-only credential fields
		await view.rerender({
			open: false,
			config: refreshedConfig,
			onOpenChange,
			onSaved,
			onDeleted
		});
		await view.rerender({
			open: true,
			config: refreshedConfig,
			onOpenChange,
			onSaved,
			onDeleted
		});

		expect((screen.getByLabelText('Endpoint URL') as HTMLInputElement).value).toBe(
			'https://s3.eu-west-1.amazonaws.com'
		);
		expect((screen.getByLabelText('Bucket') as HTMLInputElement).value).toBe('refreshed-bucket');
		expect((screen.getByLabelText('Access Key ID') as HTMLInputElement).value).toBe('');
		expect((screen.getByLabelText('Secret Access Key') as HTMLInputElement).value).toBe('');
	});

	it('hides the encryption-key warning when env-managed and client encryption is disabled, but shows it otherwise', async () => {
		const onOpenChange = vi.fn();
		const onSaved = vi.fn();
		const onDeleted = vi.fn();

		const view = render(BackupS3ConfigSheet, {
			props: {
				open: true,
				config: makeS3Config({
					envManaged: true,
					clientEncryption: false,
					encryptionKeyConfigured: false
				}),
				onOpenChange,
				onSaved,
				onDeleted
			}
		});

		expect(screen.getByText('Env-managed')).toBeTruthy();
		expect(screen.queryByText(/to enable client-side archive encryption/i)).toBeNull();

		// UI-managed target without encryption key still warns why the toggle is disabled
		await view.rerender({
			open: false,
			config: makeS3Config({
				envManaged: false,
				clientEncryption: false,
				encryptionKeyConfigured: false
			}),
			onOpenChange,
			onSaved,
			onDeleted
		});
		await view.rerender({
			open: true,
			config: makeS3Config({
				envManaged: false,
				clientEncryption: false,
				encryptionKeyConfigured: false
			}),
			onOpenChange,
			onSaved,
			onDeleted
		});

		expect(screen.getByText(/to enable client-side archive encryption/i)).toBeTruthy();

		// Env-managed target with clientEncryption=true but missing key still surfaces the warning
		await view.rerender({
			open: false,
			config: makeS3Config({
				envManaged: true,
				clientEncryption: true,
				encryptionKeyConfigured: false
			}),
			onOpenChange,
			onSaved,
			onDeleted
		});
		await view.rerender({
			open: true,
			config: makeS3Config({
				envManaged: true,
				clientEncryption: true,
				encryptionKeyConfigured: false
			}),
			onOpenChange,
			onSaved,
			onDeleted
		});

		expect(screen.getByText(/to enable client-side archive encryption/i)).toBeTruthy();
	});
});
