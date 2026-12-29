import AxeBuilder from '@axe-core/playwright';
import { expect, test as base, type Page } from '@playwright/test';
import { startMockJellyfinServer, type MockJellyfinServer } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer, type MockPlexSession } from './helpers/mock-plex';
import { E2E_ADMIN_PASSWORD, E2E_ADMIN_USERNAME, startMiruServer, type MiruServer } from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

// PRODUCT.md makes WCAG 2.2 AA a hard requirement, in both themes and at phone width
const WCAG_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];
const PAGES = [
	{ path: '/', ready: (page: Page) => page.getByText('Spirited Away').first().waitFor({ state: 'visible' }) },
	{ path: '/history', ready: (page: Page) => expect(page.getByTestId('playback-log-count')).toContainText('plays') },
	{ path: '/history?tab=analytics', ready: (page: Page) => page.getByRole('heading', { name: 'Activity Overview' }).waitFor({ state: 'visible' }) },
	{ path: '/users', ready: (page: Page) => page.getByText('alice').first().waitFor({ state: 'visible' }) },
	{ path: '/libraries', ready: (page: Page) => page.getByText('Movies').first().waitFor({ state: 'visible' }) },
	{ path: '/libraries/1', ready: (page: Page) => page.getByRole('heading', { name: /Technical Breakdown/ }).waitFor({ state: 'visible' }) },
	{ path: '/requests', ready: (page: Page) => page.getByRole('heading', { name: 'Requests' }).waitFor({ state: 'visible' }) },
	{ path: '/issues', ready: (page: Page) => page.getByRole('heading', { name: 'Issues' }).waitFor({ state: 'visible' }) },
	{ path: '/wrapped', ready: (page: Page) => page.getByRole('heading', { name: /Monthly (Plays|Watch Time|Listening Time|Activity)/ }).waitFor({ state: 'visible' }) },
	{ path: '/profile', ready: (page: Page) => page.getByRole('heading', { name: 'Link your media server profile' }).waitFor({ state: 'visible' }) },
	{ path: '/settings', ready: (page: Page) => page.getByRole('heading', { name: 'Appearance & Motion' }).waitFor({ state: 'visible' }) },
	{ path: '/settings#notifications', ready: (page: Page) => page.getByRole('heading', { name: 'Notification Preferences' }).waitFor({ state: 'visible' }) },
	{ path: '/settings#account', ready: (page: Page) => page.getByRole('heading', { name: 'Identity & Account' }).waitFor({ state: 'visible' }) },
	{ path: '/settings#security', ready: (page: Page) => page.getByRole('heading', { name: 'Security & Session' }).waitFor({ state: 'visible' }) },
	{ path: '/admin', ready: (page: Page) => page.locator('main').getByText('Home Plex').first().waitFor({ state: 'visible' }) },
	{ path: '/admin#api-keys', ready: (page: Page) => page.getByRole('heading', { name: 'API Keys' }).waitFor({ state: 'visible' }) },
	{ path: '/admin#notifications', ready: (page: Page) => page.getByRole('heading', { name: 'Issuance Policy by Event' }).waitFor({ state: 'visible' }) },
	{ path: '/admin?section=import&source=server', ready: (page: Page) => page.getByRole('heading', { name: 'Import from Media Server' }).waitFor({ state: 'visible' }) }
] as const;
const VIEWPORTS = [
	{ name: 'desktop', width: 1280, height: 800 },
	{ name: 'tablet', width: 768, height: 1024 },
	{ name: 'phone', width: 390, height: 844 }
] as const;

interface A11yEnv {
	miru: MiruServer;
	adminCookie: { name: string; value: string };
}

const test = base.extend<Record<string, never>, { a11yEnv: A11yEnv }>({
	a11yEnv: [
		async ({}, use) => {
			const mockPlex: MockPlexServer = await startMockPlexServer({ serverName: 'Home Plex' });
			const mockJellyfin: MockJellyfinServer = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
			const miru: MiruServer = await startMiruServer({ mockPlex, mockJellyfin });
			let fixture: TautulliFixture | undefined;

			try {
				await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);

				fixture = createTautulliFixture();
				const rawCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
				await miru.waitForUsers(rawCookie, 2);
				await miru.waitForLibraries(rawCookie, 2);
				await miru.apiTriggerLibrarySync(rawCookie, true);
				await miru.apiImportTautulli(rawCookie, fixture.filePath, false);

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

				const [name, value] = rawCookie.split(/=(.*)/s);
				await use({ miru, adminCookie: { name, value } });
			} finally {
				fixture?.cleanup();
				await miru.stop();
				await mockJellyfin.stop();
				await mockPlex.stop();
			}
		},
		{ scope: 'worker' }
	]
});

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
	test.describe.configure({ mode: 'parallel' });

	for (const colorScheme of ['light', 'dark'] as const) {
		for (const viewport of VIEWPORTS) {
			test(`${colorScheme} theme, ${viewport.name}`, async ({ browser, a11yEnv }) => {
				test.setTimeout(120_000);
				const { miru, adminCookie } = a11yEnv;
				const context = await browser.newContext({
					colorScheme,
					reducedMotion: 'reduce',
					viewport: { width: viewport.width, height: viewport.height }
				});
				const page = await context.newPage();
				await page.clock.setFixedTime(new Date(`${new Date().getUTCFullYear()}-12-15T12:00:00Z`));
				const found: Record<string, unknown> = {};
				// Check /login before authenticating
				await page.goto(`${miru.baseUrl}/login`);
				await page.getByRole('button', { name: /sign in/i }).first().waitFor({ state: 'visible' });
				const loginViolations = await wcagViolations(page);
				if (loginViolations.length > 0) found['/login'] = loginViolations;

				await context.addCookies([{ ...adminCookie, url: miru.baseUrl }]);

				for (const { path, ready } of PAGES) {
					await page.goto(`${miru.baseUrl}${path}`);
					await page.locator('h1').first().waitFor({ state: 'visible' });
					await ready(page);
					const violations = await wcagViolations(page);
					if (violations.length > 0) found[path] = violations;
				}
				await context.close();

				expect(found).toEqual({});
			});
		}
	}

	test('the skip link is the first thing keyboard focus reaches and moves focus to the content', async ({
		page,
		a11yEnv
	}) => {
		const { miru, adminCookie } = a11yEnv;
		await page.context().addCookies([{ ...adminCookie, url: miru.baseUrl }]);
		await page.goto(`${miru.baseUrl}/`);
		await page.getByRole('heading', { name: 'Live Activity' }).waitFor({ state: 'visible' });
		await page.keyboard.press('Tab');
		const skip = page.getByRole('link', { name: 'Skip to content' });
		await expect(skip).toBeFocused();
		await expect(skip).toBeVisible();
		await page.keyboard.press('Enter');
		await expect(page.locator('main#main-content')).toBeFocused();
	});

	for (const colorScheme of ['light', 'dark'] as const) {
		test(`all alternate preset palettes pass WCAG 2.2 AA in ${colorScheme} mode`, async ({
			browser,
			a11yEnv
		}) => {
			test.setTimeout(120_000);
			const { miru, adminCookie } = a11yEnv;
			const altPalettes = ['monochrome', 'oled-cobalt', 'kintsugi', 'catppuccin', 'nord', 'gruvbox', 'rose-pine'] as const;
			const context = await browser.newContext({
				colorScheme,
				reducedMotion: 'reduce',
				viewport: { width: 1280, height: 800 }
			});
			await context.addCookies([{ ...adminCookie, url: miru.baseUrl }]);
			const page = await context.newPage();
			const found: Record<string, unknown> = {};

			try {
				let activePalette: (typeof altPalettes)[number] = altPalettes[0];
				await page.route('**/api/v1/auth/me/preferences', async (route) => {
					const response = await route.fetch();
					const json = (await response.json()) as Record<string, unknown>;
					await route.fulfill({
						response,
						json: { ...json, theme: colorScheme, palette: activePalette }
					});
				});

				for (const palette of altPalettes) {
					activePalette = palette;
					for (const target of [
						{ path: '/', ready: (p: Page) => p.getByText('Spirited Away').first().waitFor({ state: 'visible' }) },
						{
							path: '/settings',
							ready: (p: Page) => p.getByRole('heading', { name: 'Appearance & Motion' }).waitFor({ state: 'visible' })
						}
					]) {
						await page.goto(`${miru.baseUrl}${target.path}`);
						await target.ready(page);
						await expect(page.locator('html')).toHaveAttribute('data-palette', palette);
						const violations = await wcagViolations(page);
						if (violations.length > 0) found[`${palette}:${target.path}`] = violations;
					}
				}
			} finally {
				await context.close();
			}

			expect(found).toEqual({});
		});
	}
});
