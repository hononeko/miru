import { describe, expect, it } from 'vitest';
import { normalizeServerSlug, SERVER_SLUG_MAX_LENGTH, validateServerSlug } from './serverSlug';

describe('serverSlug', () => {
	it('accepts blank slugs when optional and rejects when required', () => {
		expect(validateServerSlug('')).toBeNull();
		expect(validateServerSlug('   ')).toBeNull();
		expect(validateServerSlug('', { required: true })).toContain('required');
	});

	it('accepts valid canonical slugs after trimming and lowercasing', () => {
		expect(normalizeServerSlug('  Plex-Main-4K  ')).toBe('plex-main-4k');
		expect(validateServerSlug('  Plex-Main-4K  ', { required: true })).toBeNull();
		expect(validateServerSlug('a', { required: true })).toBeNull();
		expect(validateServerSlug('a'.repeat(SERVER_SLUG_MAX_LENGTH))).toBeNull();
	});

	it('rejects invalid formats, overly long slugs, reserved names, and duplicates', () => {
		expect(validateServerSlug('-leading')).toContain('lowercase letters');
		expect(validateServerSlug('trailing-')).toContain('lowercase letters');
		expect(validateServerSlug('has space')).toContain('lowercase letters');
		expect(validateServerSlug('a'.repeat(SERVER_SLUG_MAX_LENGTH + 1))).toContain('63');
		expect(validateServerSlug('tautulli')).toContain('reserved');
		expect(validateServerSlug('ADMIN')).toContain('reserved');
		expect(validateServerSlug('plex-main', { existingSlugs: new Set(['plex-main']) })).toContain(
			'already used'
		);
	});
});
