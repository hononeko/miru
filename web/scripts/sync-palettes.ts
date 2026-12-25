#!/usr/bin/env bun
// Synchronizes `src/lib/styles/palettes.css`, `src/lib/theme/paletteCatalog.generated.ts`, and the
// inline anti-FOUC palette map in `src/app.html` from the single source of truth in
// `src/lib/theme/paletteTokens.ts`.
//
//   bun run palettes:gen    # write generated CSS, runtime catalog, and app.html map
//   bun run palettes:check  # exit 1 if any derived file is out of sync

import { readFileSync, writeFileSync } from 'node:fs';
import { resolve } from 'node:path';
import process from 'node:process';
import {
	renderAppHtmlPalettesMap,
	renderPaletteCatalogTs,
	renderPalettesCss
} from '../src/lib/theme/paletteTokens';

const WEB_ROOT = resolve(import.meta.dirname, '..');
const PALETTES_CSS_PATH = resolve(WEB_ROOT, 'src/lib/styles/palettes.css');
const PALETTE_CATALOG_PATH = resolve(WEB_ROOT, 'src/lib/theme/paletteCatalog.generated.ts');
const APP_HTML_PATH = resolve(WEB_ROOT, 'src/app.html');
const APP_HTML_RE = /(\/\* @palettes:start \*\/\s*var palettes = )\{[\s\S]*?\}(;\s*\/\* @palettes:end \*\/)/;

const checkOnly = process.argv.includes('--check');

function readFileIfExists(path: string): string {
	try {
		return readFileSync(path, 'utf8');
	} catch (error) {
		if ((error as NodeJS.ErrnoException).code === 'ENOENT') {
			return '';
		}
		throw error;
	}
}

const expectedCss = renderPalettesCss();
const currentCss = readFileSync(PALETTES_CSS_PATH, 'utf8');

const expectedCatalog = renderPaletteCatalogTs();
const currentCatalog = readFileIfExists(PALETTE_CATALOG_PATH);

const currentHtml = readFileSync(APP_HTML_PATH, 'utf8');
if (!APP_HTML_RE.test(currentHtml)) {
	console.error('ERROR: Missing /* @palettes:start */ ... /* @palettes:end */ markers in src/app.html');
	process.exit(2);
}
const expectedHtml = currentHtml.replace(APP_HTML_RE, `$1${renderAppHtmlPalettesMap()}$2`);

if (checkOnly) {
	const drifted: string[] = [];
	if (currentCss !== expectedCss) drifted.push('src/lib/styles/palettes.css');
	if (currentCatalog !== expectedCatalog) drifted.push('src/lib/theme/paletteCatalog.generated.ts');
	if (currentHtml !== expectedHtml) drifted.push('src/app.html');
	if (drifted.length > 0) {
		console.error(`DRIFT: ${drifted.join(', ')} out of sync with src/lib/theme/paletteTokens.ts. Run: bun run palettes:gen`);
		process.exit(1);
	}
	console.log('OK: palettes.css, paletteCatalog.generated.ts, and app.html match src/lib/theme/paletteTokens.ts');
	process.exit(0);
}

if (currentCss !== expectedCss) {
	writeFileSync(PALETTES_CSS_PATH, expectedCss, 'utf8');
	console.log('Updated src/lib/styles/palettes.css');
}
if (currentCatalog !== expectedCatalog) {
	writeFileSync(PALETTE_CATALOG_PATH, expectedCatalog, 'utf8');
	console.log('Updated src/lib/theme/paletteCatalog.generated.ts');
}
if (currentHtml !== expectedHtml) {
	writeFileSync(APP_HTML_PATH, expectedHtml, 'utf8');
	console.log('Updated src/app.html');
}
console.log('Synced palette tokens from src/lib/theme/paletteTokens.ts');
