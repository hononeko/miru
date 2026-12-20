import type { PalettePreference } from '$api/types';

export type PaletteId = PalettePreference;
export type PaletteGroup = 'miru' | 'community';

export interface PaletteSwatchSet {
	canvas: string;
	card: string;
	primary: string;
	accent: string;
}

export interface PaletteDefinition {
	id: PaletteId;
	name: string;
	group: PaletteGroup;
	variantLabel: {
		light: string;
		dark: string;
	};
	description: string;
	swatches: {
		light: PaletteSwatchSet;
		dark: PaletteSwatchSet;
	};
	themeColor: {
		light: string;
		dark: string;
	};
}

export const DEFAULT_PALETTE: PaletteId = 'hononeko';

export const PALETTES: readonly PaletteDefinition[] = [
	{
		id: 'hononeko',
		name: 'Hononeko',
		group: 'miru',
		variantLabel: { light: 'Light', dark: 'Dark' },
		description: 'Tabby orange and spruce green — Miru default.',
		swatches: {
			light: { canvas: '#F5F7F5', card: '#FFFFFF', primary: '#E07A2C', accent: '#1F4D3A' },
			dark: { canvas: '#030705', card: '#08130D', primary: '#F08A3C', accent: '#5C7A68' }
		},
		themeColor: { light: '#F5F7F5', dark: '#030705' }
	},
	{
		id: 'monochrome',
		name: 'Monochrome',
		group: 'miru',
		variantLabel: { light: 'Alabaster', dark: 'Graphite' },
		description: 'Neutral graphite and alabaster so poster art leads.',
		swatches: {
			light: { canvas: '#F6F7F8', card: '#FFFFFF', primary: '#181A1F', accent: '#3B4250' },
			dark: { canvas: '#090A0C', card: '#131519', primary: '#F2F4F8', accent: '#6D7684' }
		},
		themeColor: { light: '#F6F7F8', dark: '#090A0C' }
	},
	{
		id: 'oled-cobalt',
		name: 'OLED Cobalt',
		group: 'miru',
		variantLabel: { light: 'Paper', dark: 'Pitch' },
		description: 'True black OLED dark canvas with royal cobalt accents.',
		swatches: {
			light: { canvas: '#F4F6FB', card: '#FFFFFF', primary: '#1D358A', accent: '#34415A' },
			dark: { canvas: '#000000', card: '#0B0E17', primary: '#446AE0', accent: '#687694' }
		},
		themeColor: { light: '#F4F6FB', dark: '#000000' }
	},
	{
		id: 'kintsugi',
		name: 'Kintsugi',
		group: 'miru',
		variantLabel: { light: 'Porcelain', dark: 'Lacquer' },
		description: 'True black OLED lacquer with 22k gold and stoneware porcelain.',
		swatches: {
			light: { canvas: '#F7F5F0', card: '#FFFEFA', primary: '#DDA328', accent: '#47423C' },
			dark: { canvas: '#000000', card: '#0E0D0B', primary: '#E8AD38', accent: '#6C665D' }
		},
		themeColor: { light: '#F7F5F0', dark: '#000000' }
	},
	{
		id: 'catppuccin',
		name: 'Catppuccin',
		group: 'community',
		variantLabel: { light: 'Latte', dark: 'Mocha' },
		description: 'Soft Mocha lilac and deep Latte plum with teal accents.',
		swatches: {
			light: { canvas: '#EFF1F5', card: '#FFFFFF', primary: '#4E2672', accent: '#0E4A52' },
			dark: { canvas: '#0C0C14', card: '#161624', primary: '#D6B8FF', accent: '#94E2D5' }
		},
		themeColor: { light: '#EFF1F5', dark: '#0C0C14' }
	},
	{
		id: 'nord',
		name: 'Nord',
		group: 'community',
		variantLabel: { light: 'Snow Storm', dark: 'Polar Night' },
		description: 'Calm arctic slate with glacier frost and deep fjord.',
		swatches: {
			light: { canvas: '#F3F6FA', card: '#FFFFFF', primary: '#1B4657', accent: '#344359' },
			dark: { canvas: '#0B0F16', card: '#161C26', primary: '#B4D4E4', accent: '#647691' }
		},
		themeColor: { light: '#F3F6FA', dark: '#0B0F16' }
	},
	{
		id: 'gruvbox',
		name: 'Gruvbox',
		group: 'community',
		variantLabel: { light: 'Soft Paper', dark: 'Dark' },
		description: 'Warm retro charcoal and soft paper with olive moss.',
		swatches: {
			light: { canvas: '#F6F2E7', card: '#FDFBF4', primary: '#3A4714', accent: '#54493E' },
			dark: { canvas: '#0C0B0A', card: '#191715', primary: '#B8BB26', accent: '#7D7466' }
		},
		themeColor: { light: '#F6F2E7', dark: '#0C0B0A' }
	},
	{
		id: 'rose-pine',
		name: 'Rosé Pine',
		group: 'community',
		variantLabel: { light: 'Dawn', dark: 'Main' },
		description: 'Dusty rose and deep pine on obsidian plum and dawn.',
		swatches: {
			light: { canvas: '#FAF4ED', card: '#FFFDF9', primary: '#944F5A', accent: '#1D4557' },
			dark: { canvas: '#0C0A14', card: '#161421', primary: '#EDC2C4', accent: '#567B8A' }
		},
		themeColor: { light: '#FAF4ED', dark: '#0C0A14' }
	}
] as const;

export const PALETTE_BY_ID: Readonly<Record<PaletteId, PaletteDefinition>> = Object.fromEntries(
	PALETTES.map((p) => [p.id, p])
) as Readonly<Record<PaletteId, PaletteDefinition>>;

const ALLOWED_PALETTE_IDS = new Set<string>(PALETTES.map((p) => p.id));

export function isPaletteId(value: unknown): value is PaletteId {
	return typeof value === 'string' && ALLOWED_PALETTE_IDS.has(value);
}

export function normalizePaletteId(value: unknown): PaletteId {
	if (typeof value === 'string') {
		const trimmed = value.trim();
		if (ALLOWED_PALETTE_IDS.has(trimmed)) {
			return trimmed as PaletteId;
		}
	}
	return DEFAULT_PALETTE;
}
