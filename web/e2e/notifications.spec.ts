import { createECDH, randomBytes } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { testCredentials } from '../src/testing/testCredentials';
import { startMockPlexServer, type MockPlexServer } from './helpers/mock-plex';
import { startMockSeerrServer, type MockSeerrServer } from './helpers/mock-seerr';
import {
	E2E_ADMIN_PASSWORD,
	E2E_ADMIN_USERNAME,
	loginViaUi,
	startMiruServer,
	type MiruServer
} from './helpers/miru-server';

const { username: VIEWER_USERNAME, password: VIEWER_PASSWORD } = testCredentials.pair({
	usernamePrefix: 'notify_viewer',
	seed: 'e2e-notifications-viewer'
});

function generatePushKeys(): { p256dh: string; auth: string } {
	const ecdh = createECDH('prime256v1');
	ecdh.generateKeys();
	return {
		p256dh: ecdh.getPublicKey().toString('base64url'),
		auth: randomBytes(16).toString('base64url')
	};
}

test.describe('Notification policy, personal preferences & push device management', () => {
	let mockPlex: MockPlexServer;
	let mockSeerr: MockSeerrServer;
	let miru: MiruServer;
	let adminCookie: string;

	test.beforeAll(async () => {
		mockPlex = await startMockPlexServer({ serverName: 'Home Plex' });
		mockSeerr = await startMockSeerrServer();
		miru = await startMiruServer({
			mockPlex,
			extraEnv: {
				ENABLE_SEERR_INTEGRATION: 'true'
			}
		});

		adminCookie = await miru.apiLogin(E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
		await miru.waitForLibrariesPopulated(adminCookie, 2, 2);
		const users = await miru.waitForUsers(adminCookie, 2);
		const bob = users.find((u) => u.username === 'bob');
		if (!bob) {
			throw new Error(`Expected bob in users list, got: ${JSON.stringify(users)}`);
		}

		// Configure and enable Seerr so media_requests_available is featureActive === true.
		const seerrRes = await fetch(`${miru.baseUrl}/api/v1/admin/integrations/seerr`, {
			method: 'PUT',
			headers: { 'Content-Type': 'application/json', Cookie: adminCookie },
			body: JSON.stringify({
				baseUrl: mockSeerr.baseUrl,
				apiKey: mockSeerr.apiKey,
				enabled: true,
				externalUrl: 'https://seerr.example.test',
				showExternalUrlToViewers: true,
				allowTriage: true
			})
		});
		expect(seerrRes.ok).toBe(true);

		await miru.apiCreateAccount(adminCookie, {
			username: VIEWER_USERNAME,
			password: VIEWER_PASSWORD,
			email: 'notify-viewer@example.test',
			role: 'USER',
			linkedMediaUserIds: [bob.id]
		});
	});

	test.afterAll(async () => {
		await miru?.stop();
		await mockSeerr?.stop();
		await mockPlex?.stop();
	});

	test('enforces admin policy ceiling on viewer settings, handles 409 policy drift, revokes push devices, and supports keyboard navigation', async ({
		browser
	}) => {
		test.setTimeout(90_000);

		const adminCtx = await browser.newContext();
		const viewerCtx = await browser.newContext();
		// Chromium headless shell reports Notification.permission === 'denied' regardless of context permissions.
		const stubNotificationPermission = () => {
			if (typeof Notification !== 'undefined') {
				Object.defineProperty(Notification, 'permission', {
					configurable: true,
					get: () => 'default'
				});
			}
		};
		await adminCtx.addInitScript(stubNotificationPermission);
		await viewerCtx.addInitScript(stubNotificationPermission);
		const adminPage = await adminCtx.newPage();
		const viewerPage = await viewerCtx.newPage();

		try {
			// 1. Admin sets media_requests_available = Off in /admin#notifications and confirms persistence across reload.
			await loginViaUi(adminPage, miru.baseUrl, E2E_ADMIN_USERNAME, E2E_ADMIN_PASSWORD);
			await adminPage.goto(`${miru.baseUrl}/admin#notifications`);
			await expect(adminPage.getByRole('heading', { name: 'Web Push Delivery (VAPID)' })).toBeVisible();
			await expect(adminPage.getByRole('heading', { name: 'Issuance Policy by Event' })).toBeVisible();

			// Keyboard navigation on Admin tabs (Notifications -> ArrowRight -> Webhooks -> ArrowLeft -> Notifications).
			const adminNotificationsTab = adminPage.getByRole('tab', { name: 'Notifications' });
			await adminNotificationsTab.focus();
			await adminPage.keyboard.press('ArrowRight');
			await expect(adminPage.getByRole('tab', { name: 'Webhooks' })).toHaveAttribute('aria-selected', 'true');
			await adminPage.keyboard.press('ArrowLeft');
			await expect(adminNotificationsTab).toHaveAttribute('aria-selected', 'true');

			const viewerAvailablePolicyRow = adminPage.getByTestId('admin-policy-row-media_requests_available');
			await viewerAvailablePolicyRow.getByRole('radio', { name: 'Off' }).click();
			const adminPolicyToast = adminPage.locator(
				'[data-testid="miru-toast"][data-toast-key="admin:notifications:policy"]'
			);
			await expect(adminPolicyToast).toBeVisible();
			await expect(adminPolicyToast).toHaveAttribute('data-toast-variant', 'compact');
			await expect(adminPolicyToast).toContainText('Policy saved');

			// Scroll to the very bottom and click the final row's control: the bottom-center compact toast must never overlap it.
			const lastPolicyRow = adminPage.getByTestId('admin-policy-row-scheduled_tasks_completed');
			await lastPolicyRow.scrollIntoViewIfNeeded();
			await adminPage.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight));
			const lastRowControl = lastPolicyRow.getByRole('radiogroup');
			await lastRowControl.getByRole('radio', { name: 'Off' }).click();
			await expect(adminPolicyToast).toBeVisible();
			const [controlBox, toastBox, mainBox] = await Promise.all([
				lastRowControl.boundingBox(),
				adminPolicyToast.boundingBox(),
				adminPage.locator('#main-content').boundingBox()
			]);
			expect(controlBox).not.toBeNull();
			expect(toastBox).not.toBeNull();
			expect(mainBox).not.toBeNull();
			const overlapsHorizontally =
				toastBox!.x < controlBox!.x + controlBox!.width &&
				toastBox!.x + toastBox!.width > controlBox!.x;
			const overlapsVertically =
				toastBox!.y < controlBox!.y + controlBox!.height &&
				toastBox!.y + toastBox!.height > controlBox!.y;
			expect(overlapsHorizontally && overlapsVertically).toBe(false);
			// Restore scheduled_tasks_completed back to In-app.
			await lastRowControl.getByRole('radio', { name: 'In-app' }).click();
			await expect(adminPolicyToast).toContainText('Policy saved');

			await adminPage.reload();
			await expect(
				adminPage.getByTestId('admin-policy-row-media_requests_available').getByRole('radio', { name: 'Off' })
			).toHaveAttribute('aria-checked', 'true');

			// 2. Regular USER sees role-appropriate copy and media_requests_available disabled by server administrator.
			await loginViaUi(viewerPage, miru.baseUrl, VIEWER_USERNAME, VIEWER_PASSWORD);
			await viewerPage.goto(`${miru.baseUrl}/settings#notifications`);
			await expect(viewerPage.getByTestId('settings-notifications-section')).toContainText(
				'when your requested titles become available'
			);
			await expect(viewerPage.getByRole('link', { name: /Server policy/i })).toHaveCount(0);

			const viewerTopicRow = viewerPage.getByTestId('notification-topic-row-media_requests_available');
			await expect(viewerTopicRow).toContainText('Disabled by server administrator');
			await expect(viewerTopicRow.getByRole('radiogroup')).toHaveCount(0);

			// Keyboard navigation on Settings tabs (Notifications -> ArrowRight -> Account -> ArrowLeft -> Notifications).
			const settingsNotifTab = viewerPage.getByRole('tab', { name: 'Notifications' });
			await settingsNotifTab.focus();
			await viewerPage.keyboard.press('ArrowRight');
			await expect(viewerPage.getByRole('tab', { name: 'Account' })).toHaveAttribute('aria-selected', 'true');
			await viewerPage.keyboard.press('ArrowLeft');
			await expect(settingsNotifTab).toHaveAttribute('aria-selected', 'true');

			// 3. Admin restores media_requests_available = in_app_and_push; USER narrows to In-app, reloads, then resets.
			await adminPage
				.getByTestId('admin-policy-row-media_requests_available')
				.getByRole('radio', { name: 'In-app + Push' })
				.click();
			await expect(adminPolicyToast).toBeVisible();

			await viewerPage.reload();
			const restoredRow = viewerPage.getByTestId('notification-topic-row-media_requests_available');
			await expect(restoredRow.getByRole('radio', { name: 'In-app + Push' })).toHaveAttribute(
				'aria-checked',
				'true'
			);

			const viewerTopicToast = viewerPage.locator(
				'[data-testid="miru-toast"][data-toast-key="settings:notifications:topics"]'
			);
			await restoredRow.getByRole('radio', { name: 'In-app', exact: true }).click();
			await expect(viewerTopicToast).toBeVisible();
			await expect(viewerTopicToast).toHaveAttribute('data-toast-variant', 'compact');
			await expect(viewerTopicToast).toContainText('Saved');
			await viewerPage.reload();
			await expect(
				viewerPage
					.getByTestId('notification-topic-row-media_requests_available')
					.getByRole('radio', { name: 'In-app', exact: true })
			).toHaveAttribute('aria-checked', 'true');

			await viewerPage.getByRole('button', { name: 'Reset to defaults' }).click();
			await expect(
				viewerPage
					.getByTestId('notification-topic-row-media_requests_available')
					.getByRole('radio', { name: 'In-app + Push' })
			).toHaveAttribute('aria-checked', 'true');

			// 4. Stale-policy race: USER lowers to Off while policy is In-app + Push; Admin lowers policy to In-app via API;
			//    USER clicks In-app + Push -> 409 Conflict auto-refreshes and clamps UI cleanly.
			await viewerPage
				.getByTestId('notification-topic-row-media_requests_available')
				.getByRole('radio', { name: 'Off' })
				.click();
			await expect(
				viewerPage
					.getByTestId('notification-topic-row-media_requests_available')
					.getByRole('radio', { name: 'Off' })
			).toHaveAttribute('aria-checked', 'true');

			const clampRes = await fetch(`${miru.baseUrl}/api/v1/admin/notifications/policy`, {
				method: 'PUT',
				headers: { 'Content-Type': 'application/json', Cookie: adminCookie },
				body: JSON.stringify({ topics: { media_requests_available: 'in_app' } })
			});
			expect(clampRes.ok).toBe(true);

			await viewerPage
				.getByTestId('notification-topic-row-media_requests_available')
				.getByRole('radio', { name: 'In-app + Push' })
				.click();
			await expect(viewerPage.getByTestId('notification-policy-drift-notice')).toContainText(
				'Server notification policy changed'
			);
			await expect(
				viewerPage
					.getByTestId('notification-topic-row-media_requests_available')
					.getByRole('radio', { name: 'In-app + Push' })
			).toBeDisabled();
			await expect(
				viewerPage.getByTestId('notification-topic-row-media_requests_available')
			).toContainText('Limited to In-app by server policy.');

			// 5. Real backend Web Push policy toggle & registered push device list/revoke (zero route mocks).
			const viewerCookie = await miru.apiLogin(VIEWER_USERNAME, VIEWER_PASSWORD);
			const seedSubscriptions = [
				{
					endpoint: 'https://fcm.googleapis.com/fcm/send/e2e-ios-1',
					keys: generatePushKeys(),
					userAgent:
						'Mozilla/5.0 (iPhone; CPU iPhone OS 18_2 like Mac OS X) AppleWebKit/605.1.15 Version/18.2 Mobile/15E148 Safari/604.1'
				},
				{
					endpoint: 'https://fcm.googleapis.com/fcm/send/e2e-linux-2',
					keys: generatePushKeys(),
					userAgent:
						'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36'
				}
			];
			for (const sub of seedSubscriptions) {
				const subRes = await fetch(`${miru.baseUrl}/api/v1/auth/me/push-subscriptions`, {
					method: 'POST',
					headers: { 'Content-Type': 'application/json', Cookie: viewerCookie },
					body: JSON.stringify(sub)
				});
				expect(subRes.ok).toBe(true);
			}

			// Admin pauses Web Push delivery in /admin#notifications without restarting Miru.
			const adminPushSwitch = adminPage.getByRole('switch', {
				name: /Enable Web Push for closed & mobile PWAs/i
			});
			await expect(adminPushSwitch).toHaveAttribute('aria-checked', 'true');
			await adminPushSwitch.click();
			await expect(adminPushSwitch).toHaveAttribute('aria-checked', 'false');
			await expect(adminPolicyToast).toContainText('Web Push paused');

			// Viewer reloads /settings#notifications, sees real admin_policy_disabled hint + both persisted devices.
			await viewerPage.reload();
			await expect(viewerPage.getByTestId('settings-web-push-disabled-hint')).toContainText(
				'paused by server policy'
			);
			const deviceList = viewerPage.getByRole('list', { name: 'Registered push devices' });
			await expect(deviceList.getByText('Safari on iOS')).toBeVisible();
			await expect(deviceList.getByText('Chrome on Linux')).toBeVisible();

			// Remove Chrome on Linux -> reload -> confirm deletion persisted in SQLite while Safari on iOS stays.
			await deviceList.getByRole('button', { name: 'Remove Chrome on Linux' }).click();
			await expect(deviceList.getByText('Chrome on Linux')).toHaveCount(0);
			await expect(deviceList.getByText('Safari on iOS')).toBeVisible();

			await viewerPage.reload();
			const reloadedDeviceList = viewerPage.getByRole('list', { name: 'Registered push devices' });
			await expect(reloadedDeviceList.getByText('Chrome on Linux')).toHaveCount(0);
			await expect(reloadedDeviceList.getByText('Safari on iOS')).toBeVisible();

			// Restore Web Push policy toggle back ON to leave clean state.
			await adminPushSwitch.click();
			await expect(adminPushSwitch).toHaveAttribute('aria-checked', 'true');
			await expect(adminPolicyToast).toContainText('Web Push enabled');
		} finally {
			await viewerCtx.close();
			await adminCtx.close();
		}
	});
});
