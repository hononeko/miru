import createClient from 'openapi-fetch';
import type { paths } from './schema';
import type { ProblemDetails } from './types';

export class MiruApiError extends Error {
	readonly status: number;
	readonly type?: string;
	readonly title: string;
	readonly detail: string;
	readonly fieldErrors?: Record<string, string>;

	constructor(status: number, problem?: Partial<ProblemDetails>) {
		const detail = problem?.detail || problem?.title || `Request failed (${status})`;
		super(detail);
		this.name = 'MiruApiError';
		this.status = status;
		this.type = problem?.type || undefined;
		this.title = problem?.title || 'Error';
		this.detail = detail;
		this.fieldErrors = problem?.errors ?? undefined;
	}
}

export const api = createClient<paths>({
	baseUrl: '',
	credentials: 'include'
});

export function unwrap<T>(result: {
	data?: T;
	error?: unknown;
	response: Response;
}): T {
	if (result.error !== undefined || result.data === undefined) {
		const problem =
			result.error && typeof result.error === 'object'
				? (result.error as Partial<ProblemDetails>)
				: undefined;
		throw new MiruApiError(result.response.status, problem);
	}
	return result.data;
}

export const AVATAR_MAX_BYTES = 512 * 1024;
export const ALLOWED_AVATAR_MIME_TYPES = new Set(['image/png', 'image/jpeg', 'image/webp']);

export function validateAvatarFile(file: File): string | null {
	const mime = file.type.trim().toLowerCase();
	if (!ALLOWED_AVATAR_MIME_TYPES.has(mime)) {
		return 'Avatar must be a PNG, JPEG, or WebP image.';
	}
	if (file.size <= 0) {
		return 'Avatar image must not be empty.';
	}
	if (file.size > AVATAR_MAX_BYTES) {
		return 'Avatar image must be 512 KiB or smaller.';
	}
	return null;
}

/** Largest Tautulli database the server accepts by default (`TautulliImportConfig.DEFAULT_MAX_UPLOAD_BYTES`, 1 GiB). */
export const TAUTULLI_IMPORT_MAX_BYTES = 1024 * 1024 * 1024;
export const TAUTULLI_ALLOWED_EXTENSIONS = ['.db', '.sqlite', '.sqlite3', '.gz'] as const;

const VACUUM_HINT =
	'SQLite keeps the space of deleted rows until a VACUUM, so run VACUUM on a copy of tautulli.db (or prune its history) and upload the smaller copy.';

function formatUploadLimit(maxBytes: number): string {
	const gib = 1024 * 1024 * 1024;
	const mib = 1024 * 1024;
	if (maxBytes >= gib && maxBytes % gib === 0) {
		return `${maxBytes / gib} GiB`;
	}
	return `${Math.round(maxBytes / mib)} MiB`;
}

export function tautulliImportTooLargeMessage(
	sizeBytes?: number,
	maxBytes: number = TAUTULLI_IMPORT_MAX_BYTES
): string {
	const limitLabel = formatUploadLimit(maxBytes);
	const received =
		sizeBytes !== undefined ? ` is ${(sizeBytes / (1024 * 1024)).toFixed(1)} MiB, which` : '';
	return `This Tautulli database${received} exceeds the maximum upload size of ${limitLabel}. ${VACUUM_HINT}`;
}

export function validateTautulliImportFile(
	file: File,
	maxBytes: number = TAUTULLI_IMPORT_MAX_BYTES
): string | null {
	if (file.size <= 0) {
		return 'Tautulli database file must not be empty.';
	}
	const lowerName = file.name.trim().toLowerCase();
	if (!TAUTULLI_ALLOWED_EXTENSIONS.some((ext) => lowerName.endsWith(ext))) {
		return 'Unsupported file type. Select a Tautulli SQLite database (.db, .sqlite, .sqlite3, or .gz).';
	}
	if (file.size > maxBytes) {
		return tautulliImportTooLargeMessage(file.size, maxBytes);
	}
	return null;
}

/** Largest Jellystat backup the server accepts by default (1 GiB). */
export const JELLYSTAT_IMPORT_MAX_BYTES = 1024 * 1024 * 1024;
export const JELLYSTAT_ALLOWED_EXTENSIONS = ['.jsonl', '.json', '.gz'] as const;

export function jellystatImportTooLargeMessage(
	sizeBytes?: number,
	maxBytes: number = JELLYSTAT_IMPORT_MAX_BYTES
): string {
	const limitLabel = formatUploadLimit(maxBytes);
	const received =
		sizeBytes !== undefined ? ` is ${(sizeBytes / (1024 * 1024)).toFixed(1)} MiB, which` : '';
	return `This Jellystat backup${received} exceeds the maximum upload size of ${limitLabel}. Compress the backup with gzip (.gz) or run 'miru import jellystat --file <path>' on the Miru host.`;
}

export function validateJellystatImportFile(
	file: File,
	maxBytes: number = JELLYSTAT_IMPORT_MAX_BYTES
): string | null {
	if (file.size <= 0) {
		return 'Jellystat backup file must not be empty.';
	}
	const lowerName = file.name.trim().toLowerCase();
	if (!JELLYSTAT_ALLOWED_EXTENSIONS.some((ext) => lowerName.endsWith(ext))) {
		return 'Unsupported file type. Select a Jellystat backup file (.jsonl, .json, or .gz).';
	}
	if (file.size > maxBytes) {
		return jellystatImportTooLargeMessage(file.size, maxBytes);
	}
	return null;
}

export async function uploadBinaryAvatar<T>(path: string, file: File): Promise<T> {
	const validationError = validateAvatarFile(file);
	if (validationError) {
		const isTooLarge = file.size > AVATAR_MAX_BYTES;
		throw new MiruApiError(isTooLarge ? 413 : 400, {
			title: isTooLarge ? 'Payload Too Large' : 'Invalid avatar image',
			detail: validationError
		});
	}
	const res = await fetch(path, {
		method: 'PUT',
		credentials: 'include',
		headers: {
			'Content-Type': file.type.trim().toLowerCase()
		},
		body: file
	});
	if (!res.ok) {
		let problem: Partial<ProblemDetails> | undefined;
		try {
			problem = (await res.json()) as Partial<ProblemDetails>;
		} catch {
			problem = undefined;
		}
		throw new MiruApiError(res.status, problem);
	}
	return (await res.json()) as T;
}
