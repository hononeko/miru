import { MediaQuery } from 'svelte/reactivity';

/** Phone viewport (`< md` / `< 768px`): switches dense charts & breakdown grids to mobile-native layouts. */
export const MOBILE_VIEWPORT_QUERY = '(max-width: 767px)';

/** Compact heatmap viewport (`< lg` / `< 1024px`): below desktop, 24 hour columns cannot keep a 24px pitch. */
export const COMPACT_HEATMAP_QUERY = '(max-width: 1023px)';

/** Reactive media-query match (SSR- and happy-dom-safe, defaulting to `false` when unmatched). */
export function useMediaQuery(query: string): MediaQuery {
	return new MediaQuery(query, false);
}
