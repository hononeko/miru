import { untrack } from 'svelte';

export type LazyComponentModule<C> = { default: C };
export type LazyComponentLoader<C> = () => Promise<LazyComponentModule<C>>;

export interface LazyComponentState<C> {
	readonly Component: C | null;
	readonly loading: boolean;
	readonly error: string | null;
	load: () => Promise<C | null>;
	retry: () => Promise<C | null>;
	reset: () => void;
}

export const LAZY_COMPONENT_ERROR_MESSAGE =
	"Couldn't load this view. If Miru was recently updated or your connection dropped, try again or reload the page.";

const resolvedComponents = new WeakMap<object, unknown>();

/** Reloads the current page to pick up updated app assets after a deploy. */
export function reloadPage(): void {
	if (typeof window !== 'undefined') {
		window.location.reload();
	}
}

/**
 * Svelte 5 Rune helper for dynamic `import()` component loaders with in-flight deduplication,
 * cross-mount caching of successfully loaded modules (when `loader` is a module-level function),
 * and error recovery (preventing silent infinite loading states on chunk 404s after upgrades).
 */
export function createLazyComponent<C>(loader: LazyComponentLoader<C>): LazyComponentState<C> {
	const initial = (resolvedComponents.get(loader) as C | undefined) ?? null;

	let Component = $state.raw<C | null>(initial);
	let loading = $state(false);
	let error = $state<string | null>(null);
	let inFlight: Promise<C | null> | null = null;
	let generation = 0;

	function runLoad(): Promise<C | null> {
		if (Component !== null) {
			return Promise.resolve(Component);
		}
		const cached = resolvedComponents.get(loader) as C | undefined;
		if (cached !== undefined) {
			Component = cached;
			loading = false;
			error = null;
			return Promise.resolve(cached);
		}
		if (inFlight !== null) {
			return inFlight;
		}

		loading = true;
		error = null;
		const seq = ++generation;

		let rawPromise: Promise<LazyComponentModule<C>>;
		try {
			rawPromise = loader();
		} catch (err) {
			rawPromise = Promise.reject(err);
		}

		const promise = rawPromise.then(
			(mod) => {
				if (seq !== generation) return null;
				const resolved = mod.default;
				resolvedComponents.set(loader, resolved);
				Component = resolved;
				loading = false;
				error = null;
				inFlight = null;
				return resolved;
			},
			() => {
				if (seq !== generation) return null;
				loading = false;
				error = LAZY_COMPONENT_ERROR_MESSAGE;
				inFlight = null;
				return null;
			}
		);

		inFlight = promise;
		return promise;
	}

	return {
		get Component() {
			return Component;
		},
		get loading() {
			return loading;
		},
		get error() {
			return error;
		},
		load() {
			return untrack(() => {
				if (Component !== null) return Promise.resolve(Component);
				if (inFlight !== null) return inFlight;
				if (error !== null) return Promise.resolve(null);
				return runLoad();
			});
		},
		retry() {
			return untrack(() => {
				if (Component !== null) return Promise.resolve(Component);
				if (inFlight !== null) return inFlight;
				error = null;
				return runLoad();
			});
		},
		reset() {
			generation += 1;
			inFlight = null;
			loading = false;
			error = null;
		}
	};
}

export type LazyRegistryLoaders = Record<string, LazyComponentLoader<unknown>> & {
	load?: never;
};

export type LazyRegistry<L extends LazyRegistryLoaders> = {
	readonly [K in Exclude<keyof L, 'load'>]: L[K] extends LazyComponentLoader<infer C>
		? LazyComponentState<C>
		: never;
} & {
	/** Loads the lazy component registered under [key]. */
	load: <K extends Exclude<keyof L, 'load'>>(
		key: K
	) => Promise<L[K] extends LazyComponentLoader<infer C> ? C | null : null>;
};

/**
 * Builds a typed registry of `createLazyComponent` entries keyed by tab/panel ID so multi-panel
 * routers can trigger `registry.load(activeKey)` without per-panel `$effect` boilerplate.
 */
export function createLazyRegistry<L extends LazyRegistryLoaders>(loaders: L): LazyRegistry<L> {
	const entryMap = new Map<string, LazyComponentState<unknown>>();
	const registry = {} as Record<string, unknown>;
	for (const key of Object.keys(loaders)) {
		if (key === 'load') continue;
		const state = createLazyComponent(loaders[key]);
		entryMap.set(key, state);
		registry[key] = state;
	}
	registry.load = (key: string) => entryMap.get(key)?.load() ?? Promise.resolve(null);
	return registry as LazyRegistry<L>;
}
