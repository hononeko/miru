import { describe, expect, it } from 'vitest';
import {
	buildPaginationItems,
	cn,
	MIN_PASSWORD_LENGTH,
	safeHttpUrl,
	safeInitial,
	safeInitials,
	validatePassword
} from './utils';

describe('cn', () => {
	it('merges Tailwind classes and filters falsy values', () => {
		expect(cn('px-2 py-1', false && 'hidden', 'px-4')).toBe('py-1 px-4');
	});
});

describe('safeInitial and safeInitials', () => {
	it('extracts a single uppercase initial with ? fallback', () => {
		expect(safeInitial('sergiu')).toBe('S');
		expect(safeInitial('   ')).toBe('?');
		expect(safeInitial(null)).toBe('?');
	});

	it('returns up to two uppercase initials across spaces and punctuation separators', () => {
		expect(safeInitials('Alex Kerr')).toBe('AK');
		expect(safeInitials('alex.kerr')).toBe('AK');
		expect(safeInitials('alex_kerr')).toBe('AK');
		expect(safeInitials('alex-kerr')).toBe('AK');
		expect(safeInitials('alice')).toBe('A');
		expect(safeInitials('   ')).toBe('?');
		expect(safeInitials(null)).toBe('?');
	});
});

describe('validatePassword', () => {
	it('enforces password length and character complexity rules', () => {
		expect(MIN_PASSWORD_LENGTH).toBe(12);
		expect(validatePassword('Short1a')).toContain('at least 12 characters');
		expect(validatePassword('alllowercase12')).toContain('at least 1 uppercase letter');
		expect(validatePassword('ALLUPPERCASE12')).toContain('at least 1 lowercase letter');
		expect(validatePassword('NoDigitsHereAtAll')).toContain('at least 1 digit');
		expect(validatePassword('ValidPassword1')).toBeNull();
	});
});

describe('buildPaginationItems', () => {
	it('returns all pages when totalPages <= 7 and collapses larger ranges with ellipses', () => {
		expect(buildPaginationItems(1, 0)).toEqual([]);
		expect(buildPaginationItems(1, 1)).toEqual([1]);
		expect(buildPaginationItems(3, 5)).toEqual([1, 2, 3, 4, 5]);
		expect(buildPaginationItems(4, 7)).toEqual([1, 2, 3, 4, 5, 6, 7]);

		expect(buildPaginationItems(1, 32)).toEqual([1, 2, 3, 4, 5, 'ellipsis', 32]);
		expect(buildPaginationItems(4, 32)).toEqual([1, 2, 3, 4, 5, 'ellipsis', 32]);
		expect(buildPaginationItems(5, 32)).toEqual([1, 'ellipsis', 4, 5, 6, 'ellipsis', 32]);
		expect(buildPaginationItems(16, 32)).toEqual([1, 'ellipsis', 15, 16, 17, 'ellipsis', 32]);
		expect(buildPaginationItems(29, 32)).toEqual([1, 'ellipsis', 28, 29, 30, 31, 32]);
		expect(buildPaginationItems(32, 32)).toEqual([1, 'ellipsis', 28, 29, 30, 31, 32]);

		// Out-of-range page numbers clamp cleanly
		expect(buildPaginationItems(-5, 32)).toEqual([1, 2, 3, 4, 5, 'ellipsis', 32]);
		expect(buildPaginationItems(99, 32)).toEqual([1, 'ellipsis', 28, 29, 30, 31, 32]);
	});
});

describe('safeHttpUrl', () => {
	it('accepts http(s) URLs and rejects unsafe schemes, relative paths, and embedded credentials', () => {
		expect(
			safeHttpUrl('https://plex.example.com/web/index.html#!/server/m1/details?key=%2Flibrary%2Fmetadata%2F1')
		).toBe('https://plex.example.com/web/index.html#!/server/m1/details?key=%2Flibrary%2Fmetadata%2F1');
		expect(safeHttpUrl('  http://192.168.1.50:8096/web/#/details?id=123  ')).toBe(
			'http://192.168.1.50:8096/web/#/details?id=123'
		);
		expect(safeHttpUrl('javascript:alert(1)')).toBeNull();
		expect(safeHttpUrl('data:text/html,<script>alert(1)</script>')).toBeNull();
		expect(safeHttpUrl('ftp://files.example.com/a')).toBeNull();
		expect(safeHttpUrl('https://user:pass@plex.example.com')).toBeNull();
		expect(safeHttpUrl('/relative/path')).toBeNull();
		expect(safeHttpUrl('')).toBeNull();
		expect(safeHttpUrl(null)).toBeNull();
	});
});
