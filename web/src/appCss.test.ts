import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { describe, expect, it } from 'vitest';

const appCssPath = resolve(import.meta.dirname, 'app.css');
const appCss = readFileSync(appCssPath, 'utf8');

describe('app.css cascade layer invariants', () => {
	it('keeps the pre-paint collapsed sidebar width lock unlayered so it beats Tailwind @layer utilities .w-60', () => {
		const sidebarRuleIdx = appCss.indexOf(
			":root[data-sidebar-collapsed='true'] [data-testid='app-sidebar']"
		);
		const componentsLayerIdx = appCss.indexOf('@layer components');

		expect(sidebarRuleIdx).toBeGreaterThan(-1);
		expect(componentsLayerIdx).toBeGreaterThan(-1);
		expect(sidebarRuleIdx).toBeLessThan(componentsLayerIdx);
		expect(appCss.slice(sidebarRuleIdx, sidebarRuleIdx + 120)).toContain('width: 68px;');
	});

	it('defines .stream-card-live and .miru-card-hover inside @layer components', () => {
		const componentsLayerIdx = appCss.indexOf('@layer components');
		const liveCardIdx = appCss.indexOf('.stream-card-live {');
		const cardHoverIdx = appCss.indexOf('.miru-card-hover {');

		expect(componentsLayerIdx).toBeGreaterThan(-1);
		expect(liveCardIdx).toBeGreaterThan(componentsLayerIdx);
		expect(cardHoverIdx).toBeGreaterThan(componentsLayerIdx);
	});
});
