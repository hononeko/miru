import type { PaletteGroup, PaletteId, PaletteMode } from './paletteTokens';
import { DEFAULT_PALETTE_ID, GENERATED_PALETTES } from './paletteCatalog.generated';

export type { PaletteGroup, PaletteId, PaletteMode };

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

export const DEFAULT_PALETTE: PaletteId = DEFAULT_PALETTE_ID;

export const PALETTES: readonly PaletteDefinition[] = GENERATED_PALETTES;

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
