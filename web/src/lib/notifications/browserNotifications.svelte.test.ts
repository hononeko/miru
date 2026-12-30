import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
	BrowserNotificationsController,
	bytesToBase64Url,
	urlBase64ToUint8Array,
	type WebPushApiTransport
} from './browserNotifications.svelte';

function createFakeWebPushTransport(overrides: Partial<WebPushApiTransport> = {}): WebPushApiTransport {
	return {
		getConfig: vi.fn(async () => ({ enabled: false, vapidPublicKey: null, subscriptions: [] })),
		subscribe: vi.fn(async () => true),
		unsubscribe: vi.fn(async () => true),
		...overrides
	};
}

class MockNotification {
	static permission: NotificationPermission = 'default';
	static requestPermission = vi.fn(async (): Promise<NotificationPermission> => MockNotification.permission);
	static instances: MockNotification[] = [];

	readonly title: string;
	readonly options: NotificationOptions | undefined;
	onclick: (() => void) | null = null;
	onclose: (() => void) | null = null;
	closed = false;

	constructor(title: string, options?: NotificationOptions) {
		this.title = title;
		this.options = options;
		MockNotification.instances.push(this);
	}

	close(): void {
		this.closed = true;
		this.onclose?.();
	}
}

class FakeBroadcastChannel {
	static peers = new Set<FakeBroadcastChannel>();
	onmessage: ((ev: MessageEvent) => void) | null = null;

	constructor(_name: string) {
		FakeBroadcastChannel.peers.add(this);
	}

	postMessage(data: unknown): void {
		for (const peer of FakeBroadcastChannel.peers) {
			if (peer !== this) {
				peer.onmessage?.({ data } as MessageEvent);
			}
		}
	}

	close(): void {
		FakeBroadcastChannel.peers.delete(this);
	}
}

function setVisibility(state: DocumentVisibilityState): void {
	Object.defineProperty(document, 'visibilityState', {
		configurable: true,
		value: state
	});
	document.dispatchEvent(new Event('visibilitychange'));
}

describe('BrowserNotificationsController', () => {
	const originalNotification = globalThis.Notification;

	beforeEach(() => {
		localStorage.clear();
		MockNotification.permission = 'default';
		MockNotification.instances = [];
		MockNotification.requestPermission = vi.fn(async () => MockNotification.permission);
		Object.defineProperty(globalThis, 'Notification', {
			configurable: true,
			writable: true,
			value: MockNotification
		});
		setVisibility('visible');
	});

	afterEach(() => {
		Object.defineProperty(globalThis, 'Notification', {
			configurable: true,
			writable: true,
			value: originalNotification
		});
		setVisibility('visible');
		vi.restoreAllMocks();
	});

	it('requests permission on opt-in, persists per account, and isolates between accounts', async () => {
		MockNotification.requestPermission.mockImplementationOnce(async () => {
			MockNotification.permission = 'granted';
			return 'granted';
		});

		const controller = new BrowserNotificationsController({ webPushApi: createFakeWebPushTransport() });
		controller.bindAccount('acc-1');
		expect(controller.enabled).toBe(false);

		const enabled = await controller.setEnabled(true);
		expect(enabled).toEqual({ enabled: true, permission: 'granted' });
		expect(controller.active).toBe(true);

		// Switching to another account loads its independent off preference.
		controller.bindAccount('acc-2');
		expect(controller.enabled).toBe(false);

		// Switching back restores acc-1's persisted opt-in.
		controller.bindAccount('acc-1');
		expect(controller.enabled).toBe(true);
		controller.reset();
	});

	it('fires OS notifications only while hidden and closes them when returning to the tab', async () => {
		MockNotification.permission = 'granted';
		const navigated: string[] = [];
		const controller = new BrowserNotificationsController({ webPushApi: createFakeWebPushTransport() });
		controller.setNavigateHandler((href) => navigated.push(href));
		controller.bindAccount('acc-1');
		await controller.setEnabled(true);

		// Visible tab does not fire an OS banner.
		expect(
			await controller.notifyIfBackgrounded({
				id: 'n-1',
				title: 'Import complete',
				detail: '100 plays imported',
				actionHref: '/admin?section=import&source=tautulli'
			})
		).toBe(false);
		expect(MockNotification.instances).toHaveLength(0);

		// Hidden tab dispatches OS banner with icon and tag.
		setVisibility('hidden');
		expect(
			await controller.notifyIfBackgrounded({
				id: 'n-2',
				title: 'Import complete',
				detail: '100 plays imported',
				actionHref: '/admin?section=import&source=tautulli'
			})
		).toBe(true);
		expect(MockNotification.instances).toHaveLength(1);
		expect(MockNotification.instances[0].title).toBe('Import complete');
		expect(MockNotification.instances[0].options?.tag).toBe('n-2');
		expect(MockNotification.instances[0].options?.icon).toBe('/icon-192.png');
		expect(MockNotification.instances[0].options?.badge).toBe('/badge-96.png');

		// Clicking focuses and navigates via SPA callback.
		MockNotification.instances[0].onclick?.();
		expect(navigated).toEqual(['/admin?section=import&source=tautulli']);
		expect(MockNotification.instances[0].closed).toBe(true);

		// Returning to visible closes any lingering OS notifications.
		expect(
			await controller.notifyIfBackgrounded({
				id: 'n-3',
				title: 'Backup created'
			})
		).toBe(true);
		expect(MockNotification.instances[1].closed).toBe(false);
		setVisibility('visible');
		expect(MockNotification.instances[1].closed).toBe(true);
		controller.reset();
	});

	it('supports explicit test notifications when granted and stays disabled when denied', async () => {
		MockNotification.permission = 'denied';
		const controller = new BrowserNotificationsController({ webPushApi: createFakeWebPushTransport() });
		controller.bindAccount('acc-1');
		const deniedResult = await controller.setEnabled(true);
		expect(deniedResult).toEqual({ enabled: false, permission: 'denied' });
		expect(await controller.sendTest()).toBe(false);

		MockNotification.permission = 'granted';
		const navigated: string[] = [];
		controller.setNavigateHandler((href) => navigated.push(href));
		controller.refreshPermission();
		expect(await controller.sendTest()).toBe(true);
		expect(MockNotification.instances).toHaveLength(1);
		expect(MockNotification.instances[0].options?.tag).toBe('miru-test-notification');
		expect(MockNotification.instances[0].options?.body).toBe(
			'Alerts will appear here when Miru is in a hidden tab.'
		);
		MockNotification.instances[0].onclick?.();
		expect(navigated).toEqual(['/settings#notifications']);
		controller.reset();
	});

	it('deduplicates simultaneous OS alerts across hidden tabs via BroadcastChannel tie-breaker', async () => {
		const originalBC = globalThis.BroadcastChannel;
		FakeBroadcastChannel.peers.clear();
		Object.defineProperty(globalThis, 'BroadcastChannel', {
			configurable: true,
			writable: true,
			value: FakeBroadcastChannel
		});

		try {
			MockNotification.permission = 'granted';
			setVisibility('hidden');
			const tabA = new BrowserNotificationsController({ webPushApi: createFakeWebPushTransport() });
			const tabB = new BrowserNotificationsController({ webPushApi: createFakeWebPushTransport() });
			tabA.bindAccount('acc-1');
			tabB.bindAccount('acc-1');
			await tabA.setEnabled(true);
			await tabB.setEnabled(true);

			const [sentA, sentB] = await Promise.all([
				tabA.notifyIfBackgrounded({ id: 'shared-1', title: 'Import complete' }),
				tabB.notifyIfBackgrounded({ id: 'shared-1', title: 'Import complete' })
			]);
			expect([sentA, sentB].filter(Boolean)).toHaveLength(1);
			expect(MockNotification.instances).toHaveLength(1);
			tabA.reset();
			tabB.reset();
		} finally {
			FakeBroadcastChannel.peers.clear();
			Object.defineProperty(globalThis, 'BroadcastChannel', {
				configurable: true,
				writable: true,
				value: originalBC
			});
		}
	});

	it('syncs opt-in state across tabs via window storage events so disabled tabs stop firing OS alerts', async () => {
		MockNotification.permission = 'granted';
		const controller = new BrowserNotificationsController({ webPushApi: createFakeWebPushTransport() });
		controller.bindAccount('acc-1');
		await controller.setEnabled(true);
		expect(controller.active).toBe(true);

		// Sibling tab disables notifications in localStorage.
		localStorage.removeItem('miru-browser-notifications:acc-1');
		window.dispatchEvent(
			new StorageEvent('storage', {
				key: 'miru-browser-notifications:acc-1',
				newValue: null
			})
		);
		expect(controller.enabled).toBe(false);
		expect(controller.active).toBe(false);

		setVisibility('hidden');
		expect(await controller.notifyIfBackgrounded({ id: 'after-disable', title: 'Should not fire' })).toBe(false);
		expect(MockNotification.instances).toHaveLength(0);
		controller.reset();
	});

	it('subscribes via PushManager, skips duplicate local OS alerts for server pushes, and unsubscribes on disable/sign-out', async () => {
		const sampleVapidBytes = new Uint8Array(65);
		sampleVapidBytes[0] = 0x04;
		sampleVapidBytes[1] = 0x42;
		const vapidB64 = bytesToBase64Url(sampleVapidBytes);
		expect(Array.from(urlBase64ToUint8Array(vapidB64))).toEqual(Array.from(sampleVapidBytes));

		const p256dhBytes = new Uint8Array(65).fill(7);
		p256dhBytes[0] = 0x04;
		const authBytes = new Uint8Array(16).fill(9);

		let currentSub: PushSubscription | null = null;
		const unsubscribeMock = vi.fn(async () => {
			currentSub = null;
			return true;
		});
		const subscribeMock = vi.fn(async () => {
			currentSub = {
				endpoint: 'https://push.example/device-abc',
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: unsubscribeMock
			} as unknown as PushSubscription;
			return currentSub;
		});
		const fakeRegistration = {
			active: {} as ServiceWorker,
			pushManager: {
				getSubscription: vi.fn(async () => currentSub),
				subscribe: subscribeMock
			},
			showNotification: vi.fn(async () => undefined)
		} as unknown as ServiceWorkerRegistration;

		const originalPushManager = (window as unknown as Record<string, unknown>).PushManager;
		const originalSw = Object.getOwnPropertyDescriptor(navigator, 'serviceWorker');
		Object.defineProperty(window, 'PushManager', { configurable: true, writable: true, value: function PushManager() {} });
		Object.defineProperty(navigator, 'serviceWorker', {
			configurable: true,
			value: {
				getRegistration: vi.fn(async () => fakeRegistration),
				ready: Promise.resolve(fakeRegistration)
			}
		});

		const transport = createFakeWebPushTransport({
			getConfig: vi.fn(async () => ({
				enabled: true,
				vapidPublicKey: vapidB64,
				subscriptions: []
			}))
		});

		try {
			MockNotification.permission = 'granted';
			const controller = new BrowserNotificationsController({ webPushApi: transport });
			controller.bindAccount('acc-1');
			await vi.waitFor(() => expect(controller.serverPushEnabled).toBe(true));

			await controller.setEnabled(true);
			expect(subscribeMock).toHaveBeenCalledTimes(1);
			expect(transport.subscribe).toHaveBeenCalledWith({
				endpoint: 'https://push.example/device-abc',
				keys: {
					p256dh: bytesToBase64Url(p256dhBytes),
					auth: bytesToBase64Url(authBytes)
				}
			});
			expect(controller.pushSubscribed).toBe(true);

			// Server-originated notifications skip local OS alert while Web Push is active (SW handles them).
			setVisibility('hidden');
			expect(
				await controller.notifyIfBackgrounded({
					id: 'srv-1',
					title: 'Import complete',
					fromServer: true
				})
			).toBe(false);
			// Client-only alerts (e.g. stream termination) still fire locally when hidden.
			expect(
				await controller.notifyIfBackgrounded({
					id: 'local-1',
					title: 'Stream stopped',
					fromServer: false
				})
			).toBe(true);

			// Explicit sign-out unsubscribes both server and browser push subscription.
			await controller.unsubscribeOnSignOut();
			expect(transport.unsubscribe).toHaveBeenCalledWith('https://push.example/device-abc');
			expect(unsubscribeMock).toHaveBeenCalledTimes(1);
			expect(controller.pushSubscribed).toBe(false);
			controller.reset();

			// Hydrates enabled + pushSubscribed without a redundant POST if localStorage was cleared
			// while an active server-registered PushSubscription still exists (e.g. iOS Safari ITP).
			localStorage.clear();
			const hydratedEndpoint = 'https://push.example/hydrated-device';
			const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(hydratedEndpoint));
			const expectedHash = Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('');
			currentSub = {
				endpoint: hydratedEndpoint,
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: unsubscribeMock
			} as unknown as PushSubscription;
			const hydrateTransport = createFakeWebPushTransport({
				getConfig: vi.fn(async () => ({
					enabled: true,
					vapidPublicKey: vapidB64,
					subscriptions: [
						{
							id: 'sub-hydrated',
							endpointHash: expectedHash,
							userAgent: 'Safari',
							createdAtMs: 1_000,
							updatedAtMs: 1_000,
							lastSuccessAtMs: null
						}
					]
				}))
			});
			const hydrated = new BrowserNotificationsController({ webPushApi: hydrateTransport });
			hydrated.bindAccount('acc-1');
			await vi.waitFor(() => expect(hydrated.pushSubscribed).toBe(true));
			expect(hydrated.enabled).toBe(true);
			expect(hydrateTransport.subscribe).not.toHaveBeenCalled();

			// Enabling before initial config finishes only posts subscribe once (no re-entrant double POST).
			currentSub = null;
			const singlePostTransport = createFakeWebPushTransport({
				getConfig: vi.fn(async () => ({
					enabled: true,
					vapidPublicKey: vapidB64,
					subscriptions: []
				}))
			});
			const fastToggle = new BrowserNotificationsController({ webPushApi: singlePostTransport });
			fastToggle.bindAccount('acc-2');
			await fastToggle.setEnabled(true);
			expect(singlePostTransport.subscribe).toHaveBeenCalledTimes(1);

			// Returning to visible closes SW push-delivered notifications even when openTags is empty.
			const closeSwNotif = vi.fn();
			(fakeRegistration as unknown as { getNotifications: () => Promise<Notification[]> }).getNotifications =
				vi.fn(async () => [{ close: closeSwNotif } as unknown as Notification]);
			setVisibility('visible');
			await vi.waitFor(() => expect(closeSwNotif).toHaveBeenCalled());
			fastToggle.reset();
			hydrated.reset();

			// Shared browser hygiene (#1): signing in as another account that has not enabled push
			// unsubscribes any leftover PushSubscription from a previous account.
			const staleUnsub = vi.fn(async () => true);
			currentSub = {
				endpoint: 'https://push.example/prev-account-device',
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: staleUnsub
			} as unknown as PushSubscription;
			const cleanUserTransport = createFakeWebPushTransport({
				getConfig: vi.fn(async () => ({
					enabled: true,
					vapidPublicKey: vapidB64,
					subscriptions: []
				}))
			});
			const sharedBrowserUser = new BrowserNotificationsController({ webPushApi: cleanUserTransport });
			sharedBrowserUser.bindAccount('acc-shared-b');
			await vi.waitFor(() => expect(staleUnsub).toHaveBeenCalledTimes(1));
			expect(sharedBrowserUser.pushSubscribed).toBe(false);
			sharedBrowserUser.reset();

			// Cancelling syncServerPushConfig (#3): setEnabled(false) prevents an in-flight config sync
			// from silently re-enabling notifications after the user disabled them.
			let resolveConfig!: (val: {
				enabled: boolean;
				vapidPublicKey: string;
				subscriptions: Array<{
					id: string;
					endpointHash: string;
					userAgent: string | null;
					createdAtMs: number;
					updatedAtMs: number;
					lastSuccessAtMs: number | null;
				}>;
			}) => void;
			const slowConfigPromise = new Promise<Parameters<typeof resolveConfig>[0]>((resolve) => {
				resolveConfig = resolve;
			});
			currentSub = {
				endpoint: hydratedEndpoint,
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: vi.fn(async () => true)
			} as unknown as PushSubscription;
			const raceTransport = createFakeWebPushTransport({
				getConfig: vi.fn(() => slowConfigPromise)
			});
			const raceCtrl = new BrowserNotificationsController({ webPushApi: raceTransport });
			raceCtrl.bindAccount('acc-race');
			await raceCtrl.setEnabled(false);
			resolveConfig({
				enabled: true,
				vapidPublicKey: vapidB64,
				subscriptions: [
					{
						id: 'sub-race',
						endpointHash: expectedHash,
						userAgent: 'Chrome',
						createdAtMs: 1_000,
						updatedAtMs: 1_000,
						lastSuccessAtMs: null
					}
				]
			});
			await new Promise((resolve) => setTimeout(resolve, 20));
			expect(raceCtrl.enabled).toBe(false);
			expect(raceCtrl.pushSubscribed).toBe(false);
			raceCtrl.reset();

			// Real server-side test push when pushSubscribed is true
			const sendTestPushMock = vi.fn(
				async (): Promise<{
					attempted: number;
					delivered: number;
					failed: number;
					pruned: number;
					lastError?: string | null;
				}> => ({
					attempted: 1,
					delivered: 1,
					failed: 0,
					pruned: 0,
					lastError: null
				})
			);
			const testPushEndpoint = 'https://fcm.googleapis.com/fcm/send/test-push-device';
			const testPushDigest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(testPushEndpoint));
			const testPushHash = Array.from(new Uint8Array(testPushDigest), (b) => b.toString(16).padStart(2, '0')).join('');
			const testUnsub = vi.fn(async () => true);
			currentSub = {
				endpoint: testPushEndpoint,
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: testUnsub
			} as unknown as PushSubscription;
			const testTransport = createFakeWebPushTransport({
				getConfig: vi.fn(async () => ({
					enabled: true,
					vapidPublicKey: vapidB64,
					subscriptions: [
						{
							id: 'sub-test',
							endpointHash: testPushHash,
							userAgent: 'Chrome',
							createdAtMs: 1_000,
							updatedAtMs: 1_000,
							lastSuccessAtMs: null
						}
					]
				})),
				sendTestPush: sendTestPushMock
			});
			const testCtrl = new BrowserNotificationsController({ webPushApi: testTransport });
			testCtrl.bindAccount('acc-test-push');
			await vi.waitFor(() => expect(testCtrl.pushSubscribed).toBe(true));

			expect(await testCtrl.sendTest()).toBe(true);
			expect(testCtrl.lastTestVia).toBe('web_push');
			expect(testCtrl.lastTestError).toBeNull();
			expect(sendTestPushMock).toHaveBeenCalledWith(testPushEndpoint);

			// Pruned/expired test push clears pushSubscribed, prunes local subscriptions list, and exposes server error detail
			sendTestPushMock.mockResolvedValueOnce({
				attempted: 1,
				delivered: 0,
				failed: 0,
				pruned: 1,
				lastError: 'Subscription expired on push relay (HTTP 410)'
			});
			expect(await testCtrl.sendTest()).toBe(false);
			expect(testCtrl.pushSubscribed).toBe(false);
			expect(testCtrl.currentEndpointHash).toBeNull();
			expect(testCtrl.subscriptions).toHaveLength(0);
			expect(testCtrl.lastTestError).toContain('HTTP 410');
			expect(testUnsub).toHaveBeenCalledTimes(1);

			// Missing local PushSubscription fails cleanly without fanning out {} to other devices
			testCtrl.pushSubscribed = true;
			sendTestPushMock.mockClear();
			currentSub = null;
			expect(await testCtrl.sendTest()).toBe(false);
			expect(sendTestPushMock).not.toHaveBeenCalled();
			expect(testCtrl.pushSubscribed).toBe(false);
			expect(testCtrl.lastTestError).toContain('no longer has an active Web Push subscription');

			// 404 ProblemDetails clears pushSubscribed and 429 surfaces server detail
			currentSub = {
				endpoint: testPushEndpoint,
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: testUnsub
			} as unknown as PushSubscription;
			const structuredTransport = createFakeWebPushTransport({
				getConfig: testTransport.getConfig,
				sendTestPush: vi
					.fn()
					.mockResolvedValueOnce({ data: null, status: 429, errorDetail: 'Too many outbound probe requests' })
					.mockResolvedValueOnce({ data: null, status: 404, errorDetail: 'Not found' })
			});
			const structuredCtrl = new BrowserNotificationsController({ webPushApi: structuredTransport });
			structuredCtrl.bindAccount('acc-test-structured');
			await vi.waitFor(() => expect(structuredCtrl.pushSubscribed).toBe(true));

			expect(await structuredCtrl.sendTest()).toBe(false);
			expect(structuredCtrl.pushSubscribed).toBe(true);
			expect(structuredCtrl.subscriptions).toHaveLength(1);
			expect(structuredCtrl.lastTestError).toBe('Too many outbound probe requests');

			expect(await structuredCtrl.sendTest()).toBe(false);
			expect(structuredCtrl.pushSubscribed).toBe(false);
			expect(structuredCtrl.currentEndpointHash).toBeNull();
			expect(structuredCtrl.subscriptions).toHaveLength(0);
			expect(structuredCtrl.lastTestError).toContain('no longer registered for Web Push');
			structuredCtrl.reset();
			testCtrl.reset();

			// Cold load coalescing: refreshServerConfig() called while bindAccount()'s initial
			// autoSubscribe sync is still in flight reuses it instead of cancelling autoSubscribe
			// or firing a duplicate getConfig().
			localStorage.setItem('miru-browser-notifications:acc-cold', 'true');
			currentSub = null;
			let resolveColdConfig!: (val: {
				enabled: boolean;
				vapidPublicKey: string;
				subscriptions: Array<{
					id: string;
					endpointHash: string;
					userAgent: string | null;
					createdAtMs: number;
					updatedAtMs: number;
					lastSuccessAtMs: number | null;
				}>;
			}) => void;
			const coldConfigPromise = new Promise<Parameters<typeof resolveColdConfig>[0]>((resolve) => {
				resolveColdConfig = resolve;
			});
			const coldTransport = createFakeWebPushTransport({
				getConfig: vi.fn(() => coldConfigPromise)
			});
			const coldCtrl = new BrowserNotificationsController({ webPushApi: coldTransport });
			coldCtrl.bindAccount('acc-cold');
			const refreshPromise = coldCtrl.refreshServerConfig();
			expect(coldTransport.getConfig).toHaveBeenCalledTimes(1);
			resolveColdConfig({
				enabled: true,
				vapidPublicKey: vapidB64,
				subscriptions: []
			});
			await refreshPromise;
			expect(coldTransport.getConfig).toHaveBeenCalledTimes(1);
			expect(coldTransport.subscribe).toHaveBeenCalledTimes(1);
			expect(coldCtrl.pushSubscribed).toBe(true);
			coldCtrl.reset();

			// Non-destructive sync when admin policy disables Web Push (ADR-007 §5.2):
			// even with localStorage cleared, existing PushSubscription is preserved and
			// subscriptions list + disabledReason remain populated for device management.
			localStorage.clear();
			const policyPausedUnsub = vi.fn(async () => true);
			const pausedEndpoint = 'https://push.example/paused-device';
			const pausedDigest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(pausedEndpoint));
			const pausedHash = Array.from(new Uint8Array(pausedDigest), (b) => b.toString(16).padStart(2, '0')).join('');
			currentSub = {
				endpoint: pausedEndpoint,
				options: { userVisibleOnly: true, applicationServerKey: sampleVapidBytes.buffer },
				getKey: (name: PushEncryptionKeyName) => (name === 'p256dh' ? p256dhBytes.buffer : authBytes.buffer),
				unsubscribe: policyPausedUnsub
			} as unknown as PushSubscription;
			const pausedTransport = createFakeWebPushTransport({
				getConfig: vi.fn(async () => ({
					enabled: false,
					vapidPublicKey: null,
					disabledReason: 'admin_policy_disabled' as const,
					subscriptions: [
						{
							id: 'sub-paused-self',
							endpointHash: pausedHash,
							userAgent: 'Mozilla/5.0 (iPhone; CPU iPhone OS 18_2 like Mac OS X) Safari/604.1',
							createdAtMs: 1_000,
							updatedAtMs: 1_000,
							lastSuccessAtMs: 2_000
						},
						{
							id: 'sub-paused-remote',
							endpointHash: 'remote-hash-abc',
							userAgent: 'Mozilla/5.0 (X11; Linux x86_64) Chrome/131.0.0.0 Safari/537.36',
							createdAtMs: 1_000,
							updatedAtMs: 1_000,
							lastSuccessAtMs: null
						}
					]
				})),
				deleteSubscription: vi.fn(async () => ({ ok: true, status: 204, errorDetail: null }))
			});
			const pausedCtrl = new BrowserNotificationsController({ webPushApi: pausedTransport });
			pausedCtrl.bindAccount('acc-paused');
			await vi.waitFor(() => expect(pausedCtrl.disabledReason).toBe('admin_policy_disabled'));
			expect(pausedCtrl.subscriptions).toHaveLength(2);
			expect(pausedCtrl.currentEndpointHash).toBe(pausedHash);
			expect(pausedCtrl.pushSubscribed).toBe(false);
			expect(policyPausedUnsub).not.toHaveBeenCalled();

			// Removing a remote device deletes from server and list without unsubscribing locally.
			const remoteRes = await pausedCtrl.removeSubscription('sub-paused-remote');
			expect(remoteRes.ok).toBe(true);
			expect(pausedTransport.deleteSubscription).toHaveBeenCalledWith('sub-paused-remote');
			expect(pausedCtrl.subscriptions.map((s) => s.id)).toEqual(['sub-paused-self']);
			expect(policyPausedUnsub).not.toHaveBeenCalled();

			// Removing the current device also unsubscribes locally and clears state.
			pausedCtrl.enabled = true;
			pausedCtrl.pushSubscribed = true;
			const selfRes = await pausedCtrl.removeSubscription('sub-paused-self');
			expect(selfRes.ok).toBe(true);
			expect(pausedCtrl.subscriptions).toHaveLength(0);
			expect(pausedCtrl.currentEndpointHash).toBeNull();
			expect(pausedCtrl.pushSubscribed).toBe(false);
			expect(pausedCtrl.enabled).toBe(false);
			expect(policyPausedUnsub).toHaveBeenCalledTimes(1);
			pausedCtrl.reset();
		} finally {
			if (originalPushManager === undefined) {
				delete (window as unknown as Record<string, unknown>).PushManager;
			} else {
				Object.defineProperty(window, 'PushManager', {
					configurable: true,
					writable: true,
					value: originalPushManager
				});
			}
			if (originalSw) {
				Object.defineProperty(navigator, 'serviceWorker', originalSw);
			} else {
				delete (navigator as unknown as Record<string, unknown>).serviceWorker;
			}
		}
	});

	it('rolls back locally created PushSubscription and records lastPushSyncError on 503 subscribe, and preserves subscriptions on 503 unsubscribe', async () => {
		const originalPushManager = (window as unknown as Record<string, unknown>).PushManager;
		const originalSw = Object.getOwnPropertyDescriptor(navigator, 'serviceWorker');
		try {
			(window as unknown as Record<string, unknown>).PushManager = function PushManager() {};
			const createdUnsub = vi.fn(async () => true);
			const keyBytes = new Uint8Array(65);
			keyBytes[0] = 4;
			const authBytes = new Uint8Array(16);
			const p256dhBytes = new Uint8Array(65);
			const fakeSub = {
				endpoint: 'https://push.example.test/sub-503',
				options: { applicationServerKey: keyBytes.buffer },
				getKey: (name: string) => (name === 'auth' ? authBytes.buffer : p256dhBytes.buffer),
				unsubscribe: createdUnsub
			};
			let currentSub: typeof fakeSub | null = null;
			const swReg = {
				active: {},
				pushManager: {
					getSubscription: vi.fn(async () => currentSub),
					subscribe: vi.fn(async () => {
						currentSub = fakeSub;
						return fakeSub;
					})
				}
			};
			Object.defineProperty(navigator, 'serviceWorker', {
				configurable: true,
				value: {
					getRegistration: vi.fn(async () => swReg),
					ready: Promise.resolve(swReg)
				}
			});
			MockNotification.permission = 'granted';

			const vapidKey = btoa(String.fromCharCode(...keyBytes))
				.replace(/\+/g, '-')
				.replace(/\//g, '_')
				.replace(/=+$/, '');
			const transport = createFakeWebPushTransport({
				getConfig: vi.fn(async () => ({
					enabled: true,
					vapidPublicKey: vapidKey,
					disabledReason: null,
					subscriptions: []
				})),
				subscribe: vi.fn(async () => ({ ok: false, status: 503, errorDetail: 'Standby follower' })),
				unsubscribe: vi.fn(async () => ({ ok: false, status: 503, errorDetail: 'Standby follower' }))
			});

			const ctrl = new BrowserNotificationsController({ webPushApi: transport });
			ctrl.bindAccount('acc-503');
			await vi.waitFor(() => expect(ctrl.serverPushEnabled).toBe(true));

			await ctrl.setEnabled(true);
			expect(ctrl.pushSubscribed).toBe(false);
			expect(ctrl.lastPushSyncError).toContain('standby node hands off');
			expect(createdUnsub).toHaveBeenCalledTimes(1);

			// Now simulate existing subscription when toggling OFF with 503 server error:
			currentSub = fakeSub;
			const digest = await crypto.subtle.digest(
				'SHA-256',
				new TextEncoder().encode(fakeSub.endpoint)
			);
			const subHash = Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('');
			ctrl.subscriptions = [
				{
					id: 'sub-row-1',
					endpointHash: subHash,
					userAgent: null,
					createdAtMs: 1_000,
					updatedAtMs: 1_000,
					lastSuccessAtMs: null
				}
			];
			ctrl.currentEndpointHash = subHash;

			await ctrl.setEnabled(false);
			expect(ctrl.lastPushSyncError).toContain('standby node hands off');
			// Server delete failed, so local list stays truthful instead of silently dropping the row.
			expect(ctrl.subscriptions.map((s) => s.id)).toEqual(['sub-row-1']);
			ctrl.reset();
		} finally {
			if (originalPushManager === undefined) {
				delete (window as unknown as Record<string, unknown>).PushManager;
			} else {
				Object.defineProperty(window, 'PushManager', {
					configurable: true,
					writable: true,
					value: originalPushManager
				});
			}
			if (originalSw) {
				Object.defineProperty(navigator, 'serviceWorker', originalSw);
			} else {
				delete (navigator as unknown as Record<string, unknown>).serviceWorker;
			}
		}
	});
});
