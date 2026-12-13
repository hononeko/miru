const PENDING_AUTH_REDIRECT_KEY = 'miru.auth.pendingRedirect';
// eslint-disable-next-line no-control-regex
const CONTROL_CHAR_REGEX = /[\u0000-\u001f\u007f]/;

/**
 * Validates that a post-login return path is a safe same-origin relative URL
 * and does not target `/login` or `/setup`. Returns `null` when invalid.
 */
export function validateAuthRedirect(path: string | null | undefined): string | null {
	if (!path || CONTROL_CHAR_REGEX.test(path)) return null;
	if (!path.startsWith('/') || path.startsWith('//') || path.startsWith('/\\')) return null;

	let parsed: URL;
	try {
		parsed = new URL(path, 'https://miru.local');
	} catch {
		return null;
	}

	if (parsed.origin !== 'https://miru.local') return null;
	if (parsed.pathname.startsWith('//') || parsed.pathname.startsWith('/\\')) return null;

	const pathname = parsed.pathname;
	if (
		pathname === '/login' ||
		pathname.startsWith('/login/') ||
		pathname === '/setup' ||
		pathname.startsWith('/setup/') ||
		pathname === '/api' ||
		pathname.startsWith('/api/') ||
		pathname === '/tautulli' ||
		pathname.startsWith('/tautulli/')
	) {
		return null;
	}

	return `${parsed.pathname}${parsed.search}${parsed.hash}`;
}

/**
 * Persists a validated non-root post-login redirect in `sessionStorage` so
 * OIDC callbacks returning to `/` can restore the user's deep link.
 */
export function savePendingAuthRedirect(path: string | null | undefined): void {
	const safe = validateAuthRedirect(path);
	try {
		if (typeof sessionStorage === 'undefined') return;
		if (!safe || safe === '/') {
			sessionStorage.removeItem(PENDING_AUTH_REDIRECT_KEY);
			return;
		}
		sessionStorage.setItem(PENDING_AUTH_REDIRECT_KEY, safe);
	} catch {
		// Ignore disabled storage or quota errors
	}
}

/**
 * Reads and clears any pending post-login redirect stored in `sessionStorage`,
 * re-validating the value before returning it.
 */
export function consumePendingAuthRedirect(): string | null {
	try {
		if (typeof sessionStorage === 'undefined') return null;
		const raw = sessionStorage.getItem(PENDING_AUTH_REDIRECT_KEY);
		sessionStorage.removeItem(PENDING_AUTH_REDIRECT_KEY);
		return validateAuthRedirect(raw);
	} catch {
		return null;
	}
}

/**
 * Removes any pending post-login redirect from `sessionStorage`.
 */
export function clearPendingAuthRedirect(): void {
	try {
		if (typeof sessionStorage === 'undefined') return;
		sessionStorage.removeItem(PENDING_AUTH_REDIRECT_KEY);
	} catch {
		// Ignore disabled storage errors
	}
}
