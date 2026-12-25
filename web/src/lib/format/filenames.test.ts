import { describe, expect, it } from 'vitest';
import { splitFilenameForMiddleTruncate } from './filenames';

describe('splitFilenameForMiddleTruncate', () => {
	it('preserves compound archive and encrypted backup extensions intact', () => {
		expect(
			splitFilenameForMiddleTruncate('miru-backup-20261214T120000Z-manual-abcd1234.db.gz.enc')
		).toEqual({
			stem: 'miru-backup-20261214T120000Z-manual-abcd1234',
			suffix: '.db.gz.enc'
		});

		expect(splitFilenameForMiddleTruncate('tautulli-2026-12-25.db.gz')).toEqual({
			stem: 'tautulli-2026-12-25',
			suffix: '.db.gz'
		});

		expect(splitFilenameForMiddleTruncate('EXPORT.TAR.GZ')).toEqual({
			stem: 'EXPORT',
			suffix: '.TAR.GZ'
		});
	});

	it('splits standard single extensions while keeping dotfiles and extensionless names intact', () => {
		expect(splitFilenameForMiddleTruncate('tautulli.sqlite3')).toEqual({
			stem: 'tautulli',
			suffix: '.sqlite3'
		});

		expect(splitFilenameForMiddleTruncate('stale-media-2026-12-25.csv')).toEqual({
			stem: 'stale-media-2026-12-25',
			suffix: '.csv'
		});

		expect(splitFilenameForMiddleTruncate('.env')).toEqual({
			stem: '.env',
			suffix: ''
		});

		expect(splitFilenameForMiddleTruncate('README')).toEqual({
			stem: 'README',
			suffix: ''
		});

		expect(splitFilenameForMiddleTruncate('trailing-dot.')).toEqual({
			stem: 'trailing-dot.',
			suffix: ''
		});

		expect(splitFilenameForMiddleTruncate('')).toEqual({
			stem: '',
			suffix: ''
		});
	});
});
