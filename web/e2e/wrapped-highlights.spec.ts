import AxeBuilder from '@axe-core/playwright';
import { expect, test as base, type Page } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import { E2E_ADMIN_PASSWORD, E2E_ADMIN_USERNAME, startMiruServer, type MiruServer } from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

const WCAG_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];

interface WrappedEnv {
	miru: MiruServer;
	adminCookie: { name: string; value: string };
	aliceUserId: string;
}

const test = base.extend<Record<string, never>, { wrappedEnv: WrappedEnv }>({
	wrappedEnv: [
		async ({}, use) => {
			const mockPlex: MockPlexServer = await startMockPlexServer({ serverName: 'Home Plex' });
			const miru: MiruServer = await startMiruServer({ mockPlex });
			let fixture: TautulliFixture | undefined;

			try {
				await mockPlex.waitForWsClient();
				fixture = createTautulliFixture();
				const rawCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
				await miru.waitForUsers(rawCookie, 2);
				await miru.waitForLibraries(rawCookie, 2);
				await miru.apiImportTautulli(rawCookie, fixture.filePath, false);

				const usersRes = await fetch(`${miru.baseUrl}/api/v1/users`, {
					headers: { Cookie: rawCookie }
				});
				const usersJson = (await usersRes.json()) as {
					users: Array<{ id: string; username: string }>;
				};
				const alice = usersJson.users.find((u) => u.username === 'alice');
				if (!alice) throw new Error('Expected alice media user in E2E fixture');

				const [name, value] = rawCookie.split(/=(.*)/s);
				await use({ miru, adminCookie: { name, value }, aliceUserId: alice.id });
			} finally {
				fixture?.cleanup();
				await miru.stop();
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

test.describe('Personal Wrapped Highlights & Standout Pick (MRU-144)', () => {
	test('propagates ?tz= on Personal Wrapped, omits ?tz= on Server-wide, opens MediaDetailsModal, and passes 390x844 + WCAG 2.2 AA in light and dark themes', async ({
		browser,
		wrappedEnv
	}) => {
		const { miru, adminCookie, aliceUserId } = wrappedEnv;
		const year = new Date().getUTCFullYear();

		// 1. Verify ?tz= propagation on real backend Personal vs Server-wide requests
		const ctx = await browser.newContext({
			timezoneId: 'America/New_York',
			viewport: { width: 1280, height: 800 }
		});
		await ctx.addCookies([{ ...adminCookie, url: miru.baseUrl }]);
		const page = await ctx.newPage();

		const observedWrappedUrls: URL[] = [];
		page.on('request', (req) => {
			if (req.url().includes('/api/v1/stats/wrapped/')) {
				observedWrappedUrls.push(new URL(req.url()));
			}
		});

		// Server-wide Wrapped (unlinked admin) must omit ?tz= and never render Personal highlights
		await page.goto(`${miru.baseUrl}/wrapped`);
		await page.getByRole('heading', { name: /Monthly Activity/ }).waitFor({ state: 'visible' });
		const serverWideReq = observedWrappedUrls.find((u) => !u.searchParams.has('userId'));
		expect(serverWideReq).toBeTruthy();
		expect(serverWideReq?.searchParams.has('tz')).toBe(false);
		await expect(page.getByRole('region', { name: 'Personal highlights' })).toHaveCount(0);

		// Personal Wrapped deep-link (?userId=alice) must include ?tz=America/New_York
		observedWrappedUrls.length = 0;
		await page.goto(`${miru.baseUrl}/wrapped?userId=${encodeURIComponent(aliceUserId)}&year=${year}`);
		await page.getByRole('heading', { name: 'Year in Review' }).waitFor({ state: 'visible' });
		await expect
			.poll(() => observedWrappedUrls.find((u) => u.searchParams.get('userId') === aliceUserId)?.searchParams.get('tz'))
			.toBe('America/New_York');
		await ctx.close();

		// 2. Verify full Personal Highlights + Standout Pick layout, click-to-modal, 0px overflow at 390x844, and WCAG 2.2 AA in both light and dark themes
		for (const colorScheme of ['light', 'dark'] as const) {
			const mobileCtx = await browser.newContext({
				colorScheme,
				reducedMotion: 'reduce',
				timezoneId: 'America/New_York',
				viewport: { width: 390, height: 844 }
			});
			await mobileCtx.addCookies([{ ...adminCookie, url: miru.baseUrl }]);
			const mobilePage = await mobileCtx.newPage();

			await mobilePage.route('**/api/v1/stats/wrapped/*', async (route) => {
				const response = await route.fetch();
				const json = (await response.json()) as Record<string, unknown>;
				await route.fulfill({
					response,
					json: {
						...json,
						totalPlays: Math.max(Number(json.totalPlays ?? 0), 12),
						topMoviesRankingMode: 'longest',
						highlights: {
							standoutPick: {
								ratingKey: '101',
								title: 'Spirited Away',
								year: 2001,
								mediaAvailable: true,
								reasonCode: 'instant_watch',
								watchDurationSec: 7_500,
								arrivalDeltaHours: 3.0,
								pauseDurationSec: 30,
								sessionCount: 1,
								completionPercent: 99
							},
							instantWatch: {
								ratingKey: '101',
								title: 'Spirited Away',
								year: 2001,
								mediaAvailable: true,
								arrivalDeltaSec: 10_800,
								addedAtMs: Date.UTC(year, 10, 10, 12, 0, 0),
								startedAtMs: Date.UTC(year, 10, 10, 15, 0, 0)
							},
							longestUnbroken: {
								ratingKey: '101',
								title: 'Spirited Away',
								year: 2001,
								mediaAvailable: true,
								durationSec: 7_500,
								watchDurationSec: 7_500,
								pauseDurationSec: 0,
								completionPercent: 100
							},
							movieMarathon: {
								movieCount: 3,
								windowStartMs: Date.UTC(year, 10, 14, 12, 0, 0),
								windowEndMs: Date.UTC(year, 10, 15, 10, 0, 0),
								totalWatchDurationSec: 21_600,
								titles: ['Spirited Away', 'Princess Mononoke', 'Howl’s Moving Castle']
							},
							favoriteDecade: {
								decade: 2000,
								label: '2000s',
								movieCount: 9,
								totalDatedMovies: 15,
								oldestYear: 1988,
								newestYear: 2024
							},
							nightOwl: {
								ratingKey: '101',
								title: 'Spirited Away',
								year: 2001,
								mediaAvailable: true,
								stoppedAtMs: Date.UTC(year, 10, 20, 7, 14, 0),
								localTime: '02:14',
								timeZone: 'America/New_York'
							}
						}
					}
				});
			});

			await mobilePage.goto(`${miru.baseUrl}/wrapped?userId=${encodeURIComponent(aliceUserId)}&year=${year}`);
			const highlightsRegion = mobilePage.getByRole('region', { name: 'Personal highlights' });
			await expect(highlightsRegion).toBeVisible();
			await expect(highlightsRegion.getByText('Standout Pick')).toBeVisible();
			await expect(highlightsRegion.getByText('Watched 3h after arrival · single sitting')).toBeVisible();
			await expect(highlightsRegion.getByText('Most Anticipated')).toBeVisible();
			await expect(highlightsRegion.getByText('Longest Unbroken')).toBeVisible();
			await expect(highlightsRegion.getByText('Movie Marathon')).toBeVisible();
			await expect(highlightsRegion.getByText('Favorite Era')).toBeVisible();
			await expect(highlightsRegion.getByText('Night Owl Feature')).toBeVisible();

			// 0px horizontal overflow at 390x844
			const hasOverflow = await mobilePage.evaluate(
				() => document.documentElement.scrollWidth > document.documentElement.clientWidth
			);
			expect(hasOverflow).toBe(false);

			// WCAG 2.2 AA audit
			const violations = await wcagViolations(mobilePage);
			expect(violations).toEqual([]);

			// Clicking Standout Pick opens MediaDetailsModal
			await highlightsRegion.getByRole('button', { name: /Spirited Away \(2001\)/ }).click();
			await expect(mobilePage.getByRole('dialog')).toBeVisible();
			await mobilePage.keyboard.press('Escape');

			await mobileCtx.close();
		}
	});
});
