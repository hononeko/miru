import {
	DEFAULT_PALETTE,
	normalizePaletteId,
	PALETTE_BY_ID,
	type PaletteId
} from '$lib/theme/palettes';

export type ThemeMode = 'system' | 'dark' | 'light';
export type ResolvedTheme = 'dark' | 'light';

const STORAGE_KEY = 'miru-theme';
const PALETTE_STORAGE_KEY = 'miru-palette';
const DARK_MEDIA_QUERY = '(prefers-color-scheme: dark)';

function hasDom(): boolean {
	return typeof window !== 'undefined' && typeof document !== 'undefined';
}

function detectSystemTheme(): ResolvedTheme {
	if (!hasDom() || typeof window.matchMedia !== 'function') return 'dark';
	try {
		return window.matchMedia(DARK_MEDIA_QUERY).matches ? 'dark' : 'light';
	} catch {
		return 'dark';
	}
}

function getStorage(): Storage | null {
	if (!hasDom()) return null;
	const ls = window.localStorage;
	if (!ls || typeof ls.getItem !== 'function' || typeof ls.setItem !== 'function') return null;
	return ls;
}

function detectInitialTheme(): ThemeMode {
	const storage = getStorage();
	if (!storage) return 'system';
	try {
		const stored = storage.getItem(STORAGE_KEY);
		if (stored === 'dark' || stored === 'light' || stored === 'system') {
			return stored;
		}
	} catch {
		// Ignore storage access errors in restricted webviews
	}
	return 'system';
}

function detectInitialPalette(): PaletteId {
	const storage = getStorage();
	if (!storage) return DEFAULT_PALETTE;
	try {
		return normalizePaletteId(storage.getItem(PALETTE_STORAGE_KEY));
	} catch {
		// Ignore storage access errors in restricted webviews
	}
	return DEFAULT_PALETTE;
}

function resolveTheme(mode: ThemeMode, systemTheme: ResolvedTheme): ResolvedTheme {
	return mode === 'system' ? systemTheme : mode;
}

function applyThemeToDom(mode: ThemeMode, systemTheme: ResolvedTheme, palette: PaletteId) {
	if (!hasDom()) return;
	const resolved = resolveTheme(mode, systemTheme);
	document.documentElement.classList.toggle('dark', resolved === 'dark');

	if (palette === DEFAULT_PALETTE) {
		delete document.documentElement.dataset.palette;
	} else {
		document.documentElement.dataset.palette = palette;
	}

	const colorSchemeMeta = document.querySelector('meta[name="color-scheme"]');
	if (colorSchemeMeta) {
		colorSchemeMeta.setAttribute('content', mode === 'system' ? 'light dark' : mode);
	}

	const themeColorMeta = document.querySelector('meta[name="theme-color"]');
	if (themeColorMeta) {
		const paletteDef = PALETTE_BY_ID[palette] ?? PALETTE_BY_ID[DEFAULT_PALETTE];
		themeColorMeta.setAttribute('content', paletteDef.themeColor[resolved]);
	}
}

export class ThemeStore {
	mode = $state<ThemeMode>(detectInitialTheme());
	systemTheme = $state<ResolvedTheme>(detectSystemTheme());
	palette = $state<PaletteId>(detectInitialPalette());
	resolved = $derived<ResolvedTheme>(resolveTheme(this.mode, this.systemTheme));

	private mediaQuery: MediaQueryList | null = null;
	private mediaListener: ((e: MediaQueryListEvent) => void) | null = null;
	private storageListener: ((e: StorageEvent) => void) | null = null;

	constructor() {
		applyThemeToDom(this.mode, this.systemTheme, this.palette);
		this.attachListeners();
	}

	private attachListeners() {
		if (!hasDom()) return;

		if (typeof window.matchMedia === 'function') {
			try {
				const mql = window.matchMedia(DARK_MEDIA_QUERY);
				this.mediaQuery = mql;
				this.mediaListener = (e: MediaQueryListEvent) => {
					this.systemTheme = e.matches ? 'dark' : 'light';
					if (this.mode === 'system') {
						applyThemeToDom(this.mode, this.systemTheme, this.palette);
					}
				};
				if (typeof mql.addEventListener === 'function') {
					mql.addEventListener('change', this.mediaListener);
				}
			} catch {
				// Ignore matchMedia errors in non-standard environments
			}
		}

		this.storageListener = (e: StorageEvent) => {
			if (e.key === STORAGE_KEY) {
				const next: ThemeMode =
					e.newValue === 'dark' || e.newValue === 'light' || e.newValue === 'system'
						? e.newValue
						: 'system';
				this.mode = next;
				applyThemeToDom(this.mode, this.systemTheme, this.palette);
			} else if (e.key === PALETTE_STORAGE_KEY) {
				this.palette = normalizePaletteId(e.newValue);
				applyThemeToDom(this.mode, this.systemTheme, this.palette);
			}
		};
		window.addEventListener('storage', this.storageListener);
	}

	set(mode: ThemeMode) {
		this.mode = mode;
		applyThemeToDom(this.mode, this.systemTheme, this.palette);
		const storage = getStorage();
		if (storage) {
			try {
				if (mode === 'system') {
					storage.removeItem(STORAGE_KEY);
				} else {
					storage.setItem(STORAGE_KEY, mode);
				}
			} catch {
				// Ignore storage access errors in restricted webviews
			}
		}
	}

	setPalette(next: string) {
		const normalized = normalizePaletteId(next);
		this.palette = normalized;
		applyThemeToDom(this.mode, this.systemTheme, this.palette);
		const storage = getStorage();
		if (storage) {
			try {
				if (normalized === DEFAULT_PALETTE) {
					storage.removeItem(PALETTE_STORAGE_KEY);
				} else {
					storage.setItem(PALETTE_STORAGE_KEY, normalized);
				}
			} catch {
				// Ignore storage access errors in restricted webviews
			}
		}
	}

	toggle() {
		this.set(this.resolved === 'dark' ? 'light' : 'dark');
	}

	destroy() {
		if (this.mediaQuery && this.mediaListener && typeof this.mediaQuery.removeEventListener === 'function') {
			this.mediaQuery.removeEventListener('change', this.mediaListener);
		}
		if (hasDom() && this.storageListener) {
			window.removeEventListener('storage', this.storageListener);
		}
		this.mediaQuery = null;
		this.mediaListener = null;
		this.storageListener = null;
	}
}

export const themeStore = new ThemeStore();
