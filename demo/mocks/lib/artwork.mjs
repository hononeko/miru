import zlib from 'node:zlib';

const CRC_TABLE = (() => {
	const table = new Uint32Array(256);
	for (let n = 0; n < 256; n++) {
		let c = n;
		for (let k = 0; k < 8; k++) {
			c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
		}
		table[n] = c >>> 0;
	}
	return table;
})();

function crc32(buf) {
	let c = 0xffffffff;
	for (let i = 0; i < buf.length; i++) {
		c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8);
	}
	return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
	const len = Buffer.alloc(4);
	len.writeUInt32BE(data.length, 0);
	const typeBuf = Buffer.from(type, 'ascii');
	const crcBuf = Buffer.alloc(4);
	crcBuf.writeUInt32BE(crc32(Buffer.concat([typeBuf, data])), 0);
	return Buffer.concat([len, typeBuf, data, crcBuf]);
}

function hashSeed(seed) {
	let h = 2166136261;
	const str = String(seed);
	for (let i = 0; i < str.length; i++) {
		h ^= str.charCodeAt(i);
		h = Math.imul(h, 16777619) >>> 0;
	}
	return h >>> 0;
}

function hslToRgb(h, s, l) {
	const hh = ((h % 360) + 360) % 360;
	const c = (1 - Math.abs(2 * l - 1)) * s;
	const x = c * (1 - Math.abs(((hh / 60) % 2) - 1));
	const m = l - c / 2;
	let r = 0;
	let g = 0;
	let b = 0;
	if (hh < 60) [r, g, b] = [c, x, 0];
	else if (hh < 120) [r, g, b] = [x, c, 0];
	else if (hh < 180) [r, g, b] = [0, c, x];
	else if (hh < 240) [r, g, b] = [0, x, c];
	else if (hh < 300) [r, g, b] = [x, 0, c];
	else [r, g, b] = [c, 0, x];
	return [Math.round((r + m) * 255), Math.round((g + m) * 255), Math.round((b + m) * 255)];
}

function clampByte(v) {
	return v < 0 ? 0 : v > 255 ? 255 : Math.round(v);
}

function mixRgb(a, b, t) {
	const k = t < 0 ? 0 : t > 1 ? 1 : t;
	return [
		a[0] + (b[0] - a[0]) * k,
		a[1] + (b[1] - a[1]) * k,
		a[2] + (b[2] - a[2]) * k
	];
}

const PNG_CACHE = new Map();
const MAX_CACHE_ENTRIES = 512;

function cachePut(key, value) {
	if (PNG_CACHE.size >= MAX_CACHE_ENTRIES) {
		const oldest = PNG_CACHE.keys().next().value;
		if (oldest !== undefined) PNG_CACHE.delete(oldest);
	}
	PNG_CACHE.set(key, value);
}

const STYLE_DEFAULTS = {
	poster: { width: 300, height: 450 },
	backdrop: { width: 640, height: 360 },
	album: { width: 300, height: 300 },
	channel: { width: 320, height: 180 },
	avatar: { width: 160, height: 160 }
};

/**
 * Generates a crisp, deterministic RGB PNG tailored to Miru's artwork slots:
 * - `poster`: 2:3 cinematic poster with multi-stop atmosphere & unique geometric composition
 * - `backdrop`: 16:9 widescreen hero backdrop with subtle focal light and scrim-friendly base
 * - `album`: 1:1 album cover with grooved vinyl ring & vibrant accent label
 * - `channel`: 16:9 Live TV broadcast slate with signal-wave motif
 * - `avatar`: 1:1 user portrait silhouette with tonal halo
 */
export function generateMockPng(seed, options = {}) {
	const style = options.style ?? 'poster';
	const defaults = STYLE_DEFAULTS[style] ?? STYLE_DEFAULTS.poster;
	const width = Math.max(32, Math.min(800, Math.round(options.width ?? defaults.width)));
	const height = Math.max(32, Math.min(800, Math.round(options.height ?? defaults.height)));
	const explicitHue = typeof options.hue === 'number' ? Math.round(options.hue) : null;

	const cacheKey = `${style}:${width}x${height}:${explicitHue ?? 'auto'}:${seed}`;
	const cached = PNG_CACHE.get(cacheKey);
	if (cached) return cached;

	const h = hashSeed(seed);
	const baseHue = explicitHue ?? (h % 360);
	const secondaryHue = (baseHue + 34 + ((h >>> 7) % 52)) % 360;
	const accentHue = (baseHue + 165 + ((h >>> 15) % 45)) % 360;
	const motif = (h >>> 21) % 4;

	const deep = hslToRgb(baseHue, style === 'avatar' ? 0.52 : 0.48, style === 'backdrop' ? 0.11 : 0.14);
	const mid = hslToRgb(secondaryHue, style === 'channel' ? 0.62 : 0.54, style === 'avatar' ? 0.34 : 0.28);
	const bright = hslToRgb(secondaryHue, 0.66, style === 'backdrop' ? 0.38 : 0.46);
	const accent = hslToRgb(accentHue, 0.78, style === 'avatar' ? 0.74 : 0.66);
	const accentSoft = hslToRgb(accentHue, 0.68, 0.82);

	const stride = 1 + width * 3;
	const raw = Buffer.alloc(stride * height);
	const minDim = Math.min(width, height);
	const cx = width * (style === 'backdrop' ? 0.64 : 0.5);
	const cy = height * (style === 'poster' ? 0.42 : style === 'backdrop' ? 0.44 : 0.5);

	for (let y = 0; y < height; y++) {
		const rowOff = y * stride;
		raw[rowOff] = 0;
		const ny = y / height;
		for (let x = 0; x < width; x++) {
			const nx = x / width;
			const dx = x - cx;
			const dy = y - cy;
			const dist = Math.hypot(dx, dy);
			const ndist = dist / minDim;

			// Base multi-stop gradient
			let [r, g, b] = mixRgb(deep, mid, nx * 0.55 + ny * 0.55);

			if (style === 'poster') {
				// Soft atmospheric glow + subtle horizon + distinct title emblem
				const glow = Math.max(0, 1 - ndist * 1.45);
				[r, g, b] = mixRgb([r, g, b], bright, glow * 0.55);

				// Bottom cinematic darkening for clean title/scrim contrast
				if (ny > 0.68) {
					const bottomT = (ny - 0.68) / 0.32;
					[r, g, b] = mixRgb([r, g, b], [deep[0] * 0.55, deep[1] * 0.55, deep[2] * 0.55], bottomT * 0.72);
				}

				if (motif === 0) {
					// Concentric eclipse / orbital rings
					const ringA = Math.abs(ndist - 0.28) < 0.014;
					const ringB = Math.abs(ndist - 0.37) < 0.007;
					const sun = ndist < 0.17;
					if (sun) [r, g, b] = mixRgb([r, g, b], accent, 0.82);
					else if (ringA) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.85);
					else if (ringB) [r, g, b] = mixRgb([r, g, b], accent, 0.45);
				} else if (motif === 1) {
					// Monolith pillars + glowing horizon
					const inPillar = Math.abs(nx - 0.5) < 0.14 && ny > 0.22 && ny < 0.68;
					const inSide = Math.abs(Math.abs(nx - 0.5) - 0.22) < 0.035 && ny > 0.30 && ny < 0.66;
					const inHorizon = Math.abs(ny - 0.68) < 0.012 && nx > 0.12 && nx < 0.88;
					if (inPillar) [r, g, b] = mixRgb([r, g, b], accent, 0.24 + (0.68 - ny) * 0.9);
					else if (inSide) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.45);
					if (inHorizon) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.85);
				} else if (motif === 2) {
					// Diamond prism + layered diagonal light beams
					const diamond = Math.abs(nx - 0.5) * 1.45 + Math.abs(ny - 0.42);
					const inDiamond = diamond < 0.23;
					const inEdge = Math.abs(diamond - 0.27) < 0.014;
					const inBeam = Math.abs((nx * 0.8 + ny * 0.55) - 0.66) < 0.035;
					if (inBeam) [r, g, b] = mixRgb([r, g, b], bright, 0.4);
					if (inDiamond) [r, g, b] = mixRgb([r, g, b], accent, 0.72);
					else if (inEdge) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.8);
				} else {
					// Sine horizon waves + twin moons
					const waveY = 0.56 + Math.sin(nx * Math.PI * 3 + (h % 6)) * 0.055;
					const waveY2 = 0.63 + Math.cos(nx * Math.PI * 2.5 + 1.1) * 0.045;
					const moon = Math.hypot((nx - 0.52) * (width / height), ny - 0.34) < 0.11;
					if (moon) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.85);
					if (ny > waveY && ny < waveY + 0.035) [r, g, b] = mixRgb([r, g, b], accent, 0.75);
					else if (ny > waveY2 && ny < waveY2 + 0.025) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.55);
				}

				// Crisp inner editorial frame + bottom accent bar
				const borderX = Math.min(x, width - 1 - x);
				const borderY = Math.min(y, height - 1 - y);
				const onFrame =
					(borderX === 10 || borderY === 10) &&
					borderX >= 10 &&
					borderY >= 10;
				if (onFrame) {
					[r, g, b] = mixRgb([r, g, b], accentSoft, 0.22);
				}
				if (ny > 0.84 && ny < 0.855 && nx > 0.16 && nx < 0.58) {
					[r, g, b] = mixRgb([r, g, b], accent, 0.9);
				} else if (ny > 0.88 && ny < 0.89 && nx > 0.16 && nx < 0.42) {
					[r, g, b] = mixRgb([r, g, b], accentSoft, 0.5);
				}
			} else if (style === 'backdrop') {
				const focal = Math.max(0, 1 - ndist * 1.15);
				[r, g, b] = mixRgb([r, g, b], bright, focal * 0.6);
				const ring = Math.abs(ndist - 0.42) < 0.012;
				const orb = ndist < 0.19;
				if (orb) [r, g, b] = mixRgb([r, g, b], accent, 0.45);
				else if (ring) [r, g, b] = mixRgb([r, g, b], accentSoft, 0.32);
				// Subtle horizontal cinema light streak
				if (Math.abs(ny - 0.54) < 0.015) {
					[r, g, b] = mixRgb([r, g, b], accentSoft, 0.22 * (1 - Math.abs(nx - 0.64)));
				}
				// Left & bottom soft vignette for hero readability
				const leftScrim = Math.max(0, 1 - nx * 2.1);
				const bottomScrim = Math.max(0, (ny - 0.5) * 1.6);
				[r, g, b] = mixRgb([r, g, b], [deep[0] * 0.45, deep[1] * 0.45, deep[2] * 0.45], Math.min(0.8, leftScrim * 0.5 + bottomScrim * 0.55));
			} else if (style === 'album') {
				const outerR = minDim * 0.37;
				const innerR = outerR * 0.34;
				const glow = Math.max(0, 1 - ndist * 1.4);
				[r, g, b] = mixRgb([r, g, b], bright, glow * 0.45);
				if (dist <= outerR && dist >= innerR) {
					const groove = Math.sin(dist * 0.9) > 0.35 ? 16 : -10;
					r = r * 0.28 + groove;
					g = g * 0.28 + groove;
					b = b * 0.28 + groove;
					// Subtle specular vinyl sheen along diagonal
					const angle = Math.atan2(dy, dx);
					const sheen = Math.pow(Math.abs(Math.sin(angle * 2 + 0.7)), 6);
					[r, g, b] = mixRgb([r, g, b], [220, 230, 235], sheen * 0.18);
				} else if (dist < innerR && dist > innerR * 0.24) {
					[r, g, b] = mixRgb(accent, accentSoft, (ny - 0.35) * 1.5);
				} else if (dist <= innerR * 0.24) {
					[r, g, b] = [deep[0] * 0.5, deep[1] * 0.5, deep[2] * 0.5];
				}
			} else if (style === 'channel') {
				const outerR = minDim * 0.4;
				const innerR = outerR * 0.48;
				// Diagonal broadcast accent split
				if (nx * 0.75 + ny * 0.25 > 0.58) {
					[r, g, b] = mixRgb([r, g, b], bright, 0.32);
				}
				const inFrame =
					Math.abs(dx) < width * 0.39 &&
					Math.abs(dy) < height * 0.33 &&
					(Math.abs(dx) > width * 0.355 || Math.abs(dy) > height * 0.285);
				const inWave =
					dist > innerR * 0.55 &&
					dist < outerR &&
					Math.abs((dist % 14) - 7) < 2.3 &&
					dx > 0;
				const inDot = dist < innerR * 0.36;
				if (inFrame || inWave || inDot) {
					[r, g, b] = inDot ? accentSoft : accent;
				}
			} else if (style === 'avatar') {
				const bgGlow = Math.max(0, 1 - ndist * 1.3);
				[r, g, b] = mixRgb([r, g, b], bright, bgGlow * 0.5);
				// Subtle outer halo ring
				if (Math.abs(ndist - 0.44) < 0.025) {
					[r, g, b] = mixRgb([r, g, b], accentSoft, 0.55);
				}
				// Friendly abstract portrait head + shoulders silhouette
				const headDist = Math.hypot(nx - 0.5, ny - 0.39);
				const shouldersDist = Math.hypot((nx - 0.5) * 0.85, (ny - 0.87) * 1.05);
				if (headDist < 0.165 || (shouldersDist < 0.31 && ny > 0.58)) {
					[r, g, b] = mixRgb(accent, accentSoft, Math.max(0, 0.7 - ny) * 0.8);
				}
			}

			const off = rowOff + 1 + x * 3;
			raw[off] = clampByte(r);
			raw[off + 1] = clampByte(g);
			raw[off + 2] = clampByte(b);
		}
	}

	const ihdr = Buffer.alloc(13);
	ihdr.writeUInt32BE(width, 0);
	ihdr.writeUInt32BE(height, 4);
	ihdr[8] = 8;
	ihdr[9] = 2;
	ihdr[10] = 0;
	ihdr[11] = 0;
	ihdr[12] = 0;

	const png = Buffer.concat([
		Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
		pngChunk('IHDR', ihdr),
		pngChunk('IDAT', zlib.deflateSync(raw, { level: 6 })),
		pngChunk('IEND', Buffer.alloc(0))
	]);
	cachePut(cacheKey, png);
	return png;
}
