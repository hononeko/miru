export type BrowserNotificationPermissionState = NotificationPermission | 'unsupported';

export interface BackgroundAlertPayload {
	id: string;
	title: string;
	detail?: string | null;
	actionHref?: string | null;
}

const STORAGE_KEY_PREFIX = 'miru-browser-notifications:';
const CHANNEL_NAME = 'miru-notifications';
const PEER_VISIBILITY_STALE_MS = 120_000;
const CLAIM_EXPIRY_MS = 30_000;
const DISPATCH_SETTLE_DELAY_MS = 35;

type ChannelMessage =
	| { type: 'visibility'; tabId: string; visible: boolean; atMs: number }
	| { type: 'ping-visible'; tabId: string }
	| { type: 'os-claim'; tabId: string; notificationId: string; atMs: number };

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

/**
 * Device-local controller for optional browser OS notifications when all Miru tabs are hidden.
 * Coordinates across same-origin tabs via `BroadcastChannel` so OS banners never double-fire or
 * interrupt a user actively viewing Miru in another tab, and prefers `ServiceWorkerRegistration.showNotification`
 * for Android Chrome PWA compatibility with fallback to `new Notification(...)`.
 */
export class BrowserNotificationsController {
	accountId = $state<string | null>(null);
	enabled = $state(false);
	permission = $state<BrowserNotificationPermissionState>(readPermissionState());
	requesting = $state(false);

	readonly supported = $derived(this.permission !== 'unsupported');
	readonly active = $derived(this.enabled && this.permission === 'granted');

	private readonly tabId = generateTabId();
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

	setNavigateHandler(handler: ((href: string) => void) | null): void {
		this.navigateHandler = handler;
	}

	bindAccount(accountId: string | null): void {
		const normalized = accountId?.trim() || null;
		this.accountId = normalized;
		this.refreshPermission();
		const stored = readOptInForAccount(normalized);
		this.enabled = stored && this.permission === 'granted';
		if (normalized) {
			this.attachLifecycle();
		}
	}

	refreshPermission(): BrowserNotificationPermissionState {
		const next = readPermissionState();
		this.permission = next;
		if (next !== 'granted' && this.enabled) {
			this.enabled = false;
			writeOptInForAccount(this.accountId, false);
		}
		return next;
	}

	/**
	 * Enables or disables background OS notifications on this device. Must be called inside a
	 * direct user gesture when browser permission is still `'default'`.
	 */
	async setEnabled(next: boolean): Promise<{ enabled: boolean; permission: BrowserNotificationPermissionState }> {
		const currentPermission = this.refreshPermission();
		if (!next) {
			this.enabled = false;
			writeOptInForAccount(this.accountId, false);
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
	 * Dispatches a browser OS notification when the user opted in, the current tab is hidden,
	 * and no sibling Miru tab is currently visible.
	 */
	async notifyIfBackgrounded(payload: BackgroundAlertPayload): Promise<boolean> {
		if (!this.active || typeof document === 'undefined') return false;
		if (this.isDocumentVisible()) return false;
		if (this.hasVisiblePeerTab()) return false;
		if (!this.claimNotification(payload.id)) return false;

		// Give peer tabs a brief tick to report visibility or a lower-ID simultaneous claim before firing.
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

	/** Sends a test OS notification directly in response to a Settings button click. */
	async sendTest(): Promise<boolean> {
		this.refreshPermission();
		if (this.permission !== 'granted') return false;
		return this.dispatchOsNotification({
			id: 'miru-test-notification',
			title: 'Miru background notifications active',
			detail: 'Completed background tasks will appear here when Miru is in a hidden tab.',
			actionHref: '/settings#preferences'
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

		if (this.openTags.size === 0) return;
		const tags = Array.from(this.openTags);
		this.openTags.clear();
		if (typeof navigator !== 'undefined' && 'serviceWorker' in navigator) {
			void navigator.serviceWorker
				.getRegistration()
				.then(async (reg) => {
					if (!reg || typeof reg.getNotifications !== 'function') return;
					for (const tag of tags) {
						const list = await reg.getNotifications({ tag });
						for (const item of list) item.close();
					}
				})
				.catch(() => {});
		}
	}

	reset(): void {
		this.clearOpenNotifications();
		this.detachLifecycle();
		this.accountId = null;
		this.enabled = false;
		this.requesting = false;
		this.permission = readPermissionState();
		this.peerVisibleTabs.clear();
		this.claimedNotificationWinners.clear();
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
			badge: '/icon-192.png',
			tag: payload.id,
			data: safeHref ? { href: safeHref } : undefined
		};

		// Prefer active service worker registration (required on Android Chrome PWAs and clean on desktop).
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
