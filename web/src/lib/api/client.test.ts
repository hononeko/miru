import { afterEach, describe, expect, it, vi } from 'vitest';
import {
	AVATAR_MAX_BYTES,
	JELLYSTAT_IMPORT_MAX_BYTES,
	MiruApiError,
	TAUTULLI_IMPORT_MAX_BYTES,
	jellystatImportTooLargeMessage,
	tautulliImportTooLargeMessage,
	uploadBinaryAvatar,
	validateAvatarFile,
	validateJellystatImportFile,
	validateTautulliImportFile
} from './client';

const file = (size: number, type: string) => new File([new Uint8Array(size)], 'avatar', { type });

/** A File reporting [size] bytes without allocating them. */
const sizedFile = (size: number, name = 'tautulli.db') => {
	const f = new File([], name);
	Object.defineProperty(f, 'size', { value: size });
	return f;
};

describe('Tautulli import file validation', () => {
	it('accepts .db, .sqlite, .sqlite3, and .gz databases up to 1 GiB and rejects invalid extensions, empty, or oversized files', () => {
		expect(TAUTULLI_IMPORT_MAX_BYTES).toBe(1024 * 1024 * 1024);
		expect(validateTautulliImportFile(sizedFile(1024, 'tautulli.db'))).toBeNull();
		expect(validateTautulliImportFile(sizedFile(1024, 'tautulli.sqlite'))).toBeNull();
		expect(validateTautulliImportFile(sizedFile(1024, 'tautulli.SQLITE3'))).toBeNull();
		expect(validateTautulliImportFile(sizedFile(1024, 'tautulli.db.gz'))).toBeNull();
		expect(validateTautulliImportFile(sizedFile(565 * 1000 * 1000, 'tautulli.db'))).toBeNull();
		expect(validateTautulliImportFile(sizedFile(TAUTULLI_IMPORT_MAX_BYTES))).toBeNull();

		const tooLarge = validateTautulliImportFile(sizedFile(TAUTULLI_IMPORT_MAX_BYTES + 1));
		expect(tooLarge).toContain('1 GiB');
		expect(tooLarge).toContain('VACUUM');
		expect(validateTautulliImportFile(sizedFile(1200 * 1024 * 1024))).toContain('1200.0 MiB');
		expect(validateTautulliImportFile(sizedFile(0))).toContain('empty');
		expect(validateTautulliImportFile(sizedFile(1024, 'notes.txt'))).toContain('Unsupported file type');
	});

	it('explains the limit without a size when the size is unknown', () => {
		expect(tautulliImportTooLargeMessage()).toMatch(/^This Tautulli database exceeds the maximum upload size of 1 GiB\./);
	});
});

describe('Jellystat import file validation', () => {
	it('accepts .jsonl, .json, and .gz backups up to 1 GiB and rejects invalid extensions, empty, or oversized files', () => {
		expect(JELLYSTAT_IMPORT_MAX_BYTES).toBe(1024 * 1024 * 1024);
		expect(validateJellystatImportFile(sizedFile(1024, 'jellystat-backup.jsonl'))).toBeNull();
		expect(validateJellystatImportFile(sizedFile(1024, 'jellystat-backup.JSON'))).toBeNull();
		expect(validateJellystatImportFile(sizedFile(1024, 'jellystat-backup.jsonl.gz'))).toBeNull();
		expect(validateJellystatImportFile(sizedFile(JELLYSTAT_IMPORT_MAX_BYTES, 'backup.json'))).toBeNull();

		const tooLarge = validateJellystatImportFile(sizedFile(JELLYSTAT_IMPORT_MAX_BYTES + 1, 'backup.jsonl'));
		expect(tooLarge).toContain('1 GiB');
		expect(tooLarge).toContain('miru import jellystat');
		expect(validateJellystatImportFile(sizedFile(0, 'backup.jsonl'))).toContain('empty');
		expect(validateJellystatImportFile(sizedFile(1024, 'tautulli.db'))).toContain('Unsupported file type');
	});

	it('explains the limit without a size when the size is unknown', () => {
		expect(jellystatImportTooLargeMessage()).toMatch(/^This Jellystat backup exceeds the maximum upload size of 1 GiB\./);
	});
});

describe('avatar uploads', () => {
	afterEach(() => {
		vi.unstubAllGlobals();
	});

	it('accepts PNG, JPEG, and WebP up to 512 KiB and explains everything else', () => {
		expect(validateAvatarFile(file(10, 'image/png'))).toBeNull();
		expect(validateAvatarFile(file(10, 'IMAGE/JPEG'))).toBeNull();
		expect(validateAvatarFile(file(AVATAR_MAX_BYTES, 'image/webp'))).toBeNull();
		expect(validateAvatarFile(file(AVATAR_MAX_BYTES + 1, 'image/png'))).toContain('512 KiB');
		expect(validateAvatarFile(file(0, 'image/png'))).toContain('empty');
		expect(validateAvatarFile(file(10, 'image/gif'))).toContain('PNG, JPEG, or WebP');
		expect(validateAvatarFile(file(10, ''))).toContain('PNG, JPEG, or WebP');
	});

	it('refuses an invalid or oversized file without sending it', async () => {
		const fetchMock = vi.fn();
		vi.stubGlobal('fetch', fetchMock);
		await expect(uploadBinaryAvatar('/api/v1/auth/me/avatar', file(10, 'image/gif'))).rejects.toMatchObject({
			status: 400,
			detail: 'Avatar must be a PNG, JPEG, or WebP image.'
		});
		await expect(
			uploadBinaryAvatar('/api/v1/auth/me/avatar', file(AVATAR_MAX_BYTES + 1, 'image/png'))
		).rejects.toMatchObject({
			status: 413,
			detail: 'Avatar image must be 512 KiB or smaller.'
		});
		expect(fetchMock).not.toHaveBeenCalled();
	});

	it('turns 400 and 413 Problem Details responses into a MiruApiError, and copes with a body that is not JSON', async () => {
		vi.stubGlobal(
			'fetch',
			vi.fn(
				async () =>
					new Response(
						JSON.stringify({ title: 'Bad Request', detail: 'Unsupported or invalid avatar image format', errors: { avatar: 'bad' } }),
						{ status: 400, headers: { 'Content-Type': 'application/problem+json' } }
					)
			)
		);
		const error = await uploadBinaryAvatar('/api/v1/auth/me/avatar', file(10, 'image/png')).catch((e: unknown) => e);
		expect(error).toBeInstanceOf(MiruApiError);
		expect(error).toMatchObject({ status: 400, detail: 'Unsupported or invalid avatar image format', fieldErrors: { avatar: 'bad' } });

		vi.stubGlobal(
			'fetch',
			vi.fn(
				async () =>
					new Response(
						JSON.stringify({
							title: 'Payload Too Large',
							detail: 'Avatar image exceeds maximum allowed size of 512 KiB',
							errors: { avatar: 'must be <= 512 KiB' }
						}),
						{ status: 413, headers: { 'Content-Type': 'application/problem+json' } }
					)
			)
		);
		await expect(uploadBinaryAvatar('/api/v1/auth/me/avatar', file(10, 'image/png'))).rejects.toMatchObject({
			status: 413,
			detail: 'Avatar image exceeds maximum allowed size of 512 KiB',
			fieldErrors: { avatar: 'must be <= 512 KiB' }
		});

		vi.stubGlobal('fetch', vi.fn(async () => new Response('gateway down', { status: 502 })));
		await expect(uploadBinaryAvatar('/api/v1/auth/me/avatar', file(10, 'image/png'))).rejects.toMatchObject({
			status: 502,
			detail: 'Request failed (502)'
		});
	});
});
