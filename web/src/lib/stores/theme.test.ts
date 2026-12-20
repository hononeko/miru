import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ThemeStore } from './theme.svelte';

function createMatchMediaMock(initialDark: boolean) {
	let matches = initialDark;
	const listeners = new Set<(e: MediaQueryListEvent) => void>();

	const mql = {
		get matches() {
			return matches;
		},
		media: '(prefers-color-scheme: dark)',
		onchange: null,
		addEventListener: vi.fn((event: string, cb: (e: MediaQueryListEvent) => void) => {
			if (event === 'change') listeners.add(cb);
		}),
		removeEventListener: vi.fn((event: string, cb: (e: MediaQueryListEvent) => void) => {
			if (event === 'change') listeners.delete(cb);
		}),
		addListener: vi.fn(),
		removeListener: vi.fn(),
		dispatchEvent: vi.fn()
	};

	const matchMediaFn = vi.fn().mockImplementation(() => mql);
	return {
		matchMediaFn,
		mql,
		triggerChange(nextDark: boolean) {
			matches = nextDark;
			const event = { matches: nextDark, media: '(prefers-color-scheme: dark)' } as MediaQueryListEvent;
			for (const cb of listeners) {
				cb(event);
			}
		}
	};
}

function createStorageMock(): Storage {
	const map = new Map<string, string>();
	return {
		get length() {
			return map.size;
		},
		clear: () => map.clear(),
		getItem: (key: string) => map.get(key) ?? null,
		key: (index: number) => Array.from(map.keys())[index] ?? null,
		removeItem: (key: string) => {
			map.delete(key);
		},
		setItem: (key: string, value: string) => {
			map.set(key, String(value));
		}
	};
}

describe('ThemeStore', () => {
	let store: ThemeStore | null = null;
	let storage: Storage;

	beforeEach(() => {
		storage = createStorageMock();
		vi.stubGlobal('localStorage', storage);
		Object.defineProperty(window, 'localStorage', { value: storage, configurable: true });
		document.documentElement.classList.remove('dark');
		delete document.documentElement.dataset.palette;
		document.head.innerHTML =
			'<meta name="color-scheme" content="light dark"><meta name="theme-color" content="#030705">';
	});

	afterEach(() => {
		store?.destroy();
		store = null;
		delete document.documentElement.dataset.palette;
		document.documentElement.classList.remove('dark');
		vi.restoreAllMocks();
	});

	it('defaults to system mode and tracks matchMedia changes when in system mode', () => {
		const mm = createMatchMediaMock(false);
		vi.stubGlobal('matchMedia', mm.matchMediaFn);
		Object.defineProperty(window, 'matchMedia', { value: mm.matchMediaFn, configurable: true });

		store = new ThemeStore();
		expect(store.mode).toBe('system');
		expect(store.systemTheme).toBe('light');
		expect(store.resolved).toBe('light');
		expect(document.documentElement.classList.contains('dark')).toBe(false);
		expect(document.querySelector('meta[name="color-scheme"]')?.getAttribute('content')).toBe('light dark');

		// System switches to dark -> follows system
		mm.triggerChange(true);
		expect(store.systemTheme).toBe('dark');
		expect(store.resolved).toBe('dark');
		expect(document.documentElement.classList.contains('dark')).toBe(true);
		expect(document.querySelector('meta[name="theme-color"]')?.getAttribute('content')).toBe('#030705');

		// Pinning light ignores subsequent system changes
		store.set('light');
		expect(localStorage.getItem('miru-theme')).toBe('light');
		expect(document.documentElement.classList.contains('dark')).toBe(false);
		expect(document.querySelector('meta[name="color-scheme"]')?.getAttribute('content')).toBe('light');

		mm.triggerChange(false);
		mm.triggerChange(true);
		expect(store.mode).toBe('light');
		expect(store.resolved).toBe('light');
		expect(document.documentElement.classList.contains('dark')).toBe(false);

		// Returning to system removes localStorage override and applies current system theme
		store.set('system');
		expect(localStorage.getItem('miru-theme')).toBeNull();
		expect(store.resolved).toBe('dark');
		expect(document.documentElement.classList.contains('dark')).toBe(true);
	});

	it('hydrates stored theme from localStorage and supports toggle()', () => {
		const mm = createMatchMediaMock(false);
		Object.defineProperty(window, 'matchMedia', { value: mm.matchMediaFn, configurable: true });
		localStorage.setItem('miru-theme', 'dark');

		store = new ThemeStore();
		expect(store.mode).toBe('dark');
		expect(store.resolved).toBe('dark');
		expect(document.documentElement.classList.contains('dark')).toBe(true);

		store.toggle();
		expect(store.mode).toBe('light');
		expect(document.documentElement.classList.contains('dark')).toBe(false);

		store.toggle();
		expect(store.mode).toBe('dark');
		expect(document.documentElement.classList.contains('dark')).toBe(true);
	});

	it('hydrates stored palette, toggles data-palette, and updates meta[name="theme-color"] across modes', () => {
		localStorage.setItem('miru-theme', 'dark');
		localStorage.setItem('miru-palette', 'oled-cobalt');

		store = new ThemeStore();
		expect(store.palette).toBe('oled-cobalt');
		expect(document.documentElement.dataset.palette).toBe('oled-cobalt');
		expect(document.querySelector('meta[name="theme-color"]')?.getAttribute('content')).toBe('#000000');

		store.set('light');
		expect(document.documentElement.classList.contains('dark')).toBe(false);
		expect(document.querySelector('meta[name="theme-color"]')?.getAttribute('content')).toBe('#F4F6FB');

		// Selecting default hononeko removes data-palette and miru-palette storage key
		store.setPalette('hononeko');
		expect(store.palette).toBe('hononeko');
		expect(document.documentElement.dataset.palette).toBeUndefined();
		expect(localStorage.getItem('miru-palette')).toBeNull();
		expect(document.querySelector('meta[name="theme-color"]')?.getAttribute('content')).toBe('#F5F7F5');

		// Unknown palette normalizes to hononeko
		store.setPalette('not-a-palette');
		expect(store.palette).toBe('hononeko');
		expect(document.documentElement.dataset.palette).toBeUndefined();
	});

	it('syncs cross-tab storage events for both miru-theme and miru-palette', () => {
		store = new ThemeStore();
		store.set('dark');

		window.dispatchEvent(new StorageEvent('storage', { key: 'miru-palette', newValue: 'catppuccin' }));
		expect(store.palette).toBe('catppuccin');
		expect(document.documentElement.dataset.palette).toBe('catppuccin');
		expect(document.querySelector('meta[name="theme-color"]')?.getAttribute('content')).toBe('#0C0C14');

		window.dispatchEvent(new StorageEvent('storage', { key: 'miru-theme', newValue: 'light' }));
		expect(store.mode).toBe('light');
		expect(document.querySelector('meta[name="theme-color"]')?.getAttribute('content')).toBe('#EFF1F5');

		window.dispatchEvent(new StorageEvent('storage', { key: 'miru-palette', newValue: null }));
		expect(store.palette).toBe('hononeko');
		expect(document.documentElement.dataset.palette).toBeUndefined();
	});
});
