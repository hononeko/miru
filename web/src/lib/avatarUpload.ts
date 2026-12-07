import { ALLOWED_AVATAR_MIME_TYPES, AVATAR_MAX_BYTES } from '$api/client';

/** Hard ceiling on raw client-selected image size before attempting in-browser decoding. */
export const AVATAR_RAW_MAX_BYTES = 20 * 1024 * 1024;

/** Already-small files under 64 KiB upload as-is to avoid unnecessary lossy re-encoding. */
export const AVATAR_OPTIMIZE_MIN_BYTES = 64 * 1024;

/** Descending max-edge pixel dimensions used when downscaling oversized avatars. */
export const AVATAR_DIMENSION_LADDER = [512, 384, 256] as const;

/** Descending lossy quality levels tried per dimension step. */
export const AVATAR_QUALITY_LADDER = [0.86, 0.76, 0.64] as const;

type DecodedAvatarImage = {
	source: CanvasImageSource;
	width: number;
	height: number;
	cleanup: () => void;
};

export type AvatarOptimizationHooks = {
	decode?: (file: File) => Promise<DecodedAvatarImage | null>;
	encode?: (
		source: CanvasImageSource,
		width: number,
		height: number,
		mimeType: string,
		quality?: number
	) => Promise<Blob | null>;
};

/**
 * Validates a user-selected avatar file before client-side optimization runs.
 * Unlike `validateAvatarFile`, this permits files larger than 512 KiB (up to 20 MiB) so the
 * browser can downscale and re-encode them before upload; `validateAvatarFile` and the server's
 * `AvatarImageValidator` remain the authoritative 512 KiB / magic-byte guards.
 */
export function validateAvatarSourceFile(file: File): string | null {
	const mime = file.type.trim().toLowerCase();
	if (!ALLOWED_AVATAR_MIME_TYPES.has(mime)) {
		return 'Avatar must be a PNG, JPEG, or WebP image.';
	}
	if (file.size <= 0) {
		return 'Avatar image must not be empty.';
	}
	if (file.size > AVATAR_RAW_MAX_BYTES) {
		return 'Avatar image must be 20 MiB or smaller.';
	}
	return null;
}

/**
 * Computes aspect-preserving target dimensions capped to `maxDimension` without upscaling.
 */
export function fitAvatarDimensions(
	srcWidth: number,
	srcHeight: number,
	maxDimension: number
): { width: number; height: number } {
	const longest = Math.max(srcWidth, srcHeight);
	if (longest <= maxDimension || longest <= 0) {
		return {
			width: Math.max(1, Math.round(srcWidth)),
			height: Math.max(1, Math.round(srcHeight))
		};
	}
	const scale = maxDimension / longest;
	return {
		width: Math.max(1, Math.round(srcWidth * scale)),
		height: Math.max(1, Math.round(srcHeight * scale))
	};
}

function replaceFileExtension(name: string, ext: string): string {
	const trimmed = name.trim() || 'avatar';
	const stripped = trimmed.replace(/\.[a-z0-9]{1,8}$/i, '');
	return `${stripped || 'avatar'}.${ext}`;
}

function extensionForMime(mimeType: string): string {
	if (mimeType === 'image/webp') return 'webp';
	if (mimeType === 'image/jpeg') return 'jpg';
	return 'png';
}

async function defaultDecodeAvatarImage(file: File): Promise<DecodedAvatarImage | null> {
	if (typeof createImageBitmap === 'function') {
		try {
			const bitmap = await createImageBitmap(file);
			if (bitmap.width > 0 && bitmap.height > 0) {
				return {
					source: bitmap,
					width: bitmap.width,
					height: bitmap.height,
					cleanup: () => bitmap.close()
				};
			}
			bitmap.close();
		} catch {
			// Fall through to HTMLImageElement decode
		}
	}

	if (typeof Image === 'undefined' || typeof URL === 'undefined' || typeof URL.createObjectURL !== 'function') {
		return null;
	}

	const objectUrl = URL.createObjectURL(file);
	try {
		const img = await new Promise<HTMLImageElement>((resolve, reject) => {
			const el = new Image();
			el.onload = () => resolve(el);
			el.onerror = () => reject(new Error('Image decode failed'));
			el.src = objectUrl;
		});
		if (img.naturalWidth <= 0 || img.naturalHeight <= 0) {
			URL.revokeObjectURL(objectUrl);
			return null;
		}
		return {
			source: img,
			width: img.naturalWidth,
			height: img.naturalHeight,
			cleanup: () => URL.revokeObjectURL(objectUrl)
		};
	} catch {
		URL.revokeObjectURL(objectUrl);
		return null;
	}
}

async function defaultEncodeCanvas(
	source: CanvasImageSource,
	width: number,
	height: number,
	mimeType: string,
	quality?: number
): Promise<Blob | null> {
	if (typeof OffscreenCanvas !== 'undefined') {
		try {
			const canvas = new OffscreenCanvas(width, height);
			const ctx = canvas.getContext('2d');
			if (ctx) {
				ctx.imageSmoothingEnabled = true;
				ctx.imageSmoothingQuality = 'high';
				ctx.drawImage(source, 0, 0, width, height);
				const blob = await canvas.convertToBlob({ type: mimeType, quality });
				if (blob.size > 0 && blob.type.trim().toLowerCase() === mimeType) {
					return blob;
				}
				return null;
			}
		} catch {
			// Fall back to HTMLCanvasElement below
		}
	}

	if (typeof document === 'undefined') return null;
	try {
		const canvas = document.createElement('canvas');
		canvas.width = width;
		canvas.height = height;
		const ctx = canvas.getContext('2d');
		if (!ctx || typeof canvas.toBlob !== 'function') return null;
		ctx.imageSmoothingEnabled = true;
		ctx.imageSmoothingQuality = 'high';
		ctx.drawImage(source, 0, 0, width, height);
		const blob = await new Promise<Blob | null>((resolve) => {
			canvas.toBlob((result) => resolve(result), mimeType, quality);
		});
		if (blob && blob.size > 0 && blob.type.trim().toLowerCase() === mimeType) {
			return blob;
		}
		return null;
	} catch {
		return null;
	}
}

/**
 * Optimizes an avatar image in-browser via `OffscreenCanvas` (or `<canvas>` fallback), downscaling
 * oversized images and re-encoding to WebP (with JPEG fallback when WebP canvas encoding is
 * unsupported). Returns the original `File` unchanged when already compact or if browser canvas
 * decoding/encoding is unavailable so `validateAvatarFile` and the backend `AvatarImageValidator`
 * remain authoritative.
 */
export async function optimizeAvatarFile(
	file: File,
	hooks: AvatarOptimizationHooks = {}
): Promise<File> {
	if (validateAvatarSourceFile(file) !== null) {
		return file;
	}

	const isOversized = file.size > AVATAR_MAX_BYTES;
	if (!isOversized && file.size <= AVATAR_OPTIMIZE_MIN_BYTES) {
		return file;
	}

	const decode = hooks.decode ?? defaultDecodeAvatarImage;
	const encode = hooks.encode ?? defaultEncodeCanvas;

	const decoded = await decode(file);
	if (!decoded) {
		return file;
	}

	try {
		const normalizedMime = file.type.trim().toLowerCase();
		const maxDim = AVATAR_DIMENSION_LADDER[0];
		if (!isOversized && Math.max(decoded.width, decoded.height) <= maxDim && normalizedMime === 'image/webp') {
			return file;
		}

		// For files already under 512 KiB, attempt one high-quality WebP pass at <= 512px and adopt
		// only if it produces a strictly smaller WebP payload.
		if (!isOversized) {
			const target = fitAvatarDimensions(decoded.width, decoded.height, maxDim);
			const blob = await encode(decoded.source, target.width, target.height, 'image/webp', AVATAR_QUALITY_LADDER[0]);
			if (blob && blob.size > 0 && blob.size < file.size && blob.size <= AVATAR_MAX_BYTES) {
				return new File([blob], replaceFileExtension(file.name, 'webp'), {
					type: 'image/webp',
					lastModified: file.lastModified
				});
			}
			return file;
		}

		// For oversized files (> 512 KiB), step through dimensions and quality levels to fit under 512 KiB.
		let webpSupported = true;
		for (const dim of AVATAR_DIMENSION_LADDER) {
			const target = fitAvatarDimensions(decoded.width, decoded.height, dim);

			if (webpSupported) {
				for (const quality of AVATAR_QUALITY_LADDER) {
					const webpBlob = await encode(decoded.source, target.width, target.height, 'image/webp', quality);
					if (!webpBlob) {
						webpSupported = false;
						break;
					}
					if (webpBlob.size <= AVATAR_MAX_BYTES) {
						return new File([webpBlob], replaceFileExtension(file.name, 'webp'), {
							type: 'image/webp',
							lastModified: file.lastModified
						});
					}
				}
			}

			if (!webpSupported) {
				if (normalizedMime === 'image/png') {
					const pngBlob = await encode(decoded.source, target.width, target.height, 'image/png');
					if (pngBlob && pngBlob.size <= AVATAR_MAX_BYTES) {
						return new File([pngBlob], replaceFileExtension(file.name, 'png'), {
							type: 'image/png',
							lastModified: file.lastModified
						});
					}
				}

				for (const quality of AVATAR_QUALITY_LADDER) {
					const jpegBlob = await encode(decoded.source, target.width, target.height, 'image/jpeg', quality);
					if (!jpegBlob) break;
					if (jpegBlob.size <= AVATAR_MAX_BYTES) {
						return new File([jpegBlob], replaceFileExtension(file.name, extensionForMime(jpegBlob.type)), {
							type: 'image/jpeg',
							lastModified: file.lastModified
						});
					}
				}
			}
		}

		return file;
	} finally {
		decoded.cleanup();
	}
}
