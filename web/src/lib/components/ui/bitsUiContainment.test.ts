import fs from 'node:fs';
import path from 'node:path';
import { describe, expect, it } from 'vitest';

const WEB_SRC_DIR = path.resolve(__dirname, '../../..');
const ALLOWED_UI_DIR = path.resolve(__dirname);

const BITS_UI_IMPORT_RE = /(?:from\s+['"]bits-ui['"]|import\s*\(\s*['"]bits-ui['"]\s*\))/;

function walkSourceFiles(dir: string): string[] {
	const results: string[] = [];
	const stack = [dir];
	while (stack.length > 0) {
		const current = stack.pop()!;
		for (const entry of fs.readdirSync(current, { withFileTypes: true })) {
			const full = path.join(current, entry.name);
			if (entry.isDirectory()) {
				stack.push(full);
			} else if (
				entry.isFile() &&
				(entry.name.endsWith('.svelte') || entry.name.endsWith('.ts') || entry.name.endsWith('.js')) &&
				!entry.name.endsWith('.test.ts') &&
				!entry.name.endsWith('.spec.ts')
			) {
				results.push(full);
			}
		}
	}
	return results.sort();
}

describe('bits-ui containment', () => {
	it('forbids direct bits-ui imports outside web/src/lib/components/ui/', () => {
		const violations: string[] = [];
		for (const file of walkSourceFiles(WEB_SRC_DIR)) {
			const relFromAllowed = path.relative(ALLOWED_UI_DIR, file);
			const insideUiPrimitives = !relFromAllowed.startsWith('..') && !path.isAbsolute(relFromAllowed);
			if (insideUiPrimitives) continue;

			const content = fs.readFileSync(file, 'utf8');
			if (BITS_UI_IMPORT_RE.test(content)) {
				violations.push(path.relative(WEB_SRC_DIR, file).split(path.sep).join('/'));
			}
		}

		expect(violations).toEqual([]);
	});
});
