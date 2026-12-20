import { expect, test } from '@playwright/test';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';
import { createTautulliFixture, type TautulliFixture } from './helpers/tautulli-fixture';

const USER_PASSWORD = 'ScopedUserPass123!';

test.describe('Users & RBAC isolation (ADMIN vs scoped USER vs unlinked USER)', () => {
	let mockPlex: MockPlexServer;
	let miru: MiruServer;
	let fixture: TautulliFixture;
	let aliceMediaUserId: string;
	let bobMediaUserId: string;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer();
		miru = await startMiruServer({ mockPlex });
		fixture = createTautulliFixture();

		const adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForUsers(adminCookie, 2);
		await miru.apiImportTautulli(adminCookie, fixture.filePath, false);

		const users = await miru.apiGetUsers(adminCookie);
		const alice = users.find((u) => u.username === 'alice');
		const bob = users.find((u) => u.username === 'bob');
		if (!alice || !bob) {
			throw new Error(`Expected alice and bob in users list, got: ${JSON.stringify(users)}`);
		}
		aliceMediaUserId = alice.id;
		bobMediaUserId = bob.id;

		// Scoped USER linked only to Alice
		await miru.apiCreateAccount(adminCookie, {
			username: 'scoped_alice',
			password: USER_PASSWORD,
			email: 'scoped-alice@example.test',
			role: 'USER',
			linkedMediaUserIds: [aliceMediaUserId]
		});

		// Unlinked USER with no media user links
		await miru.apiCreateAccount(adminCookie, {
			username: 'unlinked_user',
			password: USER_PASSWORD,
			email: 'unlinked@example.test',
			role: 'USER',
			linkedMediaUserIds: []
		});
	});

	test.afterAll(async () => {
		fixture?.cleanup();
		await miru?.stop();
		await mockPlex?.stop();
	});

	test('ADMIN sees all users, profiles, and admin console', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		const nav = page.getByRole('navigation', { name: 'Primary navigation' });
		await expect(nav.getByRole('link', { name: 'Admin' })).toBeVisible();
		const now = new Date();
		const inWrappedSeason = now.getMonth() === 11 || (now.getMonth() === 0 && now.getDate() <= 7);
		if (inWrappedSeason) {
			await expect(nav.getByRole('link', { name: /Year in Review/ })).toBeVisible();
		} else {
			await expect(nav.getByRole('link', { name: /Year in Review/ })).toHaveCount(0);
		}

		await nav.getByRole('link', { name: 'Users' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users`);
		await expect(page.getByRole('link', { name: /Alice Admin/ })).toBeVisible();
		await expect(page.getByRole('link', { name: /Bob Viewer/ })).toBeVisible();

		// `/` focuses user filter outside inputs and types into it without hijacking
		const filterInput = page.getByLabel('Filter users');
		await expect(filterInput).not.toBeFocused();
		await page.keyboard.press('/');
		await expect(filterInput).toBeFocused();
		await page.keyboard.type('bob');
		await expect(page.getByRole('link', { name: /Bob Viewer/ })).toBeVisible();
		await expect(page.getByRole('link', { name: /Alice Admin/ })).toHaveCount(0);
		await filterInput.fill('');
		await expect(page.getByRole('link', { name: /Alice Admin/ })).toBeVisible();

		// Visit Bob's profile as admin
		await page.getByRole('link', { name: /Bob Viewer/ }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/users/${bobMediaUserId}`);
		await expect(page.getByRole('heading', { name: 'Bob Viewer' })).toBeVisible();
		await expect(page.getByText('Avg Completion')).toBeVisible();
		await expect(page.getByText('Longest Binge Streak')).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Most Rewatched' })).toBeVisible();
		await expect(page.getByRole('heading', { name: inWrappedSeason ? 'Year in Review' : 'Highlights' })).toBeVisible();
		await page.getByRole('button', { name: 'Open Summary' }).click();
		await expect(page.getByRole('dialog')).toContainText('Monthly Activity');
		await page.keyboard.press('Escape');
		await expect(page.getByRole('heading', { name: 'Recent Plays' })).toBeVisible();

		// Deep-link to Bob's full Year in Review page during Dec 1–Jan 7 and navigate back to server-wide /wrapped
		if (inWrappedSeason) {
			await page.getByRole('link', { name: /Full Page/ }).click();
			await expect(page).toHaveURL(new RegExp(`${miru.baseUrl}/wrapped\\?userId=${bobMediaUserId}&year=\\d{4}`));
			await expect(page.getByRole('heading', { name: 'Year in Review' })).toBeVisible();
			await expect(page.getByTestId('page-header')).toContainText('Bob Viewer');
			await expect(page.getByRole('link', { name: /User profile/ })).toHaveAttribute('href', `/users/${bobMediaUserId}`);
			await page.getByRole('link', { name: 'Server-wide' }).click();
			await expect(page).toHaveURL(`${miru.baseUrl}/wrapped`);
			await expect(page.getByTestId('page-header')).toContainText('Server-wide');
		} else {
			await expect(page.getByRole('link', { name: /Full Page/ })).toHaveCount(0);
		}

		// Visit /admin as admin
		await nav.getByRole('link', { name: 'Admin' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/admin`);
		await expect(page.getByRole('heading', { name: 'Admin', exact: true })).toBeVisible();
	});

	test('scoped USER has hidden /users nav, blocked routes and /api/v1/users, and scoped history', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, 'scoped_alice', USER_PASSWORD);
		const nav = page.getByRole('navigation', { name: 'Primary navigation' });

		// Users and Admin nav links are hidden for USER role
		await expect(nav.getByRole('link', { name: 'Admin' })).toHaveCount(0);
		await expect(nav.getByRole('link', { name: 'Users' })).toHaveCount(0);

		// Direct navigation to /admin, /users, and /users/{id} redirects away to /
		for (const protectedPath of [
			'/admin',
			'/users',
			`/users/${aliceMediaUserId}`,
			`/users/${bobMediaUserId}`
		]) {
			await page.goto(`${miru.baseUrl}${protectedPath}`);
			await expect(page).toHaveURL(`${miru.baseUrl}/`);
		}

		// Direct API call to GET /api/v1/users returns 403 Forbidden
		const apiUsersResp = await page.request.get(`${miru.baseUrl}/api/v1/users`);
		expect(apiUsersResp.status()).toBe(403);

		// GET /api/v1/servers returns only the viewer's linked server; Live header has no SSE jargon
		const apiServersResp = await page.request.get(`${miru.baseUrl}/api/v1/servers`);
		expect(apiServersResp.status()).toBe(200);
		const apiServersBody = (await apiServersResp.json()) as { servers: Array<{ id: string; name: string }> };
		expect(apiServersBody.servers).toHaveLength(1);
		await expect(page.getByTestId('page-header')).not.toContainText(/SSE|telemetry/i);
		await expect(page.getByRole('group', { name: 'Filter by media server' })).toHaveCount(0);

		// History is scoped exclusively to Alice's 17 plays and hides the user filter dropdown & User column
		await nav.getByRole('link', { name: 'History' }).click();
		await expect(page.getByTestId('playback-log-count')).toContainText('17 plays');
		await expect(page.getByLabel('Filter by user')).toHaveCount(0);
		await expect(page.locator('table thead th', { hasText: /^User$/i })).toHaveCount(0);
		await expect(page.getByRole('group', { name: 'Filter by media server' })).toHaveCount(0);
		await expect(page.locator('table tbody')).not.toContainText(/\bbob\b/);
		// Scoped USER can visit /profile (Personal Hub with linked server chip & seasonal Year in Review) and /settings
		await page.goto(`${miru.baseUrl}/profile`);
		await expect(page).toHaveURL(`${miru.baseUrl}/profile`);
		await expect(page.getByTestId('page-header')).toContainText('@scoped_alice');
		await expect(page.getByRole('list', { name: 'Linked media server profiles' })).toContainText('Alice Admin');
		const exploreRegion = page.getByRole('region', { name: 'Explore your activity' });
		await expect(exploreRegion.getByRole('link', { name: /Playback History/ })).toHaveAttribute('href', '/history');
		const now = new Date();
		const inWrappedSeason = now.getMonth() === 11 || (now.getMonth() === 0 && now.getDate() <= 7);
		if (inWrappedSeason) {
			await expect(exploreRegion.getByRole('link', { name: /Year in Review/ })).toHaveAttribute('href', '/wrapped');
		} else {
			await expect(exploreRegion.getByRole('link', { name: /Year in Review/ })).toHaveCount(0);
			await expect(exploreRegion).toContainText('Year in Review returns December 1');
		}
		await page.getByTestId('page-header').getByRole('link', { name: 'Settings' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/settings`);
		await expect(page.getByRole('switch', { name: 'Show highlights on Live Activity' })).toBeVisible();
	});

	test('unlinked USER sees clear unlinked empty state across Live, History, and Libraries', async ({ page }) => {
		await loginViaUi(page, miru.baseUrl, 'unlinked_user', USER_PASSWORD);
		const nav = page.getByRole('navigation', { name: 'Primary navigation' });
		await expect(nav.getByRole('link', { name: 'Admin' })).toHaveCount(0);
		await expect(nav.getByRole('link', { name: 'Users' })).toHaveCount(0);

		const unlinkedServersResp = await page.request.get(`${miru.baseUrl}/api/v1/servers`);
		expect(unlinkedServersResp.status()).toBe(200);
		const unlinkedServersBody = (await unlinkedServersResp.json()) as { servers: unknown[] };
		expect(unlinkedServersBody.servers).toHaveLength(0);

		await expect(page.getByText('No media user linked to your account')).toBeVisible();
		await expect(page.getByText(/administrator to link your media server profile/i)).toBeVisible();

		await page.goto(`${miru.baseUrl}/users`);
		await expect(page).toHaveURL(`${miru.baseUrl}/`);
		await page.goto(`${miru.baseUrl}/admin`);
		await expect(page).toHaveURL(`${miru.baseUrl}/`);

		await nav.getByRole('link', { name: 'History' }).click();
		await expect(page.getByTestId('page-header')).toContainText('Playback History');
		await expect(page.getByText('No media user linked to your account')).toBeVisible();

		await nav.getByRole('link', { name: 'Libraries' }).click();
		await expect(page.getByText('No media user linked to your account')).toBeVisible();

		// Unlinked USER can still access /profile and /settings to manage identity, preferences, and sign-out, with Year in Review hidden
		await page.goto(`${miru.baseUrl}/profile`);
		await expect(page).toHaveURL(`${miru.baseUrl}/profile`);
		await expect(page.getByRole('heading', { name: 'Account not linked yet' })).toBeVisible();
		await expect(page.locator('main').getByRole('link', { name: /Years? in Review/ })).toHaveCount(0);

		await page.getByTestId('page-header').getByRole('link', { name: 'Settings' }).click();
		await expect(page).toHaveURL(`${miru.baseUrl}/settings`);
		await expect(page.getByRole('heading', { name: 'Appearance & Motion' })).toBeVisible();
		await expect(page.getByRole('heading', { name: 'Display & Analytics' })).toBeVisible();
		await page.getByRole('tab', { name: 'Account' }).click();
		await expect(page.getByRole('heading', { name: 'Identity & Account' })).toBeVisible();
		await page.getByRole('tab', { name: 'Security' }).click();
		await expect(page.getByRole('heading', { name: 'Security & Session' })).toBeVisible();
	});
});
