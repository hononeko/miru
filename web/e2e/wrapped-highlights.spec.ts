import AxeBuilder from '@axe-core/playwright';
import { expect, test as base, type Page } from '@playwright/test';
import { startMockJellyfinServer, type MockJellyfinServer } from './helpers/mock-jellyfin';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import { E2E_ADMIN_PASSWORD, E2E_ADMIN_USERNAME, startMiruServer, type MiruServer } from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

const WCAG_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];

interface WrappedEnv {
	miru: MiruServer;
	adminCookie: { name: string; value: string };
	viewerCookie: { name: string; value: string };
	aliceUserId: string;
	plexServerId: string;
}

const test = base.extend<Record<string, never>, { wrappedEnv: WrappedEnv }>({
	wrappedEnv: [
		async ({}, use) => {
			const mockPlex: MockPlexServer = await startMockPlexServer({ serverName: 'Home Plex' });
			const mockJellyfin: MockJellyfinServer = await startMockJellyfinServer({ serverName: 'Studio Jellyfin' });
			const miru: MiruServer = await startMiruServer({ mockPlex, mockJellyfin });
			let fixture: TautulliFixture | undefined;

			try {
				await Promise.all([mockPlex.waitForWsClient(), mockJellyfin.waitForWsClient()]);
				fixture = createTautulliFixture();
				const rawCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
				await miru.waitForUsers(rawCookie, 4);
				await miru.apiTriggerLibrarySync(rawCookie, true);
				await miru.waitForLibraries(rawCookie, 4);
				await miru.apiImportTautulli(rawCookie, fixture.filePath, false);

				const usersRes = await fetch(`${miru.baseUrl}/api/v1/users?merged=false`, {
					headers: { Cookie: rawCookie }
				});
				const usersJson = (await usersRes.json()) as {
					users: Array<{ id: string; username: string; serverType?: string }>;
				};
				const aliceUsers = usersJson.users.filter((u) => u.username === 'alice');
				const plexAlice = aliceUsers.find((u) => u.serverType?.toLowerCase() === 'plex') ?? aliceUsers[0];
				if (!plexAlice || aliceUsers.length < 2) {
					throw new Error(`Expected alice media users on both servers, got ${aliceUsers.length}`);
				}

				await miru.apiCreateAccount(rawCookie, {
					username: 'alice_highlights_e2e',
					password: 'ViewerPassword123!',
					role: 'USER',
					linkedMediaUserIds: aliceUsers.map((u) => u.id)
				});
				const rawViewerCookie = await miru.apiLogin('alice_highlights_e2e', 'ViewerPassword123!');
				const [viewerName, viewerValue] = rawViewerCookie.split(/=(.*)/s);

				const serversRes = await fetch(`${miru.baseUrl}/api/v1/servers`, {
					headers: { Cookie: rawCookie }
				});
				const serversJson = (await serversRes.json()) as {
					servers: Array<{ id: string; type?: string; name?: string }>;
				};
				const plexServer = serversJson.servers.find(
					(s) => s.type?.toLowerCase() === 'plex' || s.name === 'Home Plex'
				);
				if (!plexServer) throw new Error('Expected Plex server in E2E fixture');

				const [name, value] = rawCookie.split(/=(.*)/s);
				await use({
					miru,
					adminCookie: { name, value },
					viewerCookie: { name: viewerName, value: viewerValue },
					aliceUserId: plexAlice.id,
					plexServerId: plexServer.id
				});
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

test.describe('Personal Wrapped Highlights & Patterns Deck (MRU-149)', () => {
	test('aggregates /wrapped across all servers, renders themed Highlights & Patterns deck + Standout Pick, opens MediaDetailsModal, and passes 390x844 + WCAG 2.2 AA in light and dark themes', async ({
		browser,
		wrappedEnv
	}) => {
		const { miru, adminCookie, aliceUserId } = wrappedEnv;
		const year = 2026;

		// 1. Verify all-servers aggregation (no server filter bar, no serverId param) and ?tz= propagation on Personal vs Server-wide requests
		const ctx = await browser.newContext({
			timezoneId: 'America/New_York',
			viewport: { width: 1280, height: 800 }
		});
		await ctx.addCookies([{ ...adminCookie, url: miru.baseUrl }]);
		const page = await ctx.newPage();
		await page.clock.setFixedTime(new Date('2026-12-15T12:00:00Z'));

		const observedWrappedUrls: URL[] = [];
		page.on('request', (req) => {
			if (req.url().includes('/api/v1/stats/wrapped/')) {
				observedWrappedUrls.push(new URL(req.url()));
			}
		});

		// Server-wide Wrapped (unlinked admin) must include ?tz=America/New_York for year boundaries, omit ?serverId=, and never render Highlights & Patterns
		await page.goto(`${miru.baseUrl}/wrapped`);
		await page.getByRole('heading', { name: /Monthly (Plays|Watch Time|Listening Time|Activity)/ }).waitFor({ state: 'visible' });
		const serverWideReq = observedWrappedUrls.find((u) => !u.searchParams.has('userId'));
		expect(serverWideReq).toBeTruthy();
		expect(serverWideReq?.searchParams.get('tz')).toBe('America/New_York');
		expect(serverWideReq?.searchParams.has('serverId')).toBe(false);
		await expect(page.getByRole('button', { name: /All Servers/ })).toHaveCount(0);
		await expect(page.getByRole('region', { name: 'Highlights & Patterns' })).toHaveCount(0);

		// Personal Wrapped deep-link (?userId=alice) must include ?tz=America/New_York and omit ?serverId=
		observedWrappedUrls.length = 0;
		await page.goto(`${miru.baseUrl}/wrapped?userId=${encodeURIComponent(aliceUserId)}&year=${year}`);
		await page.getByRole('heading', { name: 'Year in Review' }).waitFor({ state: 'visible' });
		await expect
			.poll(() => observedWrappedUrls.find((u) => u.searchParams.get('userId') === aliceUserId)?.searchParams.get('tz'))
			.toBe('America/New_York');
		expect(
			observedWrappedUrls.find((u) => u.searchParams.get('userId') === aliceUserId)?.searchParams.has('serverId')
		).toBe(false);
		await ctx.close();

		// 2. Verify full Highlights & Patterns deck + Standout Pick layout, seasonal themes, click-to-modal, 0px overflow at 390x844, and WCAG 2.2 AA in both light and dark themes
		for (const colorScheme of ['light', 'dark'] as const) {
			const mobileCtx = await browser.newContext({
				colorScheme,
				reducedMotion: 'reduce',
				timezoneId: 'America/New_York',
				viewport: { width: 390, height: 844 }
			});
			await mobileCtx.addCookies([{ ...adminCookie, url: miru.baseUrl }]);
			const mobilePage = await mobileCtx.newPage();
			await mobilePage.clock.setFixedTime(new Date('2026-12-15T12:00:00Z'));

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
							}
						},
						patterns: [
							{
								id: 'seasonal:holiday_cozy_week',
								kind: 'holiday_cozy_week',
								family: 'seasonal',
								theme: 'festive',
								surpriseScore: 0.94,
								headline: 'Holiday Cozy Week',
								subtitle: 'You logged 18 hours between Dec 23 and Jan 1',
								metricLabel: '18 hrs',
								mediaRef: null
							},
							{
								id: 'seasonal:halloween_week_binge',
								kind: 'halloween_week_binge',
								family: 'seasonal',
								theme: 'halloween',
								surpriseScore: 0.89,
								headline: 'Halloween Week Binge',
								subtitle: 'Watched 4 late-October favorites back to back',
								metricLabel: '4 films',
								mediaRef: {
									serverId: '',
									ratingKey: '101',
									mediaType: 'movie',
									title: 'Spirited Away',
									year: 2001,
									mediaAvailable: true
								}
							},
							{
								id: 'seasonal:valentines_feature',
								kind: 'valentines_day',
								family: 'seasonal',
								theme: 'valentines',
								surpriseScore: 0.85,
								headline: 'Valentine’s Double Feature',
								subtitle: 'Watched Spirited Away on Valentine’s Day',
								metricLabel: 'Feb 14',
								mediaRef: null
							},
							{
								id: 'seasonal:winter_peak',
								kind: 'peak_season',
								family: 'seasonal',
								theme: 'winter',
								surpriseScore: 0.8,
								headline: 'Winter Peak',
								subtitle: '48% of your watch time landed in Winter',
								metricLabel: '48% in Winter',
								mediaRef: null
							},
							{
								id: 'multi_year:new_release_explorer',
								kind: 'new_release_explorer',
								family: 'multi_year',
								theme: null,
								surpriseScore: 0.74,
								headline: 'New Release Explorer',
								subtitle: '9 of 12 completed movies were first-time watches',
								metricLabel: '75% first-time',
								mediaRef: null
							}
						]
					}
				});
			});

			await mobilePage.goto(`${miru.baseUrl}/wrapped?userId=${encodeURIComponent(aliceUserId)}&year=${year}`);
			await expect(mobilePage.getByTestId('mobile-header-wrapped-link')).toHaveCount(0);
			const deckRegion = mobilePage.getByRole('region', { name: 'Highlights & Patterns' });
			await expect(deckRegion).toBeVisible();
			await expect(deckRegion.getByRole('heading', { name: 'Highlights & Patterns' })).toBeVisible();
			await expect(deckRegion.getByText('Standout Pick')).toBeVisible();
			await expect(deckRegion.getByText('Watched 3h after arrival · single sitting')).toBeVisible();
			await expect(deckRegion.getByText('Holiday Cozy Week')).toBeVisible();
			await expect(deckRegion.getByText('Halloween Week Binge')).toBeVisible();
			await expect(deckRegion.getByText('Valentine’s Double Feature')).toBeVisible();
			await expect(deckRegion.getByText('Winter Peak')).toBeVisible();
			await expect(deckRegion.getByText('New Release Explorer')).toBeVisible();

			// 0px horizontal overflow at 390x844
			const hasOverflow = await mobilePage.evaluate(
				() => document.documentElement.scrollWidth > document.documentElement.clientWidth
			);
			expect(hasOverflow).toBe(false);

			// WCAG 2.2 AA audit across all themed cards in light & dark modes
			const violations = await wcagViolations(mobilePage);
			expect(violations).toEqual([]);

			// Clicking a mediaRef pattern card opens MediaDetailsModal
			await deckRegion.getByRole('button', { name: /Halloween Week Binge/ }).click();
			await expect(mobilePage.getByRole('dialog')).toBeVisible();
			await mobilePage.keyboard.press('Escape');

			await mobileCtx.close();
		}
	});

	test('renders calendar-gated Timely Personal Highlights on /profile with 0px overflow and WCAG 2.2 AA in light and dark themes', async ({
		browser,
		wrappedEnv
	}) => {
		const { miru, viewerCookie } = wrappedEnv;

		for (const colorScheme of ['light', 'dark'] as const) {
			const mobileCtx = await browser.newContext({
				colorScheme,
				reducedMotion: 'reduce',
				timezoneId: 'America/New_York',
				viewport: { width: 390, height: 844 }
			});
			await mobileCtx.addCookies([{ ...viewerCookie, url: miru.baseUrl }]);
			const mobilePage = await mobileCtx.newPage();

			await mobilePage.route('**/api/v1/stats/highlights/current*', async (route) => {
				const response = await route.fetch();
				expect(response.status()).toBe(200);
				await route.fulfill({
					response,
					json: {
						window: 'halloween',
						title: 'Spooky Season',
						theme: 'halloween',
						isYearInReviewSeason: false,
						yearInReviewYear: 2025,
						computedAtMs: Date.now(),
						patterns: [
							{
								id: 'seasonal:halloween_week_binge',
								kind: 'halloween_week_binge',
								family: 'seasonal',
								theme: 'halloween',
								surpriseScore: 0.91,
								headline: 'October Thriller Streak',
								subtitle: 'Watched 4 late-October favorites back to back',
								metricLabel: '4 films',
								mediaRef: {
									serverId: '',
									ratingKey: '101',
									mediaType: 'movie',
									title: 'Spirited Away',
									year: 2001,
									mediaAvailable: true
								}
							},
							{
								id: 'habits:night_owl',
								kind: 'night_owl',
								family: 'habits',
								theme: null,
								surpriseScore: 0.78,
								headline: 'Night Owl Sessions',
								subtitle: 'Most recent sessions wrapped up after midnight',
								metricLabel: '1:10 AM avg',
								mediaRef: null
							}
						]
					}
				});
			});

			await mobilePage.goto(`${miru.baseUrl}/profile`);
			const highlightsRegion = mobilePage.getByRole('region', { name: 'Spooky Season' });
			await expect(highlightsRegion).toBeVisible();
			await expect(highlightsRegion.getByText('October Thriller Streak')).toBeVisible();
			await expect(highlightsRegion.getByText('Night Owl Sessions')).toBeVisible();
			await expect(highlightsRegion.getByRole('link', { name: /Year in Review/ })).toHaveCount(0);

			const hasOverflow = await mobilePage.evaluate(
				() => document.documentElement.scrollWidth > document.documentElement.clientWidth
			);
			expect(hasOverflow).toBe(false);

			const violations = await wcagViolations(mobilePage);
			expect(violations).toEqual([]);

			await highlightsRegion.getByRole('button', { name: /October Thriller Streak/ }).click();
			await expect(mobilePage.getByRole('dialog')).toBeVisible();
			await mobilePage.keyboard.press('Escape');

			await mobileCtx.close();
		}
	});

	test('renders Option 1 Dashboard Personal Highlights peek below Recently Watched, hides on single-server filter, persists per-window dismiss across reload, opens MediaDetailsModal, and passes 390x844 + WCAG 2.2 AA in light and dark themes', async ({
		browser,
		wrappedEnv
	}) => {
		const { miru, viewerCookie, plexServerId } = wrappedEnv;

		for (const colorScheme of ['light', 'dark'] as const) {
			const ctx = await browser.newContext({
				colorScheme,
				reducedMotion: 'reduce',
				timezoneId: 'America/New_York',
				viewport: { width: 390, height: 844 }
			});
			await ctx.addCookies([{ ...viewerCookie, url: miru.baseUrl }]);
			const page = await ctx.newPage();

			let activeWindowKey = '2026-10:halloween';
			await page.route('**/api/v1/stats/highlights/current*', async (route) => {
				const response = await route.fetch();
				expect(response.status()).toBe(200);
				await route.fulfill({
					response,
					json: {
						window: 'halloween',
						windowKey: activeWindowKey,
						title: 'Spooky Season',
						theme: 'halloween',
						isYearInReviewSeason: false,
						yearInReviewYear: 2025,
						computedAtMs: Date.now(),
						patterns: [
							{
								id: 'seasonal:halloween_ritual',
								kind: 'timely_halloween_ritual',
								family: 'seasonal',
								theme: 'halloween',
								eyebrow: 'October Ritual',
								surpriseScore: 0.92,
								headline: 'October Thriller Streak',
								subtitle: 'Watched 4 late-October favorites back to back',
								metricLabel: '4 films',
								mediaRef: {
									serverId: plexServerId,
									ratingKey: '101',
									mediaType: 'movie',
									title: 'Spirited Away',
									year: 2001,
									thumbUrl: '/api/v1/media/101/thumb',
									thumbPath: '/library/metadata/101/thumb/1',
									mediaAvailable: true
								}
							},
							{
								id: 'habits:all_time_milestone',
								kind: 'all_time_milestone',
								family: 'habits',
								theme: null,
								eyebrow: 'Milestone',
								surpriseScore: 0.85,
								headline: '500 Plays Reached',
								subtitle: 'Crossed 500 completed plays across your servers',
								metricLabel: '500 plays',
								mediaRef: null
							}
						]
					}
				});
			});

			await page.goto(`${miru.baseUrl}/`);
			const recentHeading = page.getByRole('heading', { name: 'Recently Watched' });
			const peek = page.getByTestId('personal-highlights-peek');
			await expect(recentHeading).toBeVisible();
			await expect(peek).toBeVisible();

			// Dashboard peek renders below Recently Watched
			const recentBox = await recentHeading.boundingBox();
			const peekBox = await peek.boundingBox();
			expect(recentBox).toBeTruthy();
			expect(peekBox).toBeTruthy();
			expect(peekBox!.y).toBeGreaterThan(recentBox!.y);

			// Eyebrows, mini-poster, and per-kind icon render cleanly
			await expect(peek.getByText('October Ritual')).toBeVisible();
			await expect(peek.getByText('Milestone')).toBeVisible();
			await expect(
				peek.locator(`img[src="/api/v1/media/101/thumb?serverId=${encodeURIComponent(plexServerId)}&w=160"]`)
			).toBeVisible();
			await expect(peek.locator('[data-pattern-icon="trophy"]')).toBeVisible();

			// 0px horizontal overflow at 390x844
			const hasOverflow = await page.evaluate(
				() => document.documentElement.scrollWidth > document.documentElement.clientWidth
			);
			expect(hasOverflow).toBe(false);

			// WCAG 2.2 AA audit in light & dark themes
			const violations = await wcagViolations(page);
			expect(violations).toEqual([]);

			// Clicking mediaRef card opens MediaDetailsModal
			await peek.getByRole('button', { name: /October Thriller Streak/ }).click();
			await expect(page.getByRole('dialog')).toBeVisible();
			await page.keyboard.press('Escape');
			await expect(page.getByRole('dialog')).toBeHidden();

			// Single-server filter hides Dashboard peek cleanly (mobile ServerFilterBar opens a listbox)
			const serverFilterGroup = page.getByRole('group', { name: 'Filter by media server' });
			await serverFilterGroup.getByTestId('server-filter-trigger').click();
			await page.getByRole('option', { name: /Studio Jellyfin/ }).click();
			await expect(peek).toHaveCount(0);
			await serverFilterGroup.getByTestId('server-filter-trigger').click();
			await page.getByRole('option', { name: /All Servers/ }).click();
			await expect(peek).toBeVisible();

			// Per-window dismiss persists across reload, can be restored from /profile, and reappears on a new windowKey
			await peek.getByRole('button', { name: 'Dismiss highlights' }).click();
			await expect(peek).toHaveCount(0);
			await page.reload();
			await expect(page.getByRole('heading', { name: 'Recently Watched' })).toBeVisible();
			await expect(page.getByTestId('personal-highlights-peek')).toHaveCount(0);

			// Restore dismissed window from /profile Highlights card
			await page.goto(`${miru.baseUrl}/profile`);
			const profileHighlights = page.getByRole('region', { name: 'Spooky Season' });
			await expect(profileHighlights).toBeVisible();
			const restoreBtn = profileHighlights.getByRole('button', { name: 'Show on Live Activity' });
			await expect(restoreBtn).toBeVisible();
			await restoreBtn.click();
			await expect(restoreBtn).toHaveCount(0);
			await expect(profileHighlights.getByRole('status')).toContainText('Shown on Live Activity');

			await page.goto(`${miru.baseUrl}/`);
			await expect(page.getByTestId('personal-highlights-peek')).toBeVisible();

			// Permanently toggle off Show highlights on Live Activity in /settings preferences
			await page.goto(`${miru.baseUrl}/settings`);
			const prefsRegion = page.getByRole('region', { name: 'Display & Analytics' });
			const highlightsSwitch = prefsRegion.getByRole('switch', {
				name: 'Show highlights on Live Activity'
			});
			await expect(highlightsSwitch).toHaveAttribute('aria-checked', 'true');
			await highlightsSwitch.click();
			await expect(highlightsSwitch).toHaveAttribute('aria-checked', 'false');
			const displayToast = page.locator(
				'[data-testid="miru-toast"][data-toast-key="settings:preferences:display"]'
			);
			await expect(displayToast).toHaveAttribute('data-toast-variant', 'compact');
			await expect(displayToast).toContainText('Saved');

			await page.goto(`${miru.baseUrl}/`);
			await expect(page.getByRole('heading', { name: 'Recently Watched' })).toBeVisible();
			await expect(page.getByTestId('personal-highlights-peek')).toHaveCount(0);

			// Re-enable Show highlights on Live Activity in /settings preferences
			await page.goto(`${miru.baseUrl}/settings`);
			const prefsRegionAgain = page.getByRole('region', { name: 'Display & Analytics' });
			const highlightsSwitchAgain = prefsRegionAgain.getByRole('switch', {
				name: 'Show highlights on Live Activity'
			});
			await expect(highlightsSwitchAgain).toHaveAttribute('aria-checked', 'false');
			await highlightsSwitchAgain.click();
			await expect(highlightsSwitchAgain).toHaveAttribute('aria-checked', 'true');
			await expect(displayToast).toContainText('Saved');

			await page.goto(`${miru.baseUrl}/`);
			await expect(page.getByTestId('personal-highlights-peek')).toBeVisible();

			// Dismiss again and confirm a new windowKey still reappears automatically
			await page.getByTestId('personal-highlights-peek').getByRole('button', { name: 'Dismiss highlights' }).click();
			await expect(page.getByTestId('personal-highlights-peek')).toHaveCount(0);
			activeWindowKey = '2026-12:festive';
			await page.reload();
			await expect(page.getByTestId('personal-highlights-peek')).toBeVisible();

			await ctx.close();
		}
	});
});
