export const SERVER_SLUG_MAX_LENGTH = 63;

export const RESERVED_SERVER_SLUGS: ReadonlySet<string> = new Set([
	'api',
	'healthz',
	'readyz',
	'tautulli',
	'admin',
	'all',
	'default',
	'info'
]);

const CANONICAL_SLUG_REGEX = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/;

export function normalizeServerSlug(raw: string): string {
	return raw.trim().toLowerCase();
}

export interface ValidateServerSlugOptions {
	required?: boolean;
	existingSlugs?: ReadonlySet<string>;
}

/**
 * Validates a media server slug matching the backend `MediaServerSlug` contract.
 * Returns a human-readable error message, or `null` when valid.
 */
export function validateServerSlug(
	raw: string,
	options: ValidateServerSlugOptions = {}
): string | null {
	const { required = false, existingSlugs } = options;
	const normalized = normalizeServerSlug(raw);

	if (!normalized) {
		return required ? 'Slug is required.' : null;
	}
	if (normalized.length > SERVER_SLUG_MAX_LENGTH) {
		return `Slug must be at most ${SERVER_SLUG_MAX_LENGTH} characters.`;
	}
	if (!CANONICAL_SLUG_REGEX.test(normalized)) {
		return 'Use lowercase letters, digits, and internal hyphens only (must start and end with a letter or digit).';
	}
	if (RESERVED_SERVER_SLUGS.has(normalized)) {
		return `'${normalized}' is reserved and cannot be used as a server slug.`;
	}
	if (existingSlugs?.has(normalized)) {
		return `Slug '${normalized}' is already used by another server.`;
	}
	return null;
}
