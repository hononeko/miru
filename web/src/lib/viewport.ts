import { MediaQuery } from 'svelte/reactivity';

/** Phone viewport (`< md` / `< 768px`): switches dense charts & breakdown grids to mobile-native layouts. */
export const MOBILE_VIEWPORT_QUERY = '(max-width: 767px)';

/** Tablet viewport (`md` .. `< lg`, `768px–1023px`): navigation starts as a compact rail and expands as an overlay drawer. */
export const TABLET_VIEWPORT_QUERY = '(min-width: 768px) and (max-width: 1023px)';

/** Compact heatmap viewport (`< lg` / `< 1024px`): below desktop, 24 hour columns cannot keep a 24px pitch. */
export const COMPACT_HEATMAP_QUERY = '(max-width: 1023px)';

/** Reactive media-query match (SSR- and happy-dom-safe, defaulting to `false` when unmatched). */
export function useMediaQuery(query: string): MediaQuery {
	return new MediaQuery(query, false);
}
