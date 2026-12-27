#!/usr/bin/env bun
/**
 * Build-time static HTML patcher for `demo/Dockerfile.demo`.
 *
 * Injects `/demo-overlay.css` and `/demo-overlay.js` into Miru's compiled `index.html` without
 * modifying any existing inline `<script>` blocks (preserving Miru's startup SHA-256 CSP hashes)
 * or `/_app/immutable/` references (preserving Service Worker manifest validation), then writes
 * uncompressed, `.gz`, and `.br` variants for Ktor's `StaticWebRoutes` precompressed negotiation.
 */
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

const CSS_LINK_TAG = '\t\t<link rel="stylesheet" href="/demo-overlay.css" />';
const JS_SCRIPT_TAG = '\t\t<script src="/demo-overlay.js" defer></script>';

export function patchIndexHtml(rawHtml) {
	if (typeof rawHtml !== 'string' || !rawHtml.includes('</head>') || !rawHtml.includes('</body>')) {
		throw new Error('Input index.html is missing required </head> or </body> closing tags');
	}
	let html = rawHtml;
	if (!html.includes('/demo-overlay.css')) {
		html = html.replace('</head>', `${CSS_LINK_TAG}\n\t</head>`);
	}
	if (!html.includes('/demo-overlay.js')) {
		html = html.replace('</body>', `${JS_SCRIPT_TAG}\n\t</body>`);
	}
	return html;
}

function writeWithPrecompressed(outputDir, fileName, contentBuffer) {
	const rawPath = path.join(outputDir, fileName);
	fs.writeFileSync(rawPath, contentBuffer, { mode: 0o644 });

	const gzBuffer = zlib.gzipSync(contentBuffer, { level: zlib.constants.Z_BEST_COMPRESSION });
	fs.writeFileSync(`${rawPath}.gz`, gzBuffer, { mode: 0o644 });

	const brBuffer = zlib.brotliCompressSync(contentBuffer, {
		params: {
			[zlib.constants.BROTLI_PARAM_MODE]: zlib.constants.BROTLI_MODE_TEXT,
			[zlib.constants.BROTLI_PARAM_QUALITY]: 11
		}
	});
	fs.writeFileSync(`${rawPath}.br`, brBuffer, { mode: 0o644 });
}

export function patchStaticBundle({ inputHtmlPath, overlayDir, outputDir }) {
	const rawHtml = fs.readFileSync(inputHtmlPath, 'utf8');
	const patchedHtml = patchIndexHtml(rawHtml);

	const cssPath = path.join(overlayDir, 'demo-overlay.css');
	const jsPath = path.join(overlayDir, 'demo-overlay.js');
	const cssBytes = fs.readFileSync(cssPath);
	const jsBytes = fs.readFileSync(jsPath);

	fs.mkdirSync(outputDir, { recursive: true });
	writeWithPrecompressed(outputDir, 'index.html', Buffer.from(patchedHtml, 'utf8'));
	writeWithPrecompressed(outputDir, 'demo-overlay.css', cssBytes);
	writeWithPrecompressed(outputDir, 'demo-overlay.js', jsBytes);

	return {
		files: [
			'index.html',
			'index.html.gz',
			'index.html.br',
			'demo-overlay.css',
			'demo-overlay.css.gz',
			'demo-overlay.css.br',
			'demo-overlay.js',
			'demo-overlay.js.gz',
			'demo-overlay.js.br'
		]
	};
}

if (import.meta.main) {
	const [inputHtmlPath, overlayDir, outputDir] = process.argv.slice(2);
	if (!inputHtmlPath || !overlayDir || !outputDir) {
		console.error('Usage: bun patch-index.mjs <input-index.html> <overlay-dir> <output-dir>');
		process.exit(1);
	}
	const result = patchStaticBundle({ inputHtmlPath, overlayDir, outputDir });
	console.log(`[demo-overlay] Patched ${result.files.length} static asset(s) into ${outputDir}`);
}
