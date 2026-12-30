import { cleanup, render, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { UserNotificationEventDto } from '$api/types';
import { goto } from '$app/navigation';
import { consumePendingAuthRedirect, savePendingAuthRedirect } from '$lib/authRedirect';
import { queryKeys } from '$lib/query/queryKeys';
import { readRouteCache, writeRouteCache } from '$lib/routeCache';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { authStore, computePrincipalScopeKey } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { streamsStore } from '$stores/streams.svelte';
import { TERMINATION_OVERDUE_MS, terminationsStore } from '$stores/terminations.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import RootLayout from './+layout.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

describe('Root layout auth redirect preservation', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		sessionStorage.clear();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.setupRequired = false;
		authStore.principal = null;

		vi.spyOn(authStore, 'init').mockResolvedValue(undefined);
		vi.spyOn(capabilitiesStore, 'refresh').mockResolvedValue(undefined);
		vi.spyOn(preferencesStore, 'loadForAccount').mockResolvedValue(DEFAULT_USER_PREFERENCES);
		vi.spyOn(serversStore, 'refresh').mockResolvedValue(undefined);
		vi.spyOn(serversStore, 'startPolling').mockImplementation(() => {});
		vi.spyOn(serversStore, 'stopPolling').mockImplementation(() => {});
		vi.spyOn(streamsStore, 'connect').mockImplementation(() => {});
		vi.spyOn(streamsStore, 'disconnect').mockImplementation(() => {});
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		sessionStorage.clear();
		capabilitiesStore.reset();
		serversStore.reset();
		authStore.principal = null;
		authStore.loading = true;
		pageState.url = new URL('http://localhost/');
	});

	it('preserves non-root pathname + search in ?next= when redirecting unauthenticated users to /login', async () => {
		pageState.url = new URL('http://localhost/info?rating_key=42');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/login?next=%2Finfo%3Frating_key%3D42');
		});
	});

	it('redirects unauthenticated users from / to plain /login without ?next=', async () => {
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/login');
		});
	});

	it('redirects authenticated users on /login to validated ?next= or fallback /', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/login?next=%2Finfo%3Frating_key%3D42');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/info?rating_key=42');
		});
	});

	it('rejects external ?next= on /login and redirects authenticated users to /', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/login?next=%2F%2Fevil.com');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/');
		});
	});

	it('consumes pending sessionStorage redirect when authenticated user lands on / after OIDC callback', async () => {
		savePendingAuthRedirect('/info?rating_key=42');
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'OIDC',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/info?rating_key=42', { replaceState: true });
		});
		expect(consumePendingAuthRedirect()).toBeNull();
	});

	it('applies SSE server_status updates to serversStore for admins/linked users and skips unlinked users', async () => {
		let capturedHandler: ((payload: { servers: Array<Record<string, unknown>> }) => void) | null = null;
		vi.spyOn(streamsStore, 'onServerStatus').mockImplementation((listener) => {
			capturedHandler = listener as never;
			return () => {
				capturedHandler = null;
			};
		});

		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => expect(capturedHandler).not.toBeNull());
		capturedHandler!({
			servers: [
				{
					id: 'srv-jf',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: false,
					websocketEnabled: true,
					websocketState: 'BACKOFF'
				}
			]
		});
		expect(serversStore.byId('srv-jf')?.reachable).toBe(false);

		// Unlinked USER should not apply server_status updates
		serversStore.reset();
		authStore.principal = {
			accountId: 'acc-2',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		capturedHandler!({
			servers: [
				{
					id: 'srv-jf',
					name: 'Studio Jellyfin',
					serverType: 'jellyfin',
					configured: true,
					reachable: true,
					websocketEnabled: true,
					websocketState: 'CONNECTED'
				}
			]
		});
		expect(serversStore.servers).toHaveLength(0);
	});

	it('resets capabilitiesStore, mediaDetailsModal, preferencesStore, and dismissed highlights on unauthenticated transitions', async () => {
		capabilitiesStore.features = {
			seerrIntegration: true,
			tautulliCompatApi: true,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.ratingKey = 'rk-leaked';
		mediaDetailsModal.serverId = 'srv-1';
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
		preferencesStore.loadedAccountId = 'acc-prev';
		localStorage.setItem('miru-user-preferences', JSON.stringify(preferencesStore.prefs));
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');

		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/login');
		});
		expect(capabilitiesStore.loaded).toBe(false);
		expect(capabilitiesStore.seerrIntegrationEnabled).toBe(false);
		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(mediaDetailsModal.ratingKey).toBeNull();
		expect(mediaDetailsModal.serverId).toBeNull();
		expect(mediaDetailsModal.data).toBeNull();
		expect(preferencesStore.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(preferencesStore.loadedAccountId).toBeNull();
		expect(localStorage.getItem('miru-user-preferences')).toBeNull();
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
	});

	it('resets capabilitiesStore, mediaDetailsModal, preferencesStore, and dismissed highlights on setupRequired transition', async () => {
		authStore.setupRequired = true;
		authStore.localEnabled = true;
		capabilitiesStore.features = {
			seerrIntegration: true,
			tautulliCompatApi: true,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		mediaDetailsModal.isOpen = true;
		mediaDetailsModal.ratingKey = 'rk-setup';
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/Berlin' };
		localStorage.setItem('miru-user-preferences', JSON.stringify(preferencesStore.prefs));
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');

		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/setup');
		});
		expect(capabilitiesStore.loaded).toBe(false);
		expect(capabilitiesStore.seerrIntegrationEnabled).toBe(false);
		expect(mediaDetailsModal.isOpen).toBe(false);
		expect(mediaDetailsModal.ratingKey).toBeNull();
		expect(preferencesStore.prefs).toEqual(DEFAULT_USER_PREFERENCES);
		expect(localStorage.getItem('miru-user-preferences')).toBeNull();
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
	});

	it('bootstraps capabilitiesStore for authenticated users', async () => {
		authStore.principal = {
			accountId: 'acc-1',
			username: 'viewer',
			email: null,
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(capabilitiesStore.refresh).toHaveBeenCalledTimes(1);
		});
	});

	it('syncs terminationsStore off `/` so SSE session_stopped clears pending terminations immediately without false overdue alerts', async () => {
		vi.useFakeTimers();
		try {
			authStore.principal = {
				accountId: 'acc-1',
				username: 'admin',
				email: null,
				role: 'ADMIN',
				linkedMediaUserIds: [],
				authSource: 'SESSION_COOKIE',
				authProvider: 'LOCAL',
				avatarUrl: null
			};
			// User navigated away from Live Activity (`/`) to `/history`
			pageState.url = new URL('http://localhost/history');

			const activeStream = {
				serverId: 'srv-1',
				sessionKey: 'sess-1',
				sessionId: 'sess-1',
				user: { id: 'u-1', username: 'alice', displayName: 'Alice', avatarUrl: null },
				media: {
					ratingKey: 'rk-1',
					mediaType: 'movie',
					title: 'Akira',
					year: 1988,
					thumbUrl: null,
					librarySectionKey: '1',
					durationMs: 7_440_000
				},
				player: { name: 'Apple TV', platform: 'tvOS', product: 'Plex', location: 'lan' },
				technical: {
					streamDecision: 'direct_play',
					hwTranscode: false,
					bandwidthKbps: 12_000,
					throttled: false
				},
				state: 'playing',
				viewOffsetMs: 60_000,
				progressPercent: 1,
				startedAtMs: 1_700_000_000_000,
				lastSeenAtMs: 1_700_000_010_000,
				pausedDurationSec: 0
			};

			streamsStore.streams = [activeStream];
			terminationsStore.start('srv-1:sess-1:rk-1', 'Alice — Akira', 'Maintenance');

			render(RootLayout);
			expect(terminationsStore.isTerminating('srv-1:sess-1:rk-1')).toBe(true);

			// SSE session_stopped arrives while the user is on /history
			streamsStore.applyStopped({
				timestampMs: 1_700_000_020_000,
				serverId: 'srv-1',
				sessionKey: 'sess-1',
				ratingKey: 'rk-1',
				userId: 'u-1',
				reason: 'terminated',
				mergedIntoHistory: true,
				stream: activeStream
			});

			expect(terminationsStore.isTerminating('srv-1:sess-1:rk-1')).toBe(false);
			expect(terminationsStore.items).toEqual([]);
			expect(terminationsStore.completedNotices).toEqual([
				{ key: 'srv-1:sess-1:rk-1', label: 'Alice — Akira' }
			]);

			// Advancing past the 60s overdue window must NOT trigger any overdue alert
			vi.advanceTimersByTime(TERMINATION_OVERDUE_MS + 1_000);
			expect(terminationsStore.items).toEqual([]);
			expect(terminationsStore.notices).toEqual([]);
			expect(terminationsStore.completedNotices).toEqual([]);
		} finally {
			vi.useRealTimers();
		}
	});

	it('invalidates user: caches (including user:daily-media and user:stats) for import_completed and reconcile_apply_completed notifications', async () => {
		let capturedInvalidator:
			| ((dto: { id: string; kind: string; title: string; dedupeKey?: string; createdAtMs: number }) => void)
			| null = null;
		vi.spyOn(toastsStore, 'setServerNotificationInvalidator').mockImplementation((fn) => {
			capturedInvalidator = fn as never;
		});

		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => expect(capturedInvalidator).not.toBeNull());

		for (const kind of ['import_completed', 'reconcile_apply_completed']) {
			const dailyMediaKey = queryKeys.userDailyMedia('u-1', '2026-12-01', 'plays', null, 'UTC');
			const userStatsKey = queryKeys.userStats('u-1', '30d', 'plays', null, 'UTC');
			const usersKey = queryKeys.users(null);
			writeRouteCache(dailyMediaKey, { media: [] });
			writeRouteCache(userStatsKey, { totalPlays: 5 });
			writeRouteCache(usersKey, { users: [] });

			capturedInvalidator!({ id: `n-${kind}`, kind, title: kind, createdAtMs: Date.now() });

			expect(readRouteCache(dailyMediaKey)).toBeNull();
			expect(readRouteCache(userStatsKey)).toBeNull();
			expect(readRouteCache(usersKey)).toBeNull();
		}

		const reqSummaryKey = queryKeys.adminRequestsSummary();
		const reqListKey = queryKeys.adminRequestsList('needs_approval|all|all||requested_desc|1');
		const zombieKey = 'libraries:zombie-requests:all';
		const funnelKey = 'stats:request-funnel:30d';
		const funnelRequestersKey = 'stats:request-funnel-requesters:30d:all:all:requested';
		const funnelMeKey = 'stats:request-funnel-me:acc-1:30d';
		writeRouteCache(reqSummaryKey, { needsApproval: 0 });
		writeRouteCache(reqListKey, { items: [] });
		writeRouteCache(zombieKey, { items: [] });
		writeRouteCache(funnelKey, { total: 0 });
		writeRouteCache(funnelRequestersKey, { requesters: [] });
		writeRouteCache(funnelMeKey, { requests: [] });

		capturedInvalidator!({
			id: 'n-media-req',
			kind: 'media_request_received',
			title: 'New request: Dune',
			createdAtMs: Date.now()
		});

		expect(readRouteCache(reqSummaryKey)).toBeNull();
		expect(readRouteCache(reqListKey)).toBeNull();
		expect(readRouteCache(zombieKey)).toBeNull();
		expect(readRouteCache(funnelKey)).toBeNull();
		expect(readRouteCache(funnelRequestersKey)).toBeNull();
		expect(readRouteCache(funnelMeKey)).toBeNull();

		// Completing the scheduled media_requests_sync job also invalidates request caches
		const jobsKey = queryKeys.adminJobs();
		writeRouteCache(jobsKey, { jobs: [] });
		writeRouteCache(reqSummaryKey, { needsApproval: 2 });
		writeRouteCache(reqListKey, { items: [] });
		writeRouteCache(zombieKey, { items: [] });
		writeRouteCache(funnelKey, { total: 1 });
		writeRouteCache(funnelRequestersKey, { requesters: [] });
		writeRouteCache(funnelMeKey, { requests: [] });

		capturedInvalidator!({
			id: 'n-req-sync-job',
			kind: 'scheduled_job_completed',
			title: 'Media Requests Sync completed',
			dedupeKey: 'admin:job:media_requests_sync:run-42',
			createdAtMs: Date.now()
		});

		expect(readRouteCache(jobsKey)).toBeNull();
		expect(readRouteCache(reqSummaryKey)).toBeNull();
		expect(readRouteCache(reqListKey)).toBeNull();
		expect(readRouteCache(zombieKey)).toBeNull();
		expect(readRouteCache(funnelKey)).toBeNull();
		expect(readRouteCache(funnelRequestersKey)).toBeNull();
		expect(readRouteCache(funnelMeKey)).toBeNull();

		for (const kind of ['media_request_failed', 'media_request_available']) {
			writeRouteCache(reqSummaryKey, { needsApproval: 1 });
			writeRouteCache(reqListKey, { items: [] });
			writeRouteCache(zombieKey, { items: [] });
			writeRouteCache(funnelKey, { total: 2 });
			writeRouteCache(funnelRequestersKey, { requesters: [] });
			writeRouteCache(funnelMeKey, { requests: [] });

			capturedInvalidator!({
				id: `n-${kind}`,
				kind,
				title: `Event ${kind}`,
				createdAtMs: Date.now()
			});

			expect(readRouteCache(reqSummaryKey)).toBeNull();
			expect(readRouteCache(reqListKey)).toBeNull();
			expect(readRouteCache(zombieKey)).toBeNull();
			expect(readRouteCache(funnelKey)).toBeNull();
			expect(readRouteCache(funnelRequestersKey)).toBeNull();
			expect(readRouteCache(funnelMeKey)).toBeNull();
		}

		// media_issue_reported and reported_issues_sync job invalidate admin:issues caches
		const issuesSummaryKey = 'admin:issues:summary';
		const issuesListKey = 'admin:issues:list:open';
		writeRouteCache(issuesSummaryKey, { openCount: 1 });
		writeRouteCache(issuesListKey, { items: [] });

		capturedInvalidator!({
			id: 'n-media-issue',
			kind: 'media_issue_reported',
			title: 'Issue reported: Severance',
			createdAtMs: Date.now()
		});

		expect(readRouteCache(issuesSummaryKey)).toBeNull();
		expect(readRouteCache(issuesListKey)).toBeNull();

		writeRouteCache(jobsKey, { jobs: [] });
		writeRouteCache(issuesSummaryKey, { openCount: 2 });
		writeRouteCache(issuesListKey, { items: [] });

		capturedInvalidator!({
			id: 'n-issues-sync-job',
			kind: 'scheduled_job_completed',
			title: 'Reported Issues Sync completed',
			dedupeKey: 'admin:job:reported_issues_sync:run-7',
			createdAtMs: Date.now()
		});

		expect(readRouteCache(jobsKey)).toBeNull();
		expect(readRouteCache(issuesSummaryKey)).toBeNull();
		expect(readRouteCache(issuesListKey)).toBeNull();
	});

	it('re-binds streamsStore with the full principal scope key when role or links change on the same account', async () => {
		const bindSpy = vi.spyOn(streamsStore, 'bindAccount').mockImplementation(() => {});
		const adminPrincipal = {
			accountId: 'acc-1',
			username: 'alice',
			email: null,
			role: 'ADMIN' as const,
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE' as const,
			authProvider: 'LOCAL' as const,
			avatarUrl: null
		};
		authStore.principal = adminPrincipal;
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		await waitFor(() => {
			expect(bindSpy).toHaveBeenCalledWith('acc-1', computePrincipalScopeKey(adminPrincipal));
		});

		const downgraded = {
			...adminPrincipal,
			role: 'USER' as const,
			linkedMediaUserIds: ['u-2']
		};
		authStore.principal = downgraded;
		await waitFor(() => {
			expect(bindSpy).toHaveBeenCalledWith('acc-1', computePrincipalScopeKey(downgraded));
		});
	});

	it('ingests early replayed SSE user_notification frames before capabilitiesStore finishes loading and drops only when disabled', async () => {
		let capturedListener: ((payload: UserNotificationEventDto) => void) | null = null;
		vi.spyOn(streamsStore, 'onUserNotification').mockImplementation((fn) => {
			capturedListener = fn;
			return () => {};
		});
		const ingestSpy = vi.spyOn(toastsStore, 'ingestServerNotification').mockImplementation(() => null);

		capabilitiesStore.loaded = false;
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			notifications: false
		};
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		expect(capturedListener).not.toBeNull();
		const earlyPayload: UserNotificationEventDto = {
			id: 'n-early-replay',
			kind: 'media_request_received',
			severity: 'info',
			title: 'New request: Dune',
			channels: ['in_app'],
			createdAtMs: Date.now()
		};
		capturedListener!(earlyPayload);
		expect(ingestSpy).toHaveBeenCalledWith(earlyPayload);

		// Once capabilities confirm ENABLE_NOTIFICATIONS=false, drop frames.
		ingestSpy.mockClear();
		capabilitiesStore.loaded = true;
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			notifications: false
		};
		capturedListener!(earlyPayload);
		expect(ingestSpy).not.toHaveBeenCalled();
	});

	it('invalidates admin backups and jobs queries on backup_failed server notification', async () => {
		let capturedInvalidator: ((dto: UserNotificationEventDto) => void) | null = null;
		vi.spyOn(toastsStore, 'setServerNotificationInvalidator').mockImplementation((fn) => {
			capturedInvalidator = fn;
		});

		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		pageState.url = new URL('http://localhost/');
		render(RootLayout);

		const backupsKey = queryKeys.adminBackups();
		const jobsKey = queryKeys.adminJobs();
		writeRouteCache(backupsKey, { backups: [] });
		writeRouteCache(jobsKey, { jobs: [] });

		capturedInvalidator!({
			id: 'n-backup-failed',
			kind: 'backup_failed',
			severity: 'error',
			title: 'Scheduled backup failed',
			channels: ['in_app'],
			createdAtMs: Date.now()
		});

		expect(readRouteCache(backupsKey)).toBeNull();
		expect(readRouteCache(jobsKey)).toBeNull();
	});
});
