import AxeBuilder from '@axe-core/playwright';
import { expect, test, type Page } from '@playwright/test';
import { startMockJellyfinServer, type MockJellyfinServer } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer, type MockPlexSession } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

// PRODUCT.md makes WCAG 2.2 AA a hard requirement, in both themes and at phone width
const WCAG_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];
const PAGES = ['/', '/history', '/users', '/libraries', '/admin'] as const;
const VIEWPORTS = [
	{ name: 'desktop', width: 1280, height: 800 },
	{ name: 'tablet', width: 768, height: 1024 },
	{ name: 'phone', width: 390, height: 844 }
] as const;

async function wcagViolations(page: Page) {
	const results = await new AxeBuilder({ page }).withTags(WCAG_TAGS).analyze();
	return results.violations.map((v) => ({
		rule: v.id,
		impact: v.impact,
		help: v.help,
		targets: v.nodes.slice(0, 5).map((n) => `${n.target.join(' ')} ${n.html.slice(0, 160)}`),
		count: v.nodes.length
	}));
}

test.describe('Accessibility: no WCAG 2.2 AA violations', () => {
	let mockPlex: MockPlexServer;
	let mockJellyfin: MockJellyfinServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Home Plex' });
		mockJellyfin = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
		miru = await startMiruServer({ mockPlex, mockJellyfin });
		await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);

		fixture = createTautulliFixture();
		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 2);
		await miru.apiImportTautulli(adminCookie, fixture.filePath, false);

		const session: MockPlexSession = {
			sessionKey: 'a11y-sess-1',
			sessionId: 'a11y-id-1',
			ratingKey: '101',
			type: 'movie',
			title: 'Spirited Away',
			year: 2001,
			durationMs: 7_500_000,
			viewOffsetMs: 1_200_000,
			state: 'playing',
			user: { id: '1001', title: 'alice' },
			player: {
				machineIdentifier: 'a11y-player',
				product: 'Plex for Apple TV',
				platform: 'tvOS',
				device: 'Apple TV',
				title: 'Living Room',
				address: '192.168.1.42',
				local: true
			},
			bandwidthKbps: 12_000,
			location: 'lan',
			decision: 'transcode',
			hwTranscode: true,
			videoResolution: '4k',
			videoCodec: 'hevc',
			audioCodec: 'eac3'
		};
		mockPlex.setActiveSessions([session]);
		mockPlex.pushPlayingNotification(session.sessionKey, session.ratingKey, 'playing', session.viewOffsetMs);
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockJellyfin?.stop();
		await mockPlex?.stop();
	});

	for (const colorScheme of ['light', 'dark'] as const) {
		for (const viewport of VIEWPORTS) {
			test(`${colorScheme} theme, ${viewport.name}`, async ({ browser }) => {
				test.setTimeout(120_000);
				const context = await browser.newContext({
					colorScheme,
					reducedMotion: 'reduce',
					viewport: { width: viewport.width, height: viewport.height }
				});
				const page = await context.newPage();
				const found: Record<string, unknown> = {};
				// Check /login before authenticating
				await page.goto(`${miru.baseUrl}/login`);
				await page.getByRole('button', { name: /sign in/i }).first().waitFor({ state: 'visible' });
				const loginViolations = await wcagViolations(page);
				if (loginViolations.length > 0) found['/login'] = loginViolations;

				await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);

				for (const path of PAGES) {
					await page.goto(`${miru.baseUrl}${path}`);
					await page.locator('h1').first().waitFor({ state: 'visible' });
					await page.waitForLoadState('networkidle');
					const violations = await wcagViolations(page);
					if (violations.length > 0) found[path] = violations;
				}
				await context.close();

				expect(found).toEqual({});
			});
		}
	}

	test('the skip link is the first thing keyboard focus reaches and moves focus to the content', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await page.keyboard.press('Tab');
		const skip = page.getByRole('link', { name: 'Skip to content' });
		await expect(skip).toBeFocused();
		await expect(skip).toBeVisible();
		await page.keyboard.press('Enter');
		await expect(page.locator('main#main-content')).toBeFocused();
	});
});
