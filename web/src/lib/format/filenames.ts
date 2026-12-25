const COMPOUND_EXTENSIONS = [
	'.sqlite3.gz.enc',
	'.sqlite.gz.enc',
	'.db.gz.enc',
	'.tar.zst.enc',
	'.tar.gz.enc',
	'.sqlite3.gz',
	'.sqlite.gz',
	'.db.gz',
	'.tar.gz',
	'.tar.zst',
	'.tar.xz',
	'.tar.bz2',
	'.json.gz',
	'.sql.gz',
	'.csv.gz',
	'.gz.enc'
] as const;

export interface MiddleTruncateParts {
	stem: string;
	suffix: string;
}

/**
 * Splits a filename into a truncatable stem and a non-shrinking extension suffix so long archive
 * or database filenames keep their extension (including compound suffixes like `.db.gz.enc`)
 * visible under tight layouts. Preserves dotfiles and extensionless names as a single stem.
 */
export function splitFilenameForMiddleTruncate(filename: string): MiddleTruncateParts {
	if (!filename) return { stem: '', suffix: '' };

	const lower = filename.toLowerCase();
	for (const compound of COMPOUND_EXTENSIONS) {
		if (lower.endsWith(compound) && filename.length > compound.length) {
			const splitAt = filename.length - compound.length;
			return {
				stem: filename.slice(0, splitAt),
				suffix: filename.slice(splitAt)
			};
		}
	}

	const lastDot = filename.lastIndexOf('.');
	if (lastDot <= 0) {
		return { stem: filename, suffix: '' };
	}

	const ext = filename.slice(lastDot);
	// Keep standard extensions (e.g. `.db`, `.sqlite3`, `.webmanifest`); ignore trailing dots or sentence-like suffixes
	if (/^\.[a-z0-9]{1,12}$/i.test(ext)) {
		return {
			stem: filename.slice(0, lastDot),
			suffix: ext
		};
	}

	return { stem: filename, suffix: '' };
}
