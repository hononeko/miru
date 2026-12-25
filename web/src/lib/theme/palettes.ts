import {
	DEFAULT_PALETTE_ID,
	PALETTE_TOKEN_SPECS,
	type PaletteGroup,
	type PaletteId,
	type PaletteMode,
	type PaletteTokenSpec
} from './paletteTokens';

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

function buildSwatchSet(tokens: Readonly<Record<string, string>>): PaletteSwatchSet {
	return {
		canvas: tokens['--background'].toUpperCase(),
		card: tokens['--card'].toUpperCase(),
		primary: tokens['--primary'].toUpperCase(),
		accent: tokens['--accent'].toUpperCase()
	};
}

function toPaletteDefinition(spec: PaletteTokenSpec): PaletteDefinition {
	return {
		id: spec.id,
		name: spec.name,
		group: spec.group,
		variantLabel: spec.variantLabel,
		description: spec.description,
		swatches: {
			light: buildSwatchSet(spec.tokens.light),
			dark: buildSwatchSet(spec.tokens.dark)
		},
		themeColor: {
			light: spec.tokens.light['--background'].toUpperCase(),
			dark: spec.tokens.dark['--background'].toUpperCase()
		}
	};
}

export const PALETTES: readonly PaletteDefinition[] = PALETTE_TOKEN_SPECS.map(toPaletteDefinition);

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
