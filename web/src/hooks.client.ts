import type { HandleClientError } from '@sveltejs/kit/hooks';

export const CHUNK_RELOAD_STORAGE_KEY = 'miru-chunk-reload-at-ms';
export const CHUNK_RELOAD_COOLDOWN_MS = 30_000;

const CHUNK_ERROR_PATTERNS = [
	'failed to fetch dynamically imported module',
	'importing a module script failed',
	'error loading dynamically imported module',
	'unable to preload css'
];

export function isChunkLoadError(error: unknown): boolean {
	const message =
		typeof error === 'string'
			? error
			: error instanceof Error
				? error.message
				: error && typeof error === 'object' && 'message' in error && typeof error.message === 'string'
					? error.message
					: '';
	if (!message) return false;
	const normalized = message.toLowerCase();
	return CHUNK_ERROR_PATTERNS.some((pattern) => normalized.includes(pattern));
}

function shouldAttemptChunkReload(nowMs: number): boolean {
	try {
		const raw = window.sessionStorage.getItem(CHUNK_RELOAD_STORAGE_KEY);
		if (raw !== null) {
			const lastReloadAtMs = Number(raw);
			if (Number.isFinite(lastReloadAtMs) && Math.abs(nowMs - lastReloadAtMs) < CHUNK_RELOAD_COOLDOWN_MS) {
				return false;
			}
		}
		window.sessionStorage.setItem(CHUNK_RELOAD_STORAGE_KEY, String(nowMs));
		return true;
	} catch {
		// Never auto-reload when sessionStorage is unavailable so we cannot enter a reload loop.
		return false;
	}
}

export const handleError: HandleClientError = ({ error }) => {
	if (typeof window !== 'undefined' && isChunkLoadError(error)) {
		if (shouldAttemptChunkReload(Date.now())) {
			window.location.reload();
			return {
				message: 'Miru was updated. Reloading to load the latest version…'
			};
		}
		return {
			message:
				"Couldn't load the updated page assets. Please reload the page to finish updating."
		};
	}
};
