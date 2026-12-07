import { describe, expect, it, vi } from 'vitest';
import { AVATAR_MAX_BYTES } from '$api/client';
import {
	AVATAR_OPTIMIZE_MIN_BYTES,
	AVATAR_RAW_MAX_BYTES,
	fitAvatarDimensions,
	optimizeAvatarFile,
	validateAvatarSourceFile
} from './avatarUpload';

const makeFile = (size: number, type: string, name = 'photo.jpg') =>
	new File([new Uint8Array(size)], name, { type });

const sizedFile = (size: number, type: string, name = 'huge.jpg') => {
	const f = new File([], name, { type });
	Object.defineProperty(f, 'size', { value: size });
	return f;
};

describe('avatarUpload helpers', () => {
	it('validates source MIME type, non-empty size, and 20 MiB raw decode ceiling', () => {
		expect(validateAvatarSourceFile(makeFile(10, 'image/png'))).toBeNull();
		expect(validateAvatarSourceFile(makeFile(AVATAR_MAX_BYTES + 100, 'image/jpeg'))).toBeNull();
		expect(validateAvatarSourceFile(sizedFile(AVATAR_RAW_MAX_BYTES, 'image/webp'))).toBeNull();
		expect(validateAvatarSourceFile(sizedFile(AVATAR_RAW_MAX_BYTES + 1, 'image/jpeg'))).toContain('20 MiB');
		expect(validateAvatarSourceFile(makeFile(0, 'image/png'))).toContain('empty');
		expect(validateAvatarSourceFile(makeFile(10, 'image/gif'))).toContain('PNG, JPEG, or WebP');
	});

	it('fits dimensions preserving aspect ratio without upscaling', () => {
		expect(fitAvatarDimensions(2000, 1000, 512)).toEqual({ width: 512, height: 256 });
		expect(fitAvatarDimensions(1000, 2000, 512)).toEqual({ width: 256, height: 512 });
		expect(fitAvatarDimensions(300, 300, 512)).toEqual({ width: 300, height: 300 });
	});

	it('returns compact avatars (<= 64 KiB) untouched without decoding', async () => {
		const decode = vi.fn();
		const encode = vi.fn();
		const small = makeFile(AVATAR_OPTIMIZE_MIN_BYTES, 'image/png', 'small.png');

		const result = await optimizeAvatarFile(small, { decode, encode });

		expect(result).toBe(small);
		expect(decode).not.toHaveBeenCalled();
		expect(encode).not.toHaveBeenCalled();
	});

	it('downscales and re-encodes oversized JPEG avatars to WebP within 512 KiB and cleans up bitmap', async () => {
		const cleanup = vi.fn();
		const decode = vi.fn(async () => ({
			source: {} as CanvasImageSource,
			width: 2400,
			height: 1600,
			cleanup
		}));
		const encode = vi.fn(async (_source, width, height, mimeType) => {
			expect(width).toBe(512);
			expect(height).toBe(341);
			expect(mimeType).toBe('image/webp');
			return new Blob([new Uint8Array(42_000)], { type: 'image/webp' });
		});

		const oversized = makeFile(AVATAR_MAX_BYTES + 100_000, 'image/jpeg', 'portrait.jpg');
		const result = await optimizeAvatarFile(oversized, { decode, encode });

		expect(result).not.toBe(oversized);
		expect(result.type).toBe('image/webp');
		expect(result.name).toBe('portrait.webp');
		expect(result.size).toBe(42_000);
		expect(cleanup).toHaveBeenCalledTimes(1);
	});

	it('steps down quality and dimension ladder until oversized avatar fits under 512 KiB', async () => {
		const cleanup = vi.fn();
		const calls: Array<{ width: number; quality?: number }> = [];
		const decode = vi.fn(async () => ({
			source: {} as CanvasImageSource,
			width: 4000,
			height: 4000,
			cleanup
		}));
		const encode = vi.fn(async (_source, width, _height, mimeType, quality) => {
			calls.push({ width, quality });
			const bytes = width <= 384 && (quality ?? 1) <= 0.76 ? 300_000 : AVATAR_MAX_BYTES + 50_000;
			return new Blob([new Uint8Array(bytes)], { type: mimeType });
		});

		const oversized = makeFile(AVATAR_MAX_BYTES + 200_000, 'image/png', 'huge.png');
		const result = await optimizeAvatarFile(oversized, { decode, encode });

		expect(result.type).toBe('image/webp');
		expect(result.size).toBe(300_000);
		expect(calls).toEqual([
			{ width: 512, quality: 0.86 },
			{ width: 512, quality: 0.76 },
			{ width: 512, quality: 0.64 },
			{ width: 384, quality: 0.86 },
			{ width: 384, quality: 0.76 }
		]);
		expect(cleanup).toHaveBeenCalledTimes(1);
	});

	it('falls back to JPEG encoding when WebP canvas encoding is unsupported', async () => {
		const cleanup = vi.fn();
		const decode = vi.fn(async () => ({
			source: {} as CanvasImageSource,
			width: 1200,
			height: 1200,
			cleanup
		}));
		const encode = vi.fn(async (_source, _width, _height, mimeType) => {
			if (mimeType === 'image/webp') return null;
			return new Blob([new Uint8Array(90_000)], { type: 'image/jpeg' });
		});

		const oversized = makeFile(AVATAR_MAX_BYTES + 10_000, 'image/jpeg', 'camera.jpeg');
		const result = await optimizeAvatarFile(oversized, { decode, encode });

		expect(result.type).toBe('image/jpeg');
		expect(result.name).toBe('camera.jpg');
		expect(result.size).toBe(90_000);
		expect(cleanup).toHaveBeenCalledTimes(1);
	});

	it('re-encodes large-dimension valid files (< 512 KiB) only when WebP is strictly smaller', async () => {
		const cleanup = vi.fn();
		const decode = vi.fn(async () => ({
			source: {} as CanvasImageSource,
			width: 1600,
			height: 1600,
			cleanup
		}));

		const validLarge = makeFile(300_000, 'image/png', 'logo.png');

		const smallerResult = await optimizeAvatarFile(validLarge, {
			decode,
			encode: async () => new Blob([new Uint8Array(45_000)], { type: 'image/webp' })
		});
		expect(smallerResult.type).toBe('image/webp');
		expect(smallerResult.size).toBe(45_000);

		const largerResult = await optimizeAvatarFile(validLarge, {
			decode,
			encode: async () => new Blob([new Uint8Array(350_000)], { type: 'image/webp' })
		});
		expect(largerResult).toBe(validLarge);
	});

	it('falls back gracefully to the original file when decode fails or image remains > 512 KiB', async () => {
		const oversized = makeFile(AVATAR_MAX_BYTES + 10_000, 'image/png', 'corrupt.png');
		expect(await optimizeAvatarFile(oversized, { decode: async () => null })).toBe(oversized);

		const uncompressible = await optimizeAvatarFile(oversized, {
			decode: async () => ({
				source: {} as CanvasImageSource,
				width: 1000,
				height: 1000,
				cleanup: () => {}
			}),
			encode: async (_source, _w, _h, mimeType) =>
				new Blob([new Uint8Array(AVATAR_MAX_BYTES + 1)], { type: mimeType })
		});
		expect(uncompressible).toBe(oversized);
	});
});
