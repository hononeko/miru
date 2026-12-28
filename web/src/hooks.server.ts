import type { Handle } from '@sveltejs/kit/hooks';

// Preload critical primary Latin UI fonts (body + headings) with SvelteKit's hashed asset URLs.
const PRELOADED_FONT_RE = /(?:inter|montserrat)-latin-wght-normal(?:\.[^.]+)?\.woff2$/;

export const handle: Handle = ({ event, resolve }) =>
	resolve(event, {
		preload: (input) => {
			if (input.type === 'font') {
				return PRELOADED_FONT_RE.test(input.filename ?? input.path);
			}
			return input.type === 'js' || input.type === 'css';
		}
	});
