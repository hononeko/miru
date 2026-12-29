import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { UserNotificationEventDto } from '$api/types';
import { BrowserNotificationsController } from '$lib/notifications/browserNotifications.svelte';
import {
	DEFAULT_ACTION_TOAST_DURATION_MS,
	DEFAULT_COMPACT_ACTION_TOAST_DURATION_MS,
	DEFAULT_COMPACT_TOAST_DURATION_MS,
	DEFAULT_TOAST_DURATION_MS,
	DEFAULT_WARNING_TOAST_DURATION_MS,
	MAX_RETAINED_TOASTS,
	ToastsStore
} from './toasts.svelte';

function setDocumentVisibility(state: DocumentVisibilityState): void {
	Object.defineProperty(document, 'visibilityState', {
		configurable: true,
		value: state
	});
	document.dispatchEvent(new Event('visibilitychange'));
}

describe('ToastsStore', () => {
	let nowMs: number;
	let browserNotifs: BrowserNotificationsController;
	let notifySpy: ReturnType<typeof vi.spyOn>;
	let invalidated: UserNotificationEventDto[];
	let store: ToastsStore;

	beforeEach(() => {
		vi.useFakeTimers();
		sessionStorage.clear();
		localStorage.clear();
		setDocumentVisibility('visible');
		nowMs = 10_000;
		browserNotifs = new BrowserNotificationsController();
		notifySpy = vi.spyOn(browserNotifs, 'notifyIfBackgrounded').mockResolvedValue(true);
		invalidated = [];
		store = new ToastsStore({
			browserNotifications: browserNotifs,
			invalidateOnServerNotification: (dto) => invalidated.push(dto),
			now: () => nowMs
		});
		store.bindAccount('acc-1');
	});

	afterEach(() => {
		store.reset();
		setDocumentVisibility('visible');
		vi.useRealTimers();
		vi.restoreAllMocks();
	});

	it('suppresses floating toasts when the user stays on the owning inline scope, but still fires background OS alerts when hidden', () => {
		const release = store.registerInlineScope('libraries:sync');

		// Staying on /libraries while visible suppresses the toast completely.
		const suppressed = store.push({
			tone: 'success',
			title: 'Libraries synced',
			detail: 'Synced 2 sections',
			inlineScope: 'libraries:sync'
		});
		expect(suppressed).toBeNull();
		expect(store.items).toHaveLength(0);
		expect(notifySpy).not.toHaveBeenCalled();

		// Staying on /libraries with the tab hidden suppresses the in-app popover but allows the OS alert.
		setDocumentVisibility('hidden');
		const hiddenSuppressed = store.push({
			id: 'sync-2',
			tone: 'success',
			title: 'Libraries synced',
			detail: 'Synced 2 sections',
			inlineScope: 'libraries:sync',
			action: { label: 'View libraries', href: '/libraries' }
		});
		expect(hiddenSuppressed).toBeNull();
		expect(store.items).toHaveLength(0);
		expect(notifySpy).toHaveBeenCalledWith({
			id: 'sync-2',
			title: 'Libraries synced',
			detail: 'Synced 2 sections',
			actionHref: '/libraries',
			fromServer: false
		});

		// Once the user navigates away, the toast shows normally.
		setDocumentVisibility('visible');
		release();
		const shown = store.push({
			tone: 'success',
			title: 'Libraries synced',
			inlineScope: 'libraries:sync'
		});
		expect(shown).not.toBeNull();
		expect(store.items).toHaveLength(1);
	});

	it('coalesces duplicate dedupeKey updates in place and respects tone default durations', () => {
		const first = store.push({
			tone: 'info',
			title: 'Sync started',
			dedupeKey: 'sync:all'
		});
		expect(first?.durationMs).toBe(DEFAULT_TOAST_DURATION_MS);

		const updated = store.push({
			tone: 'success',
			title: 'Libraries synced',
			dedupeKey: 'sync:all',
			action: { label: 'View libraries', href: '/libraries' }
		});
		expect(store.items).toHaveLength(1);
		expect(updated?.id).toBe(first?.id);
		expect(updated?.durationMs).toBe(DEFAULT_ACTION_TOAST_DURATION_MS);

		const warn = store.push({ tone: 'warning', title: 'Stream still playing' });
		expect(warn?.durationMs).toBe(DEFAULT_WARNING_TOAST_DURATION_MS);

		const err = store.push({ tone: 'error', title: 'Backup failed' });
		expect(err?.durationMs).toBeNull();

		vi.advanceTimersByTime(DEFAULT_WARNING_TOAST_DURATION_MS + 100);
		// Only the sticky error toast remains after auto-dismiss timers expire.
		expect(store.items.map((item) => item.title)).toEqual(['Backup failed']);
	});

	it('pauses countdown timers on interaction hover/focus and while the tab is hidden', () => {
		store.push({ tone: 'success', title: 'Task completed' });
		expect(store.items).toHaveLength(1);

		nowMs += 2_000;
		vi.advanceTimersByTime(2_000);
		store.pauseTimers();

		// Does not expire while hovered/focused.
		nowMs += 10_000;
		vi.advanceTimersByTime(10_000);
		expect(store.items).toHaveLength(1);

		store.resumeTimers();
		// Still ~3,000ms remaining.
		nowMs += 2_500;
		vi.advanceTimersByTime(2_500);
		expect(store.items).toHaveLength(1);

		// Switching tab to hidden pauses remaining time.
		setDocumentVisibility('hidden');
		nowMs += 10_000;
		vi.advanceTimersByTime(10_000);
		expect(store.items).toHaveLength(1);

		// Returning to visible resumes the final ~500ms.
		setDocumentVisibility('visible');
		nowMs += 600;
		vi.advanceTimersByTime(600);
		expect(store.items).toHaveLength(0);
	});

	it('deduplicates server SSE notifications across reloads, invalidates queries, and sanitizes unsafe hrefs', () => {
		const dto: UserNotificationEventDto = {
			id: 'boot-1',
			kind: 'backup_created',
			severity: 'success',
			title: 'Backup created',
			detail: 'miru.db.gz (12 MiB)',
			dedupeKey: 'admin:backup:create:b1',
			inlineScope: 'admin:backups',
			actionHref: '/admin#backups',
			actionLabel: 'View backups',
			createdAtMs: 12_000,
			channels: ['in_app', 'browser_push']
		};

		const pushed = store.ingestServerNotification(dto);
		expect(pushed?.title).toBe('Backup created');
		expect(pushed?.action).toEqual({ label: 'View backups', href: '/admin#backups' });
		expect(invalidated).toHaveLength(1);
		expect(store.latestPoliteAnnouncement).toBe('Backup created. miru.db.gz (12 MiB). Actions available.');

		// Duplicate delivery of the same ID is ignored.
		expect(store.ingestServerNotification(dto)).toBeNull();
		expect(store.items).toHaveLength(1);

		// Simulating a full reload: a fresh store bound to the same account remembers seen IDs.
		const reloaded = new ToastsStore({
			browserNotifications: browserNotifs,
			invalidateOnServerNotification: () => {}
		});
		reloaded.bindAccount('acc-1');
		expect(reloaded.ingestServerNotification(dto)).toBeNull();

		// Unsafe external href is stripped.
		const unsafeDto: UserNotificationEventDto = {
			id: 'boot-2',
			kind: 'backup_failed',
			severity: 'error',
			title: 'Backup failed',
			actionHref: 'https://evil.example',
			actionLabel: 'Bad link',
			createdAtMs: 13_000,
			channels: ['in_app', 'browser_push']
		};
		const unsafeToast = reloaded.ingestServerNotification(unsafeDto);
		expect(unsafeToast?.action).toBeNull();
		expect(reloaded.latestAssertiveAnnouncement).toBe('Backup failed');
		reloaded.reset();
	});

	it('moves coalesced dedupeKey updates to the end so hidden overflow toasts resurface', () => {
		store.push({ tone: 'info', title: 'First', dedupeKey: 'job:1', durationMs: null });
		store.push({ tone: 'info', title: 'Second', durationMs: null });
		store.push({ tone: 'info', title: 'Third', durationMs: null });
		store.push({ tone: 'info', title: 'Fourth', durationMs: null });

		store.push({ tone: 'success', title: 'First updated', dedupeKey: 'job:1', durationMs: null });
		expect(store.items.map((item) => item.title)).toEqual([
			'Second',
			'Third',
			'Fourth',
			'First updated'
		]);
	});

	it('evicts oldest non-error toast first when bursting past MAX_RETAINED_TOASTS', () => {
		store.push({ tone: 'error', title: 'Critical failure' });
		for (let i = 1; i <= MAX_RETAINED_TOASTS + 2; i++) {
			store.push({ tone: 'info', title: `Info ${i}` });
		}
		expect(store.items).toHaveLength(MAX_RETAINED_TOASTS);
		expect(store.items.some((item) => item.title === 'Critical failure')).toBe(true);
	});

	it('releases interaction pause when the last hovered toast is dismissed and clears toasts on account switch', () => {
		const hovered = store.push({ tone: 'success', title: 'Task finished' });
		store.pauseTimers();
		store.dismiss(hovered!.id);
		expect(store.items).toHaveLength(0);

		// Subsequent toasts must auto-dismiss normally even though pointerleave never fired after popover hide.
		store.push({ tone: 'info', title: 'Next notification' });
		nowMs += DEFAULT_TOAST_DURATION_MS + 100;
		vi.advanceTimersByTime(DEFAULT_TOAST_DURATION_MS + 100);
		expect(store.items).toHaveLength(0);

		// Switching accounts clears any lingering toasts from the previous account.
		store.push({ tone: 'error', title: 'Account 1 error' });
		expect(store.items).toHaveLength(1);
		store.bindAccount('acc-2');
		expect(store.items).toHaveLength(0);
	});

	it('honors server notification channels for toast-only, push-enabled, and non-in-app events', () => {
		setDocumentVisibility('hidden');

		const toastOnly = store.ingestServerNotification({
			id: 'ch-1',
			kind: 'backup_verified',
			severity: 'success',
			title: 'Backup verified',
			createdAtMs: 20_000,
			channels: ['in_app']
		});
		expect(toastOnly?.notifyInBackground).toBe(false);
		expect(store.items.map((item) => item.id)).toEqual(['ch-1']);
		expect(notifySpy).not.toHaveBeenCalled();

		const toastAndPush = store.ingestServerNotification({
			id: 'ch-2',
			kind: 'backup_created',
			severity: 'success',
			title: 'Backup created',
			actionHref: '/admin#backups',
			actionLabel: 'View backups',
			createdAtMs: 21_000,
			channels: ['in_app', 'browser_push']
		});
		expect(toastAndPush?.notifyInBackground).toBe(true);
		expect(notifySpy).toHaveBeenCalledWith({
			id: 'ch-2',
			title: 'Backup created',
			detail: null,
			actionHref: '/admin#backups',
			fromServer: true
		});

		const pushOnly = store.ingestServerNotification({
			id: 'ch-3',
			kind: 'backup_created',
			severity: 'success',
			title: 'Background only',
			createdAtMs: 22_000,
			channels: ['browser_push']
		});
		expect(pushOnly).toBeNull();
		expect(store.items.map((item) => item.id)).toEqual(['ch-1', 'ch-2']);
		expect(invalidated.map((ev) => ev.id)).toEqual(['ch-1', 'ch-2', 'ch-3']);

		// Missing channels (older backend during rolling update) preserves pre-channel defaults.
		const legacyPayload = {
			id: 'ch-4',
			kind: 'backup_created',
			severity: 'success',
			title: 'Legacy frame',
			createdAtMs: 23_000
		} as unknown as UserNotificationEventDto;
		const legacyToast = store.ingestServerNotification(legacyPayload);
		expect(legacyToast?.notifyInBackground).toBe(true);
		expect(notifySpy).toHaveBeenCalledTimes(2);
	});

	it('ingests media_request_received notifications with Review deep-link and invalidates request queries', () => {
		const reqToast = store.ingestServerNotification({
			id: 'req-notif-1',
			kind: 'media_request_received',
			severity: 'info',
			title: 'New request: Dune: Part Two (2024) · 4K',
			detail: 'Requested by Alice · Main Seerr · Needs approval',
			dedupeKey: 'media-request:req-123',
			actionHref: '/requests?request=req-123',
			actionLabel: 'Review',
			createdAtMs: 30_000,
			channels: ['in_app', 'browser_push']
		});

		expect(reqToast).not.toBeNull();
		expect(reqToast?.action).toEqual({
			label: 'Review',
			href: '/requests?request=req-123'
		});
		expect(reqToast?.notifyInBackground).toBe(true);
		expect(invalidated).toHaveLength(1);
		expect(invalidated[0].kind).toBe('media_request_received');
	});

	it('ingests media_request_failed and media_request_available notifications with expected actions and invalidation', () => {
		const failedToast = store.ingestServerNotification({
			id: 'req-fail-1',
			kind: 'media_request_failed',
			severity: 'warning',
			title: 'Request failed: Dune: Part Two (2024) · 4K',
			detail: 'Requested by Alice · Main Seerr · Indexer timeout',
			dedupeKey: 'media-request-failed:req-123',
			actionHref: '/requests?request=req-123',
			actionLabel: 'Review',
			createdAtMs: 31_000,
			channels: ['in_app', 'browser_push']
		});
		const availableToast = store.ingestServerNotification({
			id: 'req-avail-1',
			kind: 'media_request_available',
			severity: 'success',
			title: 'Now available: Dune: Part Two (2024)',
			detail: 'Ready to watch · Main Seerr',
			dedupeKey: 'media-request-available:req-123',
			actionHref: '/profile',
			actionLabel: 'View',
			createdAtMs: 32_000,
			channels: ['in_app', 'browser_push']
		});

		expect(failedToast?.action).toEqual({
			label: 'Review',
			href: '/requests?request=req-123'
		});
		expect(failedToast?.notifyInBackground).toBe(true);
		expect(availableToast?.action).toEqual({
			label: 'View',
			href: '/profile'
		});
		expect(availableToast?.notifyInBackground).toBe(true);
		expect(invalidated.map((n) => n.kind)).toEqual([
			'media_request_failed',
			'media_request_available'
		]);
	});

	it('supports compact variant durations, detail fallback, updateCount coalescing, and selective dedupeKey dismissal', () => {
		const saved = store.push({
			variant: 'compact',
			tone: 'success',
			title: 'Policy saved',
			dedupeKey: 'admin:policy',
			notifyInBackground: false
		});
		expect(saved?.variant).toBe('compact');
		expect(saved?.durationMs).toBe(DEFAULT_COMPACT_TOAST_DURATION_MS);
		expect(saved?.updateCount).toBe(1);
		expect(store.politeAnnouncementSeq).toBe(1);

		// Consecutive identical save increments updateCount and bumps politeAnnouncementSeq for SR re-announcement.
		const savedAgain = store.push({
			variant: 'compact',
			tone: 'success',
			title: 'Policy saved',
			dedupeKey: 'admin:policy',
			notifyInBackground: false
		});
		expect(savedAgain?.id).toBe(saved?.id);
		expect(savedAgain?.updateCount).toBe(2);
		expect(store.politeAnnouncementSeq).toBe(2);

		// Compact toast with action uses compact action duration and appends "Actions available." to SR text.
		const withUndo = store.push({
			variant: 'compact',
			tone: 'success',
			title: 'Saved',
			dedupeKey: 'prefs:appearance',
			action: { label: 'Undo', icon: 'undo', onclick: () => {} },
			notifyInBackground: false
		});
		expect(withUndo?.durationMs).toBe(DEFAULT_COMPACT_ACTION_TOAST_DURATION_MS);
		expect(withUndo?.action?.icon).toBe('undo');
		expect(store.latestPoliteAnnouncement).toBe('Saved. Actions available.');
		expect(
			store.hasActiveDedupeKey(
				'prefs:appearance',
				(item) => item.action?.label === 'Undo'
			)
		).toBe(true);

		// Compact variant with detail defensively falls back to default card layout so detail is never dropped.
		const withDetail = store.push({
			variant: 'compact',
			tone: 'info',
			title: 'Notice',
			detail: 'Extra context stays visible'
		});
		expect(withDetail?.variant).toBe('default');

		// Replacing compact success with sticky error resets updateCount to 1; onlyErrors dismisses error but spares success.
		const failed = store.push({
			variant: 'default',
			tone: 'error',
			title: 'Couldn’t save notification policy',
			detail: 'Active leader required',
			dedupeKey: 'admin:policy',
			durationMs: null,
			notifyInBackground: false
		});
		expect(failed?.updateCount).toBe(1);
		expect(failed?.durationMs).toBeNull();

		store.dismissByDedupeKey('prefs:appearance', { onlyErrors: true });
		expect(store.hasActiveDedupeKey('prefs:appearance')).toBe(true);
		store.dismissByDedupeKey('admin:policy', { onlyErrors: true });
		expect(store.hasActiveDedupeKey('admin:policy')).toBe(false);
	});

	it('delegates to native document.ariaNotify when present and disables live-region fallback to avoid double speech', () => {
		const ariaNotify = vi.fn();
		Object.defineProperty(document, 'ariaNotify', {
			configurable: true,
			writable: true,
			value: ariaNotify
		});

		try {
			store.push({
				variant: 'compact',
				tone: 'success',
				title: 'Saved',
				notifyInBackground: false
			});
			expect(ariaNotify).toHaveBeenCalledWith('Saved', { priority: 'normal' });
			expect(store.liveRegionFallbackActive).toBe(false);

			store.push({
				tone: 'error',
				title: 'Couldn’t save policy',
				detail: 'Active leader required',
				notifyInBackground: false
			});
			expect(ariaNotify).toHaveBeenLastCalledWith('Couldn’t save policy. Active leader required', {
				priority: 'high'
			});
		} finally {
			delete (document as Document & { ariaNotify?: unknown }).ariaNotify;
		}
	});
});
