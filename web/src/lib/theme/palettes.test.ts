import { readdirSync, readFileSync } from 'node:fs';
import { join, relative, resolve } from 'node:path';
import { describe, expect, it } from 'vitest';
import { DEFAULT_PALETTE, normalizePaletteId, PALETTE_BY_ID, PALETTES, type PaletteId } from './palettes';
import { renderAppHtmlPalettesMap, renderPaletteCatalogTs, renderPalettesCss } from './paletteTokens';

const WEB_ROOT = resolve(import.meta.dirname, '../../..');
const PALETTES_CSS = readFileSync(resolve(WEB_ROOT, 'src/lib/styles/palettes.css'), 'utf8');
const PALETTE_CATALOG_TS = readFileSync(
	resolve(WEB_ROOT, 'src/lib/theme/paletteCatalog.generated.ts'),
	'utf8'
);
const APP_HTML = readFileSync(resolve(WEB_ROOT, 'src/app.html'), 'utf8');

const REQUIRED_TOKENS = [
	'--background',
	'--card',
	'--secondary',
	'--muted',
	'--border',
	'--ring-muted',
	'--foreground',
	'--muted-fg',
	'--subtle-fg',
	'--primary',
	'--primary-text',
	'--primary-soft',
	'--primary-fg',
	'--accent',
	'--accent-hi',
	'--accent-soft',
	'--accent-fg',
	'--input-border',
	'--focus-ring',
	'--switch-on',
	'--switch-knob-on',
	'--status-direct-play',
	'--status-direct-play-soft',
	'--status-direct-stream',
	'--status-direct-stream-soft',
	'--status-hw-transcode',
	'--status-hw-transcode-soft',
	'--status-sw-transcode',
	'--status-sw-transcode-soft',
	'--success',
	'--success-soft',
	'--warning',
	'--warning-soft',
	'--destructive',
	'--destructive-fg',
	'--destructive-soft',
	'--hold-confirm-fill',
	'--hold-confirm-fg',
	'--hold-confirm-shimmer',
	'--chart-1',
	'--chart-2',
	'--chart-3',
	'--chart-4',
	'--heat-1',
	'--heat-2',
	'--heat-3',
	'--heat-4',
	'--buffer-bar',
	'--live-glow',
	'--modal-backdrop-bg',
	'--modal-backdrop-filter',
	'--btn-sheen',
	'--progress-shimmer'
] as const;

const INVARIANT_STATUS_LIGHT: Record<string, string> = {
	'--status-direct-play': '#047857',
	'--status-direct-stream': '#0369a1',
	'--status-hw-transcode': '#6b35b5',
	'--status-sw-transcode': '#9e1071',
	'--success': '#166534',
	'--warning': '#694e00',
	'--destructive': '#d4174a',
	'--destructive-fg': '#ffffff'
};

const INVARIANT_STATUS_DARK: Record<string, string> = {
	'--status-direct-play': '#10b981',
	'--status-direct-stream': '#38bdf8',
	'--status-hw-transcode': '#9c7fd7',
	'--status-sw-transcode': '#ff8acd',
	'--success': '#4ade80',
	'--warning': '#eccd8c',
	'--destructive': '#f43f5e',
	'--destructive-fg': '#1a0508'
};

function parseCssBlock(css: string, selector: string): Record<string, string> {
	const escaped = selector.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
	const startMatch = css.match(new RegExp(`(?:^|\\n)${escaped}\\s*\\{`));
	if (!startMatch || startMatch.index === undefined) {
		throw new Error(`CSS selector not found: ${selector}`);
	}
	const openBrace = css.indexOf('{', startMatch.index);
	let depth = 0;
	let endBrace = -1;
	for (let i = openBrace; i < css.length; i++) {
		if (css[i] === '{') depth++;
		else if (css[i] === '}') {
			depth--;
			if (depth === 0) {
				endBrace = i;
				break;
			}
		}
	}
	if (endBrace === -1) throw new Error(`Unclosed CSS block for selector: ${selector}`);
	const body = css.slice(openBrace + 1, endBrace);
	const out: Record<string, string> = {};
	const declRe = /(--[a-z0-9-]+)\s*:\s*([^;]+);/gi;
	for (const m of body.matchAll(declRe)) {
		out[m[1].toLowerCase()] = m[2].trim();
	}
	return out;
}

function resolveVar(tokens: Record<string, string>, name: string): string {
	let val = tokens[name];
	for (let i = 0; i < 4 && val?.startsWith('var('); i++) {
		const inner = val.slice(4, -1).trim();
		val = tokens[inner];
	}
	if (!val) throw new Error(`Missing CSS token ${name}`);
	return val;
}

function hexToRgb(hex: string): [number, number, number] {
	const h = hex.replace('#', '').trim();
	if (h.length !== 6) throw new Error(`Expected 6-digit hex, got "${hex}"`);
	return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)];
}

function rgbToHex([r, g, b]: [number, number, number]): string {
	return (
		'#' +
		[r, g, b]
			.map((v) => Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, '0'))
			.join('')
	);
}

function srgbToLin(c: number): number {
	const n = c / 255;
	return n <= 0.04045 ? n / 12.92 : Math.pow((n + 0.055) / 1.055, 2.4);
}

function linToSrgb(c: number): number {
	const clamped = Math.max(0, Math.min(1, c));
	return Math.round(
		(clamped <= 0.0031308 ? 12.92 * clamped : 1.055 * Math.pow(clamped, 1 / 2.4) - 0.055) * 255
	);
}

function relLum(hex: string): number {
	const [r, g, b] = hexToRgb(hex).map(srgbToLin);
	return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

function contrast(a: string, b: string): number {
	const l1 = relLum(a);
	const l2 = relLum(b);
	return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
}

function mixSrgb(h1: string, h2: string, p1: number): string {
	const a = hexToRgb(h1);
	const b = hexToRgb(h2);
	return rgbToHex([a[0] * p1 + b[0] * (1 - p1), a[1] * p1 + b[1] * (1 - p1), a[2] * p1 + b[2] * (1 - p1)]);
}

function rgbToOklab([r, g, b]: [number, number, number]): [number, number, number] {
	const lr = srgbToLin(r);
	const lg = srgbToLin(g);
	const lb = srgbToLin(b);
	const l = Math.cbrt(0.4122214708 * lr + 0.5363325363 * lg + 0.0514459929 * lb);
	const m = Math.cbrt(0.2119034982 * lr + 0.6806995451 * lg + 0.1073969566 * lb);
	const s = Math.cbrt(0.0883024619 * lr + 0.2817188376 * lg + 0.6299787005 * lb);
	return [
		0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
		1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
		0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s
	];
}

function oklabDist(h1: string, h2: string): number {
	const [L1, a1, b1] = rgbToOklab(hexToRgb(h1));
	const [L2, a2, b2] = rgbToOklab(hexToRgb(h2));
	return Math.hypot(L1 - L2, a1 - a2, b1 - b2) * 100;
}

function oklabDL(h1: string, h2: string): number {
	return Math.abs(rgbToOklab(hexToRgb(h1))[0] - rgbToOklab(hexToRgb(h2))[0]);
}

const CVD_MATRICES = {
	deut: [
		[0.367322, 0.860646, -0.227968],
		[0.280085, 0.672501, 0.047413],
		[-0.01182, 0.04294, 0.968881]
	],
	prot: [
		[0.152286, 1.052583, -0.204868],
		[0.114503, 0.786281, 0.099216],
		[-0.003882, -0.048116, 1.051998]
	],
	trit: [
		[1.255528, -0.076749, -0.178779],
		[-0.078411, 0.930809, 0.147602],
		[0.004733, 0.691367, 0.3039]
	]
} as const;

function simCvd(hex: string, type: keyof typeof CVD_MATRICES): string {
	const [r, g, b] = hexToRgb(hex).map(srgbToLin);
	const m = CVD_MATRICES[type];
	return rgbToHex([
		linToSrgb(m[0][0] * r + m[0][1] * g + m[0][2] * b),
		linToSrgb(m[1][0] * r + m[1][1] * g + m[1][2] * b),
		linToSrgb(m[2][0] * r + m[2][1] * g + m[2][2] * b)
	]);
}

function resolveColorMix(expr: string, tokens: Record<string, string>): string {
	const match = expr.match(
		/color-mix\(in srgb,\s*(var\([^)]+\)|#[0-9a-f]+)\s+(\d+)%,\s*(var\([^)]+\)|#[0-9a-f]+)\)/i
	);
	if (!match) {
		throw new Error(`Unsupported color-mix expression: ${expr}`);
	}
	const resolvePart = (raw: string): string => {
		const trimmed = raw.trim();
		if (trimmed.startsWith('var(')) {
			return resolveVar(tokens, trimmed.slice(4, -1).trim());
		}
		return trimmed;
	};
	return mixSrgb(resolvePart(match[1]), resolvePart(match[3]), Number(match[2]) / 100);
}

function resolveRgbAlpha(expr: string): { hex: string; alpha: number } {
	const match = expr.match(/rgb\(\s*(\d+)\s+(\d+)\s+(\d+)\s*\/\s*([\d.]+)\s*\)/i);
	if (!match) {
		throw new Error(`Unsupported rgb() alpha expression: ${expr}`);
	}
	return {
		hex: rgbToHex([Number(match[1]), Number(match[2]), Number(match[3])]),
		alpha: Number(match[4])
	};
}

function getTokensFor(id: PaletteId, mode: 'light' | 'dark'): Record<string, string> {
	if (id === DEFAULT_PALETTE) {
		return parseCssBlock(PALETTES_CSS, mode === 'light' ? ':root' : '.dark');
	}
	return parseCssBlock(
		PALETTES_CSS,
		mode === 'light' ? `:root[data-palette='${id}']` : `:root[data-palette='${id}'].dark`
	);
}

describe('Theme engine palette contract & perceptual gates (MRU-38)', () => {
	it('keeps generated palettes.css, paletteCatalog.generated.ts, and app.html anti-FOUC map in byte-for-byte sync with paletteTokens.ts', () => {
		expect(PALETTES_CSS).toBe(renderPalettesCss());
		expect(PALETTE_CATALOG_TS).toBe(renderPaletteCatalogTs());
		const mapMatch = APP_HTML.match(/var palettes = (\{[\s\S]*?\});/);
		expect(mapMatch?.[1]).toBe(renderAppHtmlPalettesMap());
	});

	it('forbids runtime imports of paletteTokens.ts from non-test browser source files', () => {
		const srcRoot = resolve(WEB_ROOT, 'src');
		const offenders: string[] = [];
		const walk = (dir: string) => {
			for (const entry of readdirSync(dir, { withFileTypes: true })) {
				const full = join(dir, entry.name);
				if (entry.isDirectory()) {
					walk(full);
				} else if (
					(entry.name.endsWith('.ts') || entry.name.endsWith('.svelte')) &&
					!entry.name.endsWith('.test.ts') &&
					!entry.name.endsWith('.spec.ts')
				) {
					const rel = relative(srcRoot, full).replace(/\\/g, '/');
					if (rel === 'lib/theme/paletteTokens.ts') continue;
					const content = readFileSync(full, 'utf8');
					const runtimeImportRe =
						/(?:^|\n)\s*import\s+(?!type\b)[\s\S]*?\bfrom\s+['"][^'"]*paletteTokens(?:\.ts)?['"]|\bimport\s*\(\s*['"][^'"]*paletteTokens(?:\.ts)?['"]\s*\)/;
					if (runtimeImportRe.test(content)) {
						offenders.push(rel);
					}
				}
			}
		};
		walk(srcRoot);
		expect(offenders).toEqual([]);
	});
	it('normalizes unknown palette IDs safely to hononeko', () => {
		expect(normalizePaletteId('oled-cobalt')).toBe('oled-cobalt');
		expect(normalizePaletteId('  nord  ')).toBe('nord');
		expect(normalizePaletteId('prism-rose')).toBe(DEFAULT_PALETTE);
		expect(normalizePaletteId(null)).toBe(DEFAULT_PALETTE);
		expect(normalizePaletteId(undefined)).toBe(DEFAULT_PALETTE);
	});

	it('keeps app.html anti-FOUC theme-color map in exact sync with palettes.ts', () => {
		const match = APP_HTML.match(/var palettes = (\{[\s\S]*?\});/);
		expect(match).not.toBeNull();
		const parsed = Function(`"use strict"; return (${match![1]});`)() as Record<string, [string, string]>;
		expect(Object.keys(parsed).sort()).toEqual(PALETTES.map((p) => p.id).sort());
		for (const p of PALETTES) {
			expect(parsed[p.id][0].toUpperCase()).toBe(p.themeColor.light.toUpperCase());
			expect(parsed[p.id][1].toUpperCase()).toBe(p.themeColor.dark.toUpperCase());
		}
	});

	for (const palette of PALETTES) {
		for (const mode of ['light', 'dark'] as const) {
			describe(`${palette.id} (${mode})`, () => {
				const tokens = getTokensFor(palette.id, mode);
				const hex = (name: string) => resolveVar(tokens, name);

				it('defines every required semantic token and matches palettes.ts swatches & themeColor', () => {
					for (const req of REQUIRED_TOKENS) {
						expect(tokens[req], `${palette.id}.${mode} missing ${req}`).toBeTruthy();
					}
					const sw = PALETTE_BY_ID[palette.id].swatches[mode];
					expect(hex('--background').toUpperCase()).toBe(sw.canvas.toUpperCase());
					expect(hex('--card').toUpperCase()).toBe(sw.card.toUpperCase());
					expect(hex('--primary').toUpperCase()).toBe(sw.primary.toUpperCase());
					expect(hex('--accent').toUpperCase()).toBe(sw.accent.toUpperCase());
					expect(hex('--background').toUpperCase()).toBe(
						PALETTE_BY_ID[palette.id].themeColor[mode].toUpperCase()
					);
				});

				it('locks all 7 status foreground inks to Hononeko #59 invariants', () => {
					const expected = mode === 'light' ? INVARIANT_STATUS_LIGHT : INVARIANT_STATUS_DARK;
					for (const [token, expectedHex] of Object.entries(expected)) {
						expect(hex(token).toLowerCase(), `${palette.id}.${mode} ${token}`).toBe(expectedHex);
					}
				});

				it('passes WCAG 2.2 AA (>= 4.5:1) for all text, status, hold-to-confirm, and wrapped chart pairs', () => {
					const canvas = hex('--background');
					const card = hex('--card');
					const elevated = hex('--secondary');

					for (const fgToken of ['--foreground', '--muted-fg', '--subtle-fg']) {
						for (const [bgName, bg] of [
							['canvas', canvas],
							['card', card],
							['elevated', elevated]
						] as const) {
							expect(
								contrast(hex(fgToken), bg),
								`${fgToken} on ${bgName}`
							).toBeGreaterThanOrEqual(4.5);
						}
					}

					expect(contrast(hex('--primary-fg'), hex('--primary')), 'primary-fg on primary').toBeGreaterThanOrEqual(4.5);
					for (const bg of [canvas, card, elevated, hex('--primary-soft')]) {
						expect(contrast(hex('--primary-text'), bg)).toBeGreaterThanOrEqual(4.5);
					}
					// ::selection uses 25% --primary over surface with --foreground ink
					expect(
						contrast(hex('--foreground'), mixSrgb(hex('--primary'), card, 0.25)),
						'selection fg on 25% primary over card'
					).toBeGreaterThanOrEqual(4.5);

					expect(contrast(hex('--accent-fg'), hex('--accent')), 'accent-fg on accent').toBeGreaterThanOrEqual(4.5);
					for (const bg of [card, elevated, hex('--accent-soft')]) {
						expect(contrast(hex('--accent-hi'), bg)).toBeGreaterThanOrEqual(4.5);
					}

					const statusPairs: [string, string][] = [
						['--status-direct-play', '--status-direct-play-soft'],
						['--status-direct-stream', '--status-direct-stream-soft'],
						['--status-hw-transcode', '--status-hw-transcode-soft'],
						['--status-sw-transcode', '--status-sw-transcode-soft'],
						['--success', '--success-soft'],
						['--warning', '--warning-soft'],
						['--destructive', '--destructive-soft']
					];
					for (const [inkTok, softTok] of statusPairs) {
						const ink = hex(inkTok);
						expect(contrast(ink, hex(softTok)), `${inkTok} on ${softTok}`).toBeGreaterThanOrEqual(4.5);
						expect(contrast(ink, card), `${inkTok} on card`).toBeGreaterThanOrEqual(4.5);
						expect(contrast(ink, canvas), `${inkTok} on canvas`).toBeGreaterThanOrEqual(4.5);
					}
					expect(contrast(hex('--destructive-fg'), hex('--destructive'))).toBeGreaterThanOrEqual(4.5);

					// Hold-to-confirm contrast on both track and fill
					const holdFill = resolveColorMix(tokens['--hold-confirm-fill'], tokens);
					const holdFg = resolveColorMix(tokens['--hold-confirm-fg'], tokens);
					expect(contrast(holdFg, hex('--destructive-soft'))).toBeGreaterThanOrEqual(4.5);
					expect(contrast(holdFg, holdFill)).toBeGreaterThanOrEqual(4.5);

					// wrappedHighlights.ts uses text-chart-2 and text-chart-3 as foreground inks
					for (const cTok of ['--chart-2', '--chart-3']) {
						expect(contrast(hex(cTok), card), `${cTok} on card`).toBeGreaterThanOrEqual(4.5);
						expect(contrast(hex(cTok), elevated), `${cTok} on elevated`).toBeGreaterThanOrEqual(4.5);
					}
				});

				it('passes WCAG 1.4.11 (>= 3:1) UI boundaries, surface elevation floors, and status OKLab clearance', () => {
					const canvas = hex('--background');
					const card = hex('--card');
					const elevated = hex('--secondary');
					const muted = hex('--muted');

					expect(contrast(hex('--input-border'), card)).toBeGreaterThanOrEqual(3.0);
					expect(contrast(hex('--input-border'), canvas)).toBeGreaterThanOrEqual(3.0);
					expect(contrast(hex('--focus-ring'), card)).toBeGreaterThanOrEqual(3.0);
					expect(contrast(hex('--focus-ring'), canvas)).toBeGreaterThanOrEqual(3.0);
					expect(contrast(hex('--switch-on'), card)).toBeGreaterThanOrEqual(3.0);
					expect(contrast(hex('--switch-knob-on'), hex('--switch-on'))).toBeGreaterThanOrEqual(3.0);

					if (mode === 'dark') {
						const uncheckedCheckbox = mixSrgb(hex('--input-border'), hex('--switch-on'), 0.82);
						expect(contrast(uncheckedCheckbox, elevated)).toBeGreaterThanOrEqual(3.0);
						expect(contrast(uncheckedCheckbox, hex('--warning-soft'))).toBeGreaterThanOrEqual(3.0);
						expect(contrast(hex('--border'), card)).toBeGreaterThanOrEqual(1.51);
						expect(oklabDL(card, canvas)).toBeGreaterThanOrEqual(0.045);
					} else {
						expect(contrast(hex('--border'), card)).toBeGreaterThanOrEqual(1.35);
					}

					const emptyHeat = mixSrgb(muted, card, 0.6);
					const heatHexes = [hex('--heat-1'), hex('--heat-2'), hex('--heat-3'), hex('--heat-4')];
					for (const hTok of ['--heat-1', '--heat-2', '--heat-3', '--heat-4']) {
						expect(contrast(hex(hTok), emptyHeat), `${hTok} vs empty heat cell`).toBeGreaterThanOrEqual(3.0);
					}
					if (mode === 'dark') {
						const heatL = heatHexes.map((h) => rgbToOklab(hexToRgb(h))[0]);
						expect(heatL[1], 'dark heat-2 lighter than heat-1').toBeGreaterThan(heatL[0]);
						expect(heatL[2], 'dark heat-3 lighter than heat-2').toBeGreaterThan(heatL[1]);
						// Peak heat-4 either continues ascending in lightness or shifts cleanly into a peak hue (>= 15 OKLab)
						expect(
							heatL[3] > heatL[2] || oklabDist(heatHexes[3], heatHexes[2]) >= 15,
							'dark heat-4 peak must ascend or shift hue distinctly from heat-3'
						).toBe(true);
					}

					const track = mode === 'light' ? elevated : muted;
					const progressFill = mode === 'light' ? hex('--chart-1') : hex('--primary');
					expect(contrast(progressFill, track), 'progress fill vs track').toBeGreaterThanOrEqual(3.0);

					// Transcoder buffer bar: >= 3:1 vs track and visually distinct from active progress fill
					const bufferBar = hex('--buffer-bar');
					expect(contrast(bufferBar, track), 'buffer-bar vs track').toBeGreaterThanOrEqual(3.0);
					expect(oklabDist(bufferBar, progressFill), 'buffer-bar vs progress fill').toBeGreaterThanOrEqual(10.0);

					// Hover sheen & transcoding progress shimmer remain perceptible on every theme's primary/progress fill
					const sheen = resolveRgbAlpha(tokens['--btn-sheen']);
					expect(
						oklabDist(mixSrgb(sheen.hex, hex('--primary'), sheen.alpha), hex('--primary')),
						'btn-sheen visibility on primary'
					).toBeGreaterThanOrEqual(4.0);
					const shimmer = resolveRgbAlpha(tokens['--progress-shimmer']);
					expect(
						oklabDist(mixSrgb(shimmer.hex, progressFill, shimmer.alpha), progressFill),
						'progress-shimmer visibility on progress fill'
					).toBeGreaterThanOrEqual(5.0);

					// Brand primary & accent vs all 5 core statuses >= 11.4 OKLab x100
					const coreStatuses = [
						hex('--status-direct-play'),
						hex('--status-direct-stream'),
						hex('--status-hw-transcode'),
						hex('--status-sw-transcode'),
						hex('--destructive')
					];
					for (const brandTok of ['--primary', '--accent']) {
						for (const st of coreStatuses) {
							expect(oklabDist(hex(brandTok), st), `${brandTok} vs ${st}`).toBeGreaterThanOrEqual(11.4);
						}
					}
				});

				if (palette.id !== DEFAULT_PALETTE) {
					it('passes all-pairs Viénot 1999 CVD (>= 12.0 OKLab) across --chart-1..4', () => {
						const charts = [hex('--chart-1'), hex('--chart-2'), hex('--chart-3'), hex('--chart-4')];
						for (let i = 0; i < charts.length; i++) {
							for (let j = i + 1; j < charts.length; j++) {
								expect(oklabDist(charts[i], charts[j]), `c${i + 1}-c${j + 1} normal`).toBeGreaterThanOrEqual(12.0);
								for (const cvd of ['deut', 'prot', 'trit'] as const) {
									expect(
										oklabDist(simCvd(charts[i], cvd), simCvd(charts[j], cvd)),
										`c${i + 1}-c${j + 1} ${cvd}`
									).toBeGreaterThanOrEqual(12.0);
								}
							}
						}
					});
				}
			});
		}
	}
});
