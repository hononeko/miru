import { api } from '$api/client';
import type {
	SubscribeWebPushRequest,
	TestWebPushResponse,
	WebPushConfigResponse,
	WebPushDisabledReason,
	WebPushSubscriptionDto
} from '$api/types';
import { capabilitiesStore } from '$stores/capabilities.svelte';

export type BrowserNotificationPermissionState = NotificationPermission | 'unsupported';

export interface BackgroundAlertPayload {
	id: string;
	title: string;
	detail?: string | null;
	actionHref?: string | null;
	/** True when originated from SSE `user_notification` (already pushed via Web Push when subscribed). */
	fromServer?: boolean;
}

export interface WebPushTestApiResult {
	data: TestWebPushResponse | null;
	status: number;
	errorDetail?: string | null;
}

export interface WebPushMutationResult {
	ok: boolean;
	status: number;
	errorDetail?: string | null;
}

export interface WebPushApiTransport {
	getConfig: () => Promise<WebPushConfigResponse | null>;
	subscribe: (body: SubscribeWebPushRequest) => Promise<boolean | WebPushMutationResult>;
	unsubscribe: (endpoint: string) => Promise<boolean | WebPushMutationResult>;
	deleteSubscription?: (id: string) => Promise<WebPushMutationResult>;
	sendTestPush?: (endpoint?: string) => Promise<TestWebPushResponse | WebPushTestApiResult | null>;
}

function normalizeMutationResult(raw: boolean | WebPushMutationResult): WebPushMutationResult {
	if (typeof raw === 'boolean') {
		return { ok: raw, status: raw ? 200 : 0, errorDetail: null };
	}
	return raw;
}

function formatPushSyncError(action: 'register' | 'unregister', result: WebPushMutationResult): string {
	if (result.status === 503) {
		return action === 'register'
			? 'Web Push registration is temporarily unavailable while a standby node hands off. Hidden-tab alerts still work while Miru is open.'
			: 'Could not remove this device from the server while a standby node hands off. Try again in a moment.';
	}
	if (result.errorDetail) {
		return result.errorDetail;
	}
	return action === 'register'
		? 'Could not register Web Push for closed-app alerts. Hidden-tab alerts still work while Miru is open.'
		: 'Could not remove this device’s Web Push subscription from the server.';
}

function extractProblemDetail(error: unknown): string | null {
	const problem = error as { detail?: unknown; title?: unknown } | undefined;
	if (typeof problem?.detail === 'string' && problem.detail.trim()) {
		return problem.detail.trim();
	}
	if (typeof problem?.title === 'string' && problem.title.trim()) {
		return problem.title.trim();
	}
	return null;
}

const DEFAULT_WEB_PUSH_TRANSPORT: WebPushApiTransport = {
	async getConfig() {
		const res = await api.GET('/api/v1/auth/me/push-subscriptions');
		return res.data ?? null;
	},
	async subscribe(body) {
		const res = await api.POST('/api/v1/auth/me/push-subscriptions', { body });
		return {
			ok: Boolean(res.data && res.response.ok),
			status: res.response.status,
			errorDetail: extractProblemDetail(res.error)
		};
	},
	async unsubscribe(endpoint) {
		const res = await api.POST('/api/v1/auth/me/push-subscriptions/unsubscribe', {
			body: { endpoint }
		});
		return {
			ok: res.response.ok,
			status: res.response.status,
			errorDetail: extractProblemDetail(res.error)
		};
	},
	async deleteSubscription(id) {
		const res = await api.DELETE('/api/v1/auth/me/push-subscriptions/{id}', {
			params: { path: { id } }
		});
		return {
			ok: res.response.ok,
			status: res.response.status,
			errorDetail: extractProblemDetail(res.error)
		};
	},
	async sendTestPush(endpoint) {
		const res = await api.POST('/api/v1/auth/me/push-subscriptions/test', {
			body: endpoint ? { endpoint } : {}
		});
		return {
			data: res.data ?? null,
			status: res.response.status,
			errorDetail: extractProblemDetail(res.error)
		};
	}
};

const STORAGE_KEY_PREFIX = 'miru-browser-notifications:';
const CHANNEL_NAME = 'miru-notifications';
const PEER_VISIBILITY_STALE_MS = 120_000;
const CLAIM_EXPIRY_MS = 30_000;
const DISPATCH_SETTLE_DELAY_MS = 35;
const SW_READY_TIMEOUT_MS = 2_500;
const SIGN_OUT_UNSUBSCRIBE_TIMEOUT_MS = 1_500;
const VISIBILITY_REFRESH_MIN_INTERVAL_MS = 60_000;

type ChannelMessage =
	| { type: 'visibility'; tabId: string; visible: boolean; atMs: number }
	| { type: 'ping-visible'; tabId: string }
	| { type: 'os-claim'; tabId: string; notificationId: string; atMs: number }
	| { type: 'push-config-changed'; tabId: string; atMs: number };

function getLocalStorage(): Storage | null {
	if (typeof window === 'undefined') return null;
	try {
		const ls = window.localStorage;
		if (!ls || typeof ls.getItem !== 'function' || typeof ls.setItem !== 'function') return null;
		return ls;
	} catch {
		return null;
	}
}

function readPermissionState(): BrowserNotificationPermissionState {
	if (typeof window === 'undefined' || typeof Notification === 'undefined') {
		return 'unsupported';
	}
	return Notification.permission;
}

function isPushManagerSupported(): boolean {
	return (
		typeof window !== 'undefined' &&
		typeof navigator !== 'undefined' &&
		'serviceWorker' in navigator &&
		'PushManager' in window
	);
}

function detectIosNonStandalone(): boolean {
	if (typeof window === 'undefined' || typeof navigator === 'undefined') return false;
	const ua = navigator.userAgent ?? '';
	const isIos =
		/iPad|iPhone|iPod/i.test(ua) ||
		(navigator.platform === 'MacIntel' && (navigator.maxTouchPoints ?? 0) > 1);
	if (!isIos) return false;
	const standaloneMatch =
		typeof window.matchMedia === 'function' && window.matchMedia('(display-mode: standalone)').matches;
	const navStandalone = (navigator as Navigator & { standalone?: boolean }).standalone === true;
	return !standaloneMatch && !navStandalone;
}

export function urlBase64ToUint8Array(base64Url: string): Uint8Array<ArrayBuffer> {
	const padding = '='.repeat((4 - (base64Url.length % 4)) % 4);
	const base64 = (base64Url + padding).replace(/-/g, '+').replace(/_/g, '/');
	const raw = atob(base64);
	const buffer = new ArrayBuffer(raw.length);
	const out = new Uint8Array(buffer);
	for (let i = 0; i < raw.length; i++) {
		out[i] = raw.charCodeAt(i);
	}
	return out;
}

export function bytesToBase64Url(bytes: ArrayBuffer | Uint8Array): string {
	const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
	let binary = '';
	for (let i = 0; i < arr.length; i++) {
		binary += String.fromCharCode(arr[i]);
	}
	return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function storageKeyFor(accountId: string): string {
	return `${STORAGE_KEY_PREFIX}${accountId}`;
}

function readOptInForAccount(accountId: string | null): boolean {
	if (!accountId) return false;
	const storage = getLocalStorage();
	if (!storage) return false;
	try {
		return storage.getItem(storageKeyFor(accountId)) === 'true';
	} catch {
		return false;
	}
}

function writeOptInForAccount(accountId: string | null, enabled: boolean): void {
	if (!accountId) return;
	const storage = getLocalStorage();
	if (!storage) return;
	try {
		if (enabled) {
			storage.setItem(storageKeyFor(accountId), 'true');
		} else {
			storage.removeItem(storageKeyFor(accountId));
		}
	} catch {
		// Ignore private-mode / quota failures
	}
}

function generateTabId(): string {
	if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
		return crypto.randomUUID();
	}
	return `tab-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
}

function isSafeRelativeHref(href: string | null | undefined): href is string {
	if (!href) return false;
	return (
		href.startsWith('/') &&
		!href.startsWith('//') &&
		!href.startsWith('/\\') &&
		!/[\s\u0000-\u001f\u007f\\]/.test(href)
	);
}

function extractSubscriptionKeys(sub: PushSubscription): { p256dh: string; auth: string } | null {
	const p256dhRaw = sub.getKey?.('p256dh');
	const authRaw = sub.getKey?.('auth');
	if (!p256dhRaw || !authRaw) return null;
	return {
		p256dh: bytesToBase64Url(p256dhRaw),
		auth: bytesToBase64Url(authRaw)
	};
}

function sameApplicationServerKey(sub: PushSubscription, expectedVapidKey: string): boolean {
	const existingKey = sub.options?.applicationServerKey;
	if (!existingKey) return true;
	return bytesToBase64Url(existingKey) === expectedVapidKey;
}

async function sha256Hex(value: string): Promise<string | null> {
	if (typeof crypto === 'undefined' || !crypto.subtle) return null;
	try {
		const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(value));
		return Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, '0')).join('');
	} catch {
		return null;
	}
}

export interface BrowserNotificationsControllerOptions {
	webPushApi?: WebPushApiTransport;
	swReadyTimeoutMs?: number;
}

/**
 * Device-local controller for optional browser OS notifications & Web Push (VAPID) subscriptions.
 * Coordinates across same-origin tabs via `BroadcastChannel` so open-tab OS banners never
 * double-fire, and manages `PushManager` subscriptions so installed mobile PWAs receive alerts
 * even when closed or OS-suspended.
 */
export class BrowserNotificationsController {
	accountId = $state<string | null>(null);
	enabled = $state(false);
	permission = $state<BrowserNotificationPermissionState>(readPermissionState());
	requesting = $state(false);
	pushSupported = $state(isPushManagerSupported());
	serverPushEnabled = $state(false);
	pushSubscribed = $state(false);
	disabledReason = $state<WebPushDisabledReason | null>(null);
	subscriptions = $state<WebPushSubscriptionDto[]>([]);
	currentEndpointHash = $state<string | null>(null);
	isIosNonStandalone = $state(detectIosNonStandalone());
	sendingTest = $state(false);
	lastTestVia = $state<'web_push' | 'local' | null>(null);
	lastTestError = $state<string | null>(null);
	lastPushSyncError = $state<string | null>(null);

	readonly supported = $derived(this.permission !== 'unsupported');
	readonly active = $derived(this.enabled && this.permission === 'granted');

	private readonly webPushApi: WebPushApiTransport;
	private readonly swReadyTimeoutMs: number;
	private readonly tabId = generateTabId();
	private vapidPublicKey: string | null = null;
	private syncSeq = 0;
	private opSeq = 0;
	private inFlightSyncAccountId: string | null = null;
	private inFlightSyncPromise: Promise<void> | null = null;
	private serverPushSyncedAccountId: string | null = null;
	private lastServerPushSyncedAtMs = 0;
	private channel: BroadcastChannel | null = null;
	private peerVisibleTabs = new Map<string, number>();
	private claimedNotificationWinners = new Map<string, { tabId: string; atMs: number }>();
	private activeNotifications = new Map<string, Notification>();
	private openTags = new Set<string>();
	private navigateHandler: ((href: string) => void) | null = null;
	private lifecycleAttached = false;
	private visibilityListener: (() => void) | null = null;
	private focusListener: (() => void) | null = null;
	private unloadListener: (() => void) | null = null;
	private storageListener: ((event: StorageEvent) => void) | null = null;

	constructor(options: BrowserNotificationsControllerOptions = {}) {
		this.webPushApi = options.webPushApi ?? DEFAULT_WEB_PUSH_TRANSPORT;
		this.swReadyTimeoutMs = options.swReadyTimeoutMs ?? SW_READY_TIMEOUT_MS;
	}

	setNavigateHandler(handler: ((href: string) => void) | null): void {
		this.navigateHandler = handler;
	}

	bindAccount(accountId: string | null, options: { syncServerPush?: boolean } = {}): void {
		const normalized = accountId?.trim() || null;
		const changed = this.accountId !== normalized;
		if (changed) {
			this.syncSeq++;
			this.opSeq++;
			this.inFlightSyncAccountId = null;
			this.inFlightSyncPromise = null;
			this.serverPushSyncedAccountId = null;
			this.clearOpenNotifications();
		}
		this.accountId = normalized;
		this.pushSupported = isPushManagerSupported();
		this.isIosNonStandalone = detectIosNonStandalone();
		this.refreshPermission();
		const stored = readOptInForAccount(normalized);
		this.enabled = stored && this.permission === 'granted';
		if (changed) {
			this.serverPushEnabled = false;
			this.vapidPublicKey = null;
			this.pushSubscribed = false;
			this.disabledReason = null;
			this.subscriptions = [];
			this.currentEndpointHash = null;
		}
		if (normalized) {
			this.attachLifecycle();
			if (changed && options.syncServerPush !== false) {
				this.serverPushSyncedAccountId = normalized;
				void this.syncServerPushConfig(normalized);
			}
		}
	}

	/**
	 * Triggers the initial server Web Push config sync for the currently bound account once
	 * deployment capabilities confirm notifications are enabled.
	 */
	syncServerPushForBoundAccount(): void {
		if (!this.accountId) return;
		if (this.serverPushSyncedAccountId === this.accountId) return;
		this.serverPushSyncedAccountId = this.accountId;
		void this.syncServerPushConfig(this.accountId);
	}

	refreshPermission(): BrowserNotificationPermissionState {
		const next = readPermissionState();
		this.permission = next;
		if (next !== 'granted' && this.enabled) {
			this.enabled = false;
			this.pushSubscribed = false;
			writeOptInForAccount(this.accountId, false);
		}
		return next;
	}

	/** Re-syncs server Web Push availability and registered devices without auto-subscribing. */
	async refreshServerConfig(): Promise<void> {
		if (!this.accountId) return;
		if (this.inFlightSyncPromise && this.inFlightSyncAccountId === this.accountId) {
			await this.inFlightSyncPromise;
			return;
		}
		await this.syncServerPushConfig(this.accountId, { autoSubscribe: false });
	}

	/**
	 * Deletes a registered Web Push device subscription by ID. When removing the active browser's
	 * subscription, also unsubscribes locally and clears the device opt-in state.
	 */
	async removeSubscription(subscriptionId: string): Promise<WebPushMutationResult> {
		if (!this.webPushApi.deleteSubscription) {
			return {
				ok: false,
				status: 500,
				errorDetail: 'Push device removal is not available in this session.'
			};
		}
		const expectedAccountId = this.accountId;
		const target = this.subscriptions.find((s) => s.id === subscriptionId) ?? null;
		let result: WebPushMutationResult;
		try {
			result = await this.webPushApi.deleteSubscription(subscriptionId);
		} catch {
			return {
				ok: false,
				status: 0,
				errorDetail: 'Failed to reach the Miru server to remove this device.'
			};
		}
		if (!result.ok || this.accountId !== expectedAccountId) {
			return result;
		}
		this.subscriptions = this.subscriptions.filter((s) => s.id !== subscriptionId);
		const removedCurrentDevice = Boolean(
			target && this.currentEndpointHash && target.endpointHash === this.currentEndpointHash
		);
		if (removedCurrentDevice) {
			this.syncSeq++;
			this.opSeq++;
			this.inFlightSyncAccountId = null;
			this.inFlightSyncPromise = null;
			this.pushSubscribed = false;
			this.currentEndpointHash = null;
			this.enabled = false;
			writeOptInForAccount(this.accountId, false);
			if (this.pushSupported) {
				const reg = await this.getActiveServiceWorkerRegistration();
				const existing = await reg?.pushManager?.getSubscription().catch(() => null);
				await existing?.unsubscribe().catch(() => false);
			}
		}
		return result;
	}

	/** Broadcasts to sibling same-origin tabs that server Web Push policy or device state changed. */
	notifyPushConfigChanged(): void {
		this.postMessage({ type: 'push-config-changed', tabId: this.tabId, atMs: Date.now() });
	}

	/**
	 * Enables or disables background OS notifications (and Web Push when supported by both the
	 * browser and server). Must be called inside a direct user gesture when permission is `'default'`.
	 */
	async setEnabled(next: boolean): Promise<{ enabled: boolean; permission: BrowserNotificationPermissionState }> {
		const currentPermission = this.refreshPermission();
		this.lastPushSyncError = null;
		if (!next) {
			this.syncSeq++;
			this.opSeq++;
			this.inFlightSyncAccountId = null;
			this.inFlightSyncPromise = null;
			this.enabled = false;
			writeOptInForAccount(this.accountId, false);
			await this.unsubscribeWebPush();
			this.notifyPushConfigChanged();
			return { enabled: false, permission: currentPermission };
		}
		if (currentPermission === 'unsupported' || currentPermission === 'denied') {
			this.enabled = false;
			writeOptInForAccount(this.accountId, false);
			return { enabled: false, permission: currentPermission };
		}
		if (currentPermission === 'granted') {
			this.enabled = true;
			writeOptInForAccount(this.accountId, true);
			this.attachLifecycle();
			await this.ensureWebPushSubscription();
			this.notifyPushConfigChanged();
			return { enabled: true, permission: 'granted' };
		}
		if (this.requesting) {
			return { enabled: this.enabled, permission: this.permission };
		}
		this.requesting = true;
		try {
			const granted = await Notification.requestPermission();
			this.permission = granted;
			const ok = granted === 'granted';
			this.enabled = ok;
			writeOptInForAccount(this.accountId, ok);
			if (ok) {
				this.attachLifecycle();
				await this.ensureWebPushSubscription();
				this.notifyPushConfigChanged();
			}
			return { enabled: ok, permission: granted };
		} catch {
			this.refreshPermission();
			this.enabled = false;
			writeOptInForAccount(this.accountId, false);
			return { enabled: false, permission: this.permission };
		} finally {
			this.requesting = false;
		}
	}

	/**
	 * Best-effort unsubscribes this device's Web Push subscription before the session cookie is
	 * invalidated on explicit logout so signed-out accounts stop receiving pushes on shared devices.
	 */
	async unsubscribeOnSignOut(): Promise<void> {
		this.syncSeq++;
		this.opSeq++;
		this.inFlightSyncAccountId = null;
		this.inFlightSyncPromise = null;
		if (!this.accountId || !this.pushSupported) return;
		const notifyServer = !capabilitiesStore.loaded || capabilitiesStore.notificationsEnabled;
		await Promise.race([
			this.unsubscribeWebPush(notifyServer),
			new Promise<void>((resolve) => setTimeout(resolve, SIGN_OUT_UNSUBSCRIBE_TIMEOUT_MS))
		]);
	}

	/**
	 * Dispatches a browser OS notification when the user opted in, the current tab is hidden,
	 * and no sibling Miru tab is currently visible. Skips duplicate local alerts for server-pushed
	 * notifications when this device has an active Web Push subscription (handled by the SW).
	 */
	async notifyIfBackgrounded(payload: BackgroundAlertPayload): Promise<boolean> {
		if (capabilitiesStore.loaded && !capabilitiesStore.notificationsEnabled) return false;
		if (!this.active || typeof document === 'undefined') return false;
		if (payload.fromServer && this.pushSubscribed) return false;
		if (this.isDocumentVisible()) return false;
		if (this.hasVisiblePeerTab()) return false;
		if (!this.claimNotification(payload.id)) return false;

		if (this.channel) {
			this.postMessage({ type: 'ping-visible', tabId: this.tabId });
			await new Promise((resolve) => setTimeout(resolve, DISPATCH_SETTLE_DELAY_MS));
			if (
				this.isDocumentVisible() ||
				this.hasVisiblePeerTab() ||
				this.claimedNotificationWinners.get(payload.id)?.tabId !== this.tabId
			) {
				return false;
			}
		}

		return this.dispatchOsNotification(payload);
	}

	/**
	 * Sends a test notification in response to a Settings button click. When Web Push is active on
	 * this device, exercises the real server-side VAPID push pipeline for this device's endpoint;
	 * otherwise dispatches a local browser notification.
	 */
	async sendTest(): Promise<boolean> {
		if (this.sendingTest) return false;
		this.lastTestVia = null;
		this.lastTestError = null;
		this.refreshPermission();
		if (this.permission !== 'granted') return false;

		if (this.pushSubscribed && this.webPushApi.sendTestPush) {
			this.lastTestVia = 'web_push';
			this.sendingTest = true;
			try {
				const reg = await this.getActiveServiceWorkerRegistration();
				const existing = await reg?.pushManager?.getSubscription().catch(() => null);
				if (!existing?.endpoint) {
					this.pushSubscribed = false;
					this.currentEndpointHash = null;
					this.lastTestError =
						'This browser no longer has an active Web Push subscription; toggle notifications off and back on.';
					return false;
				}
				const rawResult = await this.webPushApi.sendTestPush(existing.endpoint);
				const normalized: WebPushTestApiResult =
					rawResult && 'data' in rawResult
						? rawResult
						: { data: rawResult, status: rawResult ? 200 : 500, errorDetail: null };
				const result = normalized.data;
				if (result && result.delivered > 0) {
					return true;
				}
				if (normalized.status === 404) {
					this.pushSubscribed = false;
					const hash = (await sha256Hex(existing.endpoint)) ?? this.currentEndpointHash;
					this.pruneLocalSubscriptionByHash(hash);
					this.lastTestError =
						'This device is no longer registered for Web Push on Miru; toggle notifications off and back on.';
					return false;
				}
				if (result && result.pruned > 0) {
					this.pushSubscribed = false;
					const hash = (await sha256Hex(existing.endpoint)) ?? this.currentEndpointHash;
					this.pruneLocalSubscriptionByHash(hash);
					await existing.unsubscribe().catch(() => false);
				}
				this.lastTestError =
					result?.lastError ??
					normalized.errorDetail ??
					'Could not deliver a Web Push notification to this device.';
				return false;
			} catch {
				this.lastTestError = 'Failed to reach the Miru server to send a test Web Push.';
				return false;
			} finally {
				this.sendingTest = false;
			}
		}

		this.lastTestVia = 'local';
		return this.dispatchOsNotification({
			id: 'miru-test-notification',
			title: 'Miru background notifications active',
			detail: 'Alerts will appear here when Miru is in a hidden tab.',
			actionHref: '/settings#notifications'
		});
	}

	/** Closes any open OS notifications previously spawned by this tab when the user returns. */
	clearOpenNotifications(): void {
		for (const notification of this.activeNotifications.values()) {
			try {
				notification.close();
			} catch {
				// Ignore browser close errors
			}
		}
		this.activeNotifications.clear();

		const hadLocalTags = this.openTags.size > 0;
		const tags = Array.from(this.openTags);
		this.openTags.clear();
		if (!hadLocalTags && !this.active) return;

		if (typeof navigator !== 'undefined' && 'serviceWorker' in navigator) {
			void navigator.serviceWorker
				.getRegistration()
				.then(async (reg) => {
					if (!reg || typeof reg.getNotifications !== 'function') return;
					if (this.active) {
						// Close both tab-local and SW push-delivered notifications when the user returns.
						const all = await reg.getNotifications();
						for (const item of all) item.close();
						return;
					}
					for (const tag of tags) {
						const list = await reg.getNotifications({ tag });
						for (const item of list) item.close();
					}
				})
				.catch(() => {});
		}
	}

	reset(): void {
		this.syncSeq++;
		this.opSeq++;
		this.inFlightSyncAccountId = null;
		this.inFlightSyncPromise = null;
		this.serverPushSyncedAccountId = null;
		this.clearOpenNotifications();
		this.detachLifecycle();
		this.accountId = null;
		this.enabled = false;
		this.requesting = false;
		this.serverPushEnabled = false;
		this.vapidPublicKey = null;
		this.pushSubscribed = false;
		this.disabledReason = null;
		this.subscriptions = [];
		this.currentEndpointHash = null;
		this.sendingTest = false;
		this.lastTestVia = null;
		this.lastTestError = null;
		this.lastPushSyncError = null;
		this.lastServerPushSyncedAtMs = 0;
		this.permission = readPermissionState();
		this.peerVisibleTabs.clear();
		this.claimedNotificationWinners.clear();
	}

	private pruneLocalSubscriptionByHash(hash: string | null): void {
		if (!hash) return;
		this.subscriptions = this.subscriptions.filter((s) => s.endpointHash !== hash);
		if (this.currentEndpointHash === hash) {
			this.currentEndpointHash = null;
		}
	}

	private syncServerPushConfig(
		expectedAccountId: string,
		options: { autoSubscribe?: boolean } = {}
	): Promise<void> {
		const autoSubscribe = options.autoSubscribe ?? true;
		const seq = ++this.syncSeq;
		const run = (async () => {
			try {
				const config = await this.webPushApi.getConfig();
				if (seq !== this.syncSeq || this.accountId !== expectedAccountId) return;
				this.lastServerPushSyncedAtMs = Date.now();
				this.disabledReason = config?.disabledReason ?? null;
				this.subscriptions = Array.isArray(config?.subscriptions) ? [...config.subscriptions] : [];
				this.serverPushEnabled = Boolean(config?.enabled && config?.vapidPublicKey);
				this.vapidPublicKey = this.serverPushEnabled ? (config?.vapidPublicKey ?? null) : null;

				if (!this.pushSupported) {
					this.pushSubscribed = false;
					this.currentEndpointHash = null;
					return;
				}
				const reg = await this.getActiveServiceWorkerRegistration();
				if (seq !== this.syncSeq || this.accountId !== expectedAccountId) return;
				const existing = await reg?.pushManager?.getSubscription().catch(() => null);
				if (seq !== this.syncSeq || this.accountId !== expectedAccountId) return;

				const serverHashes = new Set(this.subscriptions.map((s) => s.endpointHash));
				const existingHash = existing ? await sha256Hex(existing.endpoint) : null;
				if (seq !== this.syncSeq || this.accountId !== expectedAccountId) return;
				this.currentEndpointHash = existingHash;
				const existingHashRegisteredOnServer = Boolean(
					existing && existingHash && serverHashes.has(existingHash)
				);
				const existingMatchesVapidKey = Boolean(
					this.vapidPublicKey && existing && sameApplicationServerKey(existing, this.vapidPublicKey)
				);
				const existingRegisteredOnServer = existingHashRegisteredOnServer && existingMatchesVapidKey;

				// Hydrate opt-in if this device's active PushSubscription is already registered for this
				// account on the server (e.g. after iOS Safari clears localStorage while keeping PushSubscription).
				if (
					!this.enabled &&
					existingRegisteredOnServer &&
					this.permission === 'granted' &&
					this.serverPushEnabled
				) {
					this.enabled = true;
					writeOptInForAccount(expectedAccountId, true);
				}

				if (this.active && this.serverPushEnabled && this.vapidPublicKey) {
					if (existingRegisteredOnServer) {
						this.pushSubscribed = true;
					} else if (autoSubscribe) {
						await this.ensureWebPushSubscription();
					}
				} else {
					this.pushSubscribed = false;
					// Never auto-unsubscribe a PushSubscription registered to the active account on the
					// server or while Web Push is paused by admin policy (so re-enabling preserves devices).
					if (
						existing &&
						!existingHashRegisteredOnServer &&
						config?.disabledReason !== 'admin_policy_disabled' &&
						!this.enabled &&
						Boolean(config?.enabled)
					) {
						await existing.unsubscribe().catch(() => false);
						this.currentEndpointHash = null;
					}
				}
			} catch {
				if (seq === this.syncSeq) {
					this.serverPushEnabled = false;
					this.vapidPublicKey = null;
					this.pushSubscribed = false;
					this.disabledReason = null;
				}
			} finally {
				if (seq === this.syncSeq && this.inFlightSyncAccountId === expectedAccountId) {
					this.inFlightSyncAccountId = null;
					this.inFlightSyncPromise = null;
				}
			}
		})();
		this.inFlightSyncAccountId = expectedAccountId;
		this.inFlightSyncPromise = run;
		return run;
	}

	private async ensureWebPushSubscription(): Promise<boolean> {
		const expectedAccountId = this.accountId;
		const opSeq = ++this.opSeq;
		const isCancelled = () =>
			this.accountId !== expectedAccountId || !this.active || this.opSeq !== opSeq;
		// Only roll back (unsubscribe) when notifications were actually disabled or account changed,
		// never when superseded by a newer active subscribe call sharing the same PushSubscription.
		const shouldRollBack = () => this.accountId !== expectedAccountId || !this.active;

		if (!expectedAccountId || !this.active || !this.pushSupported) {
			this.pushSubscribed = false;
			return false;
		}
		if (!this.serverPushEnabled || !this.vapidPublicKey) {
			await this.syncServerPushConfig(expectedAccountId, { autoSubscribe: false });
			if (isCancelled() || !this.serverPushEnabled || !this.vapidPublicKey) {
				this.pushSubscribed = false;
				return false;
			}
		}
		const reg = await this.getActiveServiceWorkerRegistration();
		if (isCancelled() || !reg?.pushManager) {
			this.pushSubscribed = false;
			return false;
		}
		try {
			let subscription = await reg.pushManager.getSubscription();
			let createdLocally = false;
			if (isCancelled()) return false;
			if (subscription && !sameApplicationServerKey(subscription, this.vapidPublicKey)) {
				await subscription.unsubscribe().catch(() => {});
				subscription = null;
			}
			if (isCancelled()) return false;
			if (!subscription) {
				subscription = await reg.pushManager.subscribe({
					userVisibleOnly: true,
					applicationServerKey: urlBase64ToUint8Array(this.vapidPublicKey)
				});
				createdLocally = true;
			}
			if (isCancelled()) {
				if (shouldRollBack()) {
					await subscription.unsubscribe().catch(() => {});
				}
				return false;
			}
			const keys = extractSubscriptionKeys(subscription);
			if (!keys) {
				this.pushSubscribed = false;
				return false;
			}
			const subResult = normalizeMutationResult(
				await this.webPushApi.subscribe({
					endpoint: subscription.endpoint,
					keys
				})
			);
			const ok = subResult.ok;
			if (isCancelled()) {
				if (shouldRollBack()) {
					if (ok) {
						await this.webPushApi.unsubscribe(subscription.endpoint).catch(() => false);
					}
					await subscription.unsubscribe().catch(() => false);
				}
				return false;
			}
			this.pushSubscribed = ok;
			if (ok) {
				this.lastPushSyncError = null;
				const hash = await sha256Hex(subscription.endpoint);
				if (!isCancelled()) {
					this.currentEndpointHash = hash;
				}
			} else {
				this.lastPushSyncError = formatPushSyncError('register', subResult);
				if (createdLocally) {
					await subscription.unsubscribe().catch(() => false);
				}
			}
			return ok;
		} catch {
			this.pushSubscribed = false;
			this.lastPushSyncError =
				'Could not register Web Push for closed-app alerts. Hidden-tab alerts still work while Miru is open.';
			return false;
		}
	}

	private async unsubscribeWebPush(notifyServer = true): Promise<void> {
		this.pushSubscribed = false;
		if (!this.pushSupported) return;
		const reg = await this.getActiveServiceWorkerRegistration();
		if (!reg?.pushManager) return;
		try {
			const existing = await reg.pushManager.getSubscription();
			if (!existing) return;
			const hash = await sha256Hex(existing.endpoint);
			let serverRemoved = !notifyServer;
			if (notifyServer) {
				try {
					const unsubResult = normalizeMutationResult(
						await this.webPushApi.unsubscribe(existing.endpoint)
					);
					serverRemoved = unsubResult.ok;
					if (!unsubResult.ok) {
						this.lastPushSyncError = formatPushSyncError('unregister', unsubResult);
					}
				} catch {
					serverRemoved = false;
					this.lastPushSyncError =
						'Could not remove this device’s Web Push subscription from the server.';
				}
			}
			await existing.unsubscribe().catch(() => false);
			if (serverRemoved) {
				this.pruneLocalSubscriptionByHash(hash);
			} else if (this.currentEndpointHash === hash) {
				this.currentEndpointHash = null;
			}
		} catch {
			// Best-effort cleanup
		}
	}

	private async refreshLocalPushSubscriptionState(expectedAccountId: string): Promise<void> {
		if (!this.pushSupported || !this.serverPushEnabled) return;
		const reg = await this.getActiveServiceWorkerRegistration();
		if (this.accountId !== expectedAccountId || !this.active) return;
		const existing = await reg?.pushManager?.getSubscription().catch(() => null);
		if (this.accountId !== expectedAccountId || !this.active) return;
		this.pushSubscribed = Boolean(
			existing && (!this.vapidPublicKey || sameApplicationServerKey(existing, this.vapidPublicKey))
		);
	}

	private async getActiveServiceWorkerRegistration(): Promise<ServiceWorkerRegistration | null> {
		if (typeof navigator === 'undefined' || !('serviceWorker' in navigator)) return null;
		try {
			const immediate = await navigator.serviceWorker.getRegistration();
			if (immediate?.active) return immediate;
			if (!navigator.serviceWorker.ready) return immediate ?? null;
			const ready = await Promise.race([
				navigator.serviceWorker.ready,
				new Promise<null>((resolve) => setTimeout(() => resolve(null), this.swReadyTimeoutMs))
			]);
			return ready?.active ? ready : null;
		} catch {
			return null;
		}
	}

	private attachLifecycle(): void {
		if (this.lifecycleAttached || typeof window === 'undefined' || typeof document === 'undefined') return;
		this.lifecycleAttached = true;

		if (typeof BroadcastChannel !== 'undefined') {
			try {
				const ch = new BroadcastChannel(CHANNEL_NAME);
				ch.onmessage = (event: MessageEvent<ChannelMessage>) => this.handleChannelMessage(event.data);
				this.channel = ch;
				this.broadcastVisibility();
			} catch {
				this.channel = null;
			}
		}

		const onVisibility = () => {
			this.refreshPermission();
			this.broadcastVisibility();
			if (document.visibilityState === 'visible') {
				this.clearOpenNotifications();
				if (
					this.accountId &&
					this.active &&
					(!capabilitiesStore.loaded || capabilitiesStore.notificationsEnabled) &&
					Date.now() - this.lastServerPushSyncedAtMs >= VISIBILITY_REFRESH_MIN_INTERVAL_MS
				) {
					void this.syncServerPushConfig(this.accountId, { autoSubscribe: false });
				}
			}
		};
		const onFocus = () => {
			this.refreshPermission();
			this.broadcastVisibility();
			this.clearOpenNotifications();
		};
		const onUnload = () => {
			this.postMessage({ type: 'visibility', tabId: this.tabId, visible: false, atMs: Date.now() });
		};
		const onStorage = (event: StorageEvent) => {
			if (!this.accountId) return;
			const expectedKey = storageKeyFor(this.accountId);
			if (event.key !== null && event.key !== expectedKey) return;
			this.refreshPermission();
			this.enabled = readOptInForAccount(this.accountId) && this.permission === 'granted';
			if (!this.enabled) {
				this.pushSubscribed = false;
			} else if (this.serverPushEnabled && this.pushSupported) {
				void this.refreshLocalPushSubscriptionState(this.accountId);
			}
		};

		document.addEventListener('visibilitychange', onVisibility);
		window.addEventListener('focus', onFocus);
		window.addEventListener('pagehide', onUnload);
		window.addEventListener('storage', onStorage);
		this.visibilityListener = onVisibility;
		this.focusListener = onFocus;
		this.unloadListener = onUnload;
		this.storageListener = onStorage;
	}

	private detachLifecycle(): void {
		if (!this.lifecycleAttached) return;
		this.lifecycleAttached = false;
		if (typeof document !== 'undefined' && this.visibilityListener) {
			document.removeEventListener('visibilitychange', this.visibilityListener);
			this.visibilityListener = null;
		}
		if (typeof window !== 'undefined' && this.focusListener) {
			window.removeEventListener('focus', this.focusListener);
			this.focusListener = null;
		}
		if (typeof window !== 'undefined' && this.unloadListener) {
			window.removeEventListener('pagehide', this.unloadListener);
			this.unloadListener = null;
		}
		if (typeof window !== 'undefined' && this.storageListener) {
			window.removeEventListener('storage', this.storageListener);
			this.storageListener = null;
		}
		if (this.channel) {
			try {
				this.postMessage({ type: 'visibility', tabId: this.tabId, visible: false, atMs: Date.now() });
				this.channel.close();
			} catch {
				// Ignore close errors
			}
			this.channel = null;
		}
	}

	private handleChannelMessage(msg: ChannelMessage | null | undefined): void {
		if (!msg || typeof msg !== 'object' || msg.tabId === this.tabId) return;
		const nowMs = Date.now();
		if (msg.type === 'visibility') {
			if (msg.visible) {
				this.peerVisibleTabs.set(msg.tabId, nowMs);
			} else {
				this.peerVisibleTabs.delete(msg.tabId);
			}
			return;
		}
		if (msg.type === 'ping-visible') {
			if (typeof document !== 'undefined' && document.visibilityState === 'visible') {
				this.broadcastVisibility();
			}
			return;
		}
		if (msg.type === 'os-claim') {
			const existing = this.claimedNotificationWinners.get(msg.notificationId);
			if (!existing || msg.tabId < existing.tabId) {
				this.claimedNotificationWinners.set(msg.notificationId, { tabId: msg.tabId, atMs: nowMs });
			}
			return;
		}
		if (msg.type === 'push-config-changed') {
			if (
				this.accountId &&
				(!capabilitiesStore.loaded || capabilitiesStore.notificationsEnabled)
			) {
				void this.syncServerPushConfig(this.accountId, { autoSubscribe: false });
			}
		}
	}

	private broadcastVisibility(): void {
		if (typeof document === 'undefined') return;
		this.postMessage({
			type: 'visibility',
			tabId: this.tabId,
			visible: document.visibilityState === 'visible',
			atMs: Date.now()
		});
	}

	private postMessage(msg: ChannelMessage): void {
		try {
			this.channel?.postMessage(msg);
		} catch {
			// Ignore closed channel errors
		}
	}

	private isDocumentVisible(): boolean {
		return typeof document !== 'undefined' && document.visibilityState === 'visible';
	}

	private hasVisiblePeerTab(): boolean {
		const nowMs = Date.now();
		for (const [peerId, lastSeen] of this.peerVisibleTabs.entries()) {
			if (nowMs - lastSeen > PEER_VISIBILITY_STALE_MS) {
				this.peerVisibleTabs.delete(peerId);
			}
		}
		return this.peerVisibleTabs.size > 0;
	}

	private claimNotification(id: string): boolean {
		const nowMs = Date.now();
		for (const [key, claim] of this.claimedNotificationWinners.entries()) {
			if (nowMs - claim.atMs > CLAIM_EXPIRY_MS) {
				this.claimedNotificationWinners.delete(key);
			}
		}
		const existing = this.claimedNotificationWinners.get(id);
		if (existing && existing.tabId !== this.tabId) return false;
		this.claimedNotificationWinners.set(id, { tabId: this.tabId, atMs: nowMs });
		this.postMessage({ type: 'os-claim', tabId: this.tabId, notificationId: id, atMs: nowMs });
		return true;
	}

	private async dispatchOsNotification(payload: BackgroundAlertPayload): Promise<boolean> {
		const safeHref = isSafeRelativeHref(payload.actionHref) ? payload.actionHref : null;
		const options: NotificationOptions = {
			body: payload.detail ?? undefined,
			icon: '/icon-192.png',
			badge: '/badge-96.png',
			tag: payload.id,
			data: safeHref ? { href: safeHref } : undefined
		};

		if (typeof navigator !== 'undefined' && 'serviceWorker' in navigator) {
			try {
				const reg = await navigator.serviceWorker.getRegistration();
				if (reg?.active && typeof reg.showNotification === 'function') {
					await reg.showNotification(payload.title, options);
					this.openTags.add(payload.id);
					return true;
				}
			} catch {
				// Fall through to window.Notification
			}
		}

		if (typeof Notification === 'undefined') return false;
		try {
			const notification = new Notification(payload.title, options);
			this.activeNotifications.set(payload.id, notification);
			notification.onclick = () => {
				try {
					window.focus();
				} catch {
					// Ignore focus failures
				}
				if (safeHref) {
					this.navigateHandler?.(safeHref);
				}
				notification.close();
			};
			notification.onclose = () => {
				if (this.activeNotifications.get(payload.id) === notification) {
					this.activeNotifications.delete(payload.id);
				}
			};
			return true;
		} catch {
			return false;
		}
	}
}

export const browserNotificationsStore = new BrowserNotificationsController();
