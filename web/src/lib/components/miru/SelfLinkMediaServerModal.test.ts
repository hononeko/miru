import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { PrincipalResponse, SelfLinkServerOptionDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { serversStore } from '$stores/servers.svelte';
import SelfLinkMediaServerModal from './SelfLinkMediaServerModal.svelte';

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

const jfOption: SelfLinkServerOptionDto = {
	serverId: 'srv-jf',
	serverSlug: 'studio-jf',
	serverName: 'Studio Jellyfin',
	serverType: 'jellyfin',
	flowType: 'QUICK_CONNECT'
};

const plexOption: SelfLinkServerOptionDto = {
	serverId: 'srv-plex',
	serverSlug: 'home-plex',
	serverName: 'Home Plex',
	serverType: 'plex',
	flowType: 'PLEX_PIN_OAUTH'
};

const siloOption: SelfLinkServerOptionDto = {
	serverId: 'srv-silo',
	serverSlug: 'vault-silo',
	serverName: 'Vault Silo',
	serverType: 'silo',
	flowType: 'SILO_DEVICE_LOGIN'
};

const unlinkedPrincipal: PrincipalResponse = {
	accountId: 'acc-elena',
	username: 'elena',
	email: 'elena@miru.local',
	role: 'USER',
	linkedMediaUserIds: [],
	linkedMediaUsers: [],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	displayName: null,
	hasCustomDisplayName: false,
	avatarUrl: null,
	hasCustomAvatar: false
};

describe('SelfLinkMediaServerModal', () => {
	const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');

	beforeEach(() => {
		clearRouteCache();
		serversStore.reset();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.principal = { ...unlinkedPrincipal };
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		if (originalClipboard) {
			Object.defineProperty(navigator, 'clipboard', originalClipboard);
		}
		cleanup();
		clearRouteCache();
		serversStore.reset();
		authStore.principal = null;
	});

	it('completes Jellyfin Quick Connect with auto-copy, verificationUrl, step indicator, confirm, and isolated post-commit refresh', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date('2026-12-01T12:00:00Z'));
		const now = Date.now();
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

		const onlinked = vi.fn();
		let pollCount = 0;
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				return ok({
					attemptId: 'att-jf-1',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					flowType: 'QUICK_CONNECT',
					code: '482910',
					authUrl: null,
					verificationUrl: 'https://jf.example.com/web/#/quickconnect?code=482910',
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/poll') {
				pollCount += 1;
				if (pollCount === 1) {
					return ok({
						attemptId: 'att-jf-1',
						status: 'PENDING',
						expiresAtMs: now + 178_000,
						pollIntervalSeconds: 2,
						candidates: [],
						pinProtectedProfilesExcluded: false
					});
				}
				return ok({
					attemptId: 'att-jf-1',
					status: 'CONFIRM_REQUIRED',
					expiresAtMs: now + 176_000,
					candidate: {
						mediaUserId: 'u-jf-elena',
						serverId: 'srv-jf',
						username: 'elena_jf',
						displayName: 'Elena JF'
					},
					candidates: [
						{
							mediaUserId: 'u-jf-elena',
							serverId: 'srv-jf',
							username: 'elena_jf',
							displayName: 'Elena JF'
						}
					],
					pinProtectedProfilesExcluded: false
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/confirm') {
				return ok({
					attemptId: 'att-jf-1',
					status: 'LINKED',
					serverId: 'srv-jf',
					mediaUserId: 'u-jf-elena',
					username: 'elena_jf',
					displayName: 'Elena JF',
					linkSource: 'SELF_VERIFIED'
				});
			}
			return ok({});
		}) as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me') {
				return ok({
					...unlinkedPrincipal,
					linkedMediaUserIds: ['u-jf-elena'],
					linkedMediaUsers: [
						{
							id: 'u-jf-elena',
							serverId: 'srv-jf',
							username: 'elena_jf',
							displayName: 'Elena JF',
							linkSource: 'SELF_VERIFIED'
						}
					]
				});
			}
			if (url === '/api/v1/servers') {
				return ok({ servers: [] });
			}
			return ok({});
		}) as never);

		render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [jfOption],
				onlinked
			}
		});

		const dialog = screen.getByRole('dialog');
		await waitFor(() => {
			expect(within(dialog).getByTestId('self-link-qc-code').textContent?.trim()).toBe('482910');
		});
		// 2-step indicator (Verify -> Confirm) for single server
		expect(within(dialog).getByRole('list', { name: 'Account linking steps' })).toBeTruthy();
		expect(dialog.textContent).toContain('03:00');
		expect(dialog.textContent).toContain('Miru (@elena)');
		// verificationUrl renders one-tap Open Jellyfin Quick Connect link
		const openQcLink = within(dialog).getByRole('link', { name: 'Open Jellyfin Quick Connect' });
		expect(openQcLink.getAttribute('href')).toBe('https://jf.example.com/web/#/quickconnect?code=482910');
		expect(openQcLink.getAttribute('target')).toBe('_blank');

		// Auto-copied on start via copyTextWhenReady
		await waitFor(() => {
			expect(writeText).toHaveBeenCalledWith('482910');
			expect(within(dialog).getByRole('button', { name: 'Code copied' })).toBeTruthy();
		});

		// Advance 2s -> PENDING, advance another 2s -> CONFIRM_REQUIRED
		await vi.advanceTimersByTimeAsync(2_000);
		expect(pollCount).toBe(1);
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(within(dialog).getByTestId('self-link-confirm-card')).toBeTruthy();
		});
		expect(within(dialog).getByText('Verified').closest('[data-badge="status"]')).toBeTruthy();
		expect(dialog.textContent).toContain('Elena JF');
		expect(dialog.textContent).toContain('@elena_jf');
		expect(dialog.textContent).toContain('@elena');

		await fireEvent.click(within(dialog).getByRole('button', { name: 'Confirm link' }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/auth/me/media-links/attempts/{attemptId}/confirm',
				{
					params: { path: { attemptId: 'att-jf-1' } },
					body: { mediaUserId: 'u-jf-elena' }
				}
			);
			expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/me');
			expect(onlinked).toHaveBeenCalledWith(
				expect.objectContaining({
					status: 'LINKED',
					mediaUserId: 'u-jf-elena',
					linkSource: 'SELF_VERIFIED'
				}),
				'Studio Jellyfin'
			);
		});
		expect(authStore.principal?.linkedMediaUserIds).toEqual(['u-jf-elena']);
		expect(deleteSpy).not.toHaveBeenCalled();
	});

	it('supports server chooser -> Plex PIN OAuth, clipboard failure URL fallback, and multi-candidate confirm with disclaimer', async () => {
		vi.useFakeTimers();
		const now = Date.now();
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: vi.fn().mockRejectedValue(new Error('insecure context')) },
			configurable: true
		});

		let pollCount = 0;
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				return ok({
					attemptId: 'att-plex-1',
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					flowType: 'PLEX_PIN_OAUTH',
					code: null,
					authUrl: 'https://app.plex.tv/auth#?code=PLEXPIN',
					verificationUrl: null,
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/poll') {
				pollCount += 1;
				if (pollCount === 1) {
					return ok({
						attemptId: 'att-plex-1',
						status: 'OPENED',
						expiresAtMs: now + 178_000,
						pollIntervalSeconds: 2,
						candidates: [],
						pinProtectedProfilesExcluded: false
					});
				}
				return ok({
					attemptId: 'att-plex-1',
					status: 'CONFIRM_REQUIRED',
					expiresAtMs: now + 176_000,
					candidate: null,
					candidates: [
						{ mediaUserId: 'u-plex-1', serverId: 'srv-plex', username: 'elena_main', displayName: 'Elena Main' },
						{ mediaUserId: 'u-plex-2', serverId: 'srv-plex', username: 'elena_tv', displayName: 'Elena TV' }
					],
					pinProtectedProfilesExcluded: true
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/confirm') {
				return ok({
					attemptId: 'att-plex-1',
					status: 'LINKED',
					serverId: 'srv-plex',
					mediaUserId: 'u-plex-2',
					username: 'elena_tv',
					displayName: 'Elena TV',
					linkSource: 'SELF_VERIFIED'
				});
			}
			return ok({});
		}) as never);
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me') {
				return ok({ ...unlinkedPrincipal, linkedMediaUserIds: ['u-plex-2'] });
			}
			return ok({ servers: [] });
		}) as never);

		render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [jfOption, plexOption]
			}
		});

		const dialog = screen.getByRole('dialog');
		expect(within(dialog).getByRole('heading', { name: 'Link a Media Server' })).toBeTruthy();
		expect(postSpy).not.toHaveBeenCalled();

		// Choose Home Plex
		await fireEvent.click(within(dialog).getByRole('button', { name: /Home Plex/i }));
		const plexLink = await within(dialog).findByRole('link', { name: 'Sign in with Plex' });
		expect(plexLink.getAttribute('href')).toBe('https://app.plex.tv/auth#?code=PLEXPIN');
		expect(plexLink.getAttribute('target')).toBe('_blank');
		expect(plexLink.getAttribute('rel')).toBe('noopener noreferrer');
		expect(dialog.textContent).toContain('Managed Home');
		expect(dialog.textContent).toContain('Authorized Devices');

		// Clipboard failure reveals selectable fallback URL box
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Copy sign-in link' }));
		expect(await within(dialog).findByTestId('self-link-plex-url-fallback')).toBeTruthy();

		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Sign-in opened');
		});

		await vi.advanceTimersByTimeAsync(2_000);
		const secondRadio = await within(dialog).findByRole('radio', { name: /Elena TV/i });
		// Multi-candidate confirmation still includes target Miru account and admin-only unlink disclaimer
		expect(dialog.textContent).toContain('Linking to Miru');
		expect(dialog.textContent).toContain('@elena');
		expect(dialog.textContent).toContain('Only an administrator can change or remove links afterward.');
		expect(dialog.textContent).toContain('PIN-protected profiles were excluded');

		await fireEvent.click(secondRadio);
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Confirm link' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/auth/me/media-links/attempts/{attemptId}/confirm',
				{
					params: { path: { attemptId: 'att-plex-1' } },
					body: { mediaUserId: 'u-plex-2' }
				}
			);
		});
	});

	it('retries transient poll errors, triggers eager poll on visibilitychange, preserves attempt on 503 confirm, and defers refresh on ALREADY_LINKED', async () => {
		vi.useFakeTimers();
		const now = Date.now();
		let pollAttempt = 0;
		let confirmAttempt = 0;

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				return ok({
					attemptId: 'att-resilient',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					flowType: 'QUICK_CONNECT',
					code: '998877',
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/poll') {
				pollAttempt += 1;
				if (pollAttempt === 1) {
					return {
						error: { status: 503, title: 'Unavailable', detail: 'Temporary upstream outage' },
						response: new Response(null, { status: 503 })
					};
				}
				return ok({
					attemptId: 'att-resilient',
					status: 'CONFIRM_REQUIRED',
					expiresAtMs: now + 170_000,
					candidate: {
						mediaUserId: 'u-jf-elena',
						serverId: 'srv-jf',
						username: 'elena_jf',
						displayName: 'Elena JF'
					},
					candidates: [
						{
							mediaUserId: 'u-jf-elena',
							serverId: 'srv-jf',
							username: 'elena_jf',
							displayName: 'Elena JF'
						}
					],
					pinProtectedProfilesExcluded: false
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/confirm') {
				confirmAttempt += 1;
				if (confirmAttempt === 1) {
					return {
						error: { status: 503, title: 'Busy', detail: 'Database busy, retry shortly' },
						response: new Response(null, { status: 503 })
					};
				}
				return ok({
					attemptId: 'att-resilient',
					status: 'LINKED',
					serverId: 'srv-jf',
					mediaUserId: 'u-jf-elena',
					username: 'elena_jf',
					displayName: 'Elena JF',
					linkSource: 'SELF_VERIFIED'
				});
			}
			return ok({});
		}) as never);
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(ok({ ...unlinkedPrincipal, servers: [] }));

		render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [jfOption]
			}
		});

		const dialog = screen.getByRole('dialog');
		await waitFor(() => expect(within(dialog).getByTestId('self-link-qc-code')).toBeTruthy());

		// First poll hits 503 -> stays in verifying with inline retry indicator
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Connection interrupted — retrying…');
		});

		// Returning to the tab triggers an immediate eager poll without waiting another 2s
		Object.defineProperty(document, 'visibilityState', { value: 'visible', configurable: true });
		document.dispatchEvent(new Event('visibilitychange'));
		await waitFor(() => {
			expect(within(dialog).getByTestId('self-link-confirm-card')).toBeTruthy();
		});
		expect(pollAttempt).toBe(2);

		// First confirm returns 503 -> keeps attempt alive and displays retryable inline alert
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Confirm link' }));
		await waitFor(() => {
			expect(dialog.textContent).toContain('Database busy, retry shortly');
			expect(within(dialog).getByRole('button', { name: 'Confirm link' })).toBeTruthy();
		});

		// Second confirm succeeds
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Confirm link' }));
		await waitFor(() => {
			expect(confirmAttempt).toBe(2);
			expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/me');
		});

		// ALREADY_LINKED defers completeSelfLinkRefresh until modal closes
		cleanup();
		getSpy.mockClear();
		postSpy.mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				return ok({
					attemptId: 'att-already',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					flowType: 'QUICK_CONNECT',
					code: '112233',
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			return ok({
				attemptId: 'att-already',
				status: 'ALREADY_LINKED',
				expiresAtMs: now + 170_000,
				message: 'Your account is already linked.',
				candidates: [],
				pinProtectedProfilesExcluded: false
			});
		}) as never);

		render(SelfLinkMediaServerModal, { props: { open: true, options: [jfOption] } });
		const dialog2 = screen.getByRole('dialog');
		await waitFor(() => expect(within(dialog2).getByTestId('self-link-qc-code')).toBeTruthy());
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog2.textContent).toContain('Already linked');
		});
		// Refresh has NOT run yet while modal is still open
		expect(getSpy).not.toHaveBeenCalledWith('/api/v1/auth/me');

		await fireEvent.click(within(dialog2).getByRole('button', { name: 'Close' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/me');
		});
	});

	it('recovers cleanly from 404 expired poll, renders NOT_FOUND/CONFLICT, allows aborting starting, and cancels on unmount', async () => {
		vi.useFakeTimers();
		const now = Date.now();
		let startSeq = 0;
		let pollMode: '404' | 'NOT_FOUND' | 'CONFLICT' | 'PENDING' = '404';
		let capturedStartSignal: AbortSignal | undefined;

		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string, opts?: { signal?: AbortSignal }) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				capturedStartSignal = opts?.signal;
				startSeq += 1;
				return ok({
					attemptId: `att-${startSeq}`,
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					flowType: 'QUICK_CONNECT',
					code: `10000${startSeq}`,
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/poll') {
				if (pollMode === '404') {
					return {
						error: { status: 404, title: 'Not Found', detail: 'Attempt not found' },
						response: new Response(null, { status: 404 })
					};
				}
				return ok({
					attemptId: `att-${startSeq}`,
					status: pollMode,
					expiresAtMs: now + 170_000,
					message:
						pollMode === 'CONFLICT'
							? 'This media profile cannot be linked automatically.'
							: pollMode === 'NOT_FOUND'
								? 'No matching active user was found on Studio Jellyfin.'
								: undefined,
					candidates: [],
					pinProtectedProfilesExcluded: false
				});
			}
			return ok({});
		}) as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));
		vi.spyOn(api, 'GET').mockResolvedValue(ok({ ...unlinkedPrincipal, servers: [] }));

		const rendered = render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [jfOption]
			}
		});

		const dialog = screen.getByRole('dialog');
		await waitFor(() => expect(within(dialog).getByTestId('self-link-qc-code')).toBeTruthy());

		// 1. 404 on poll -> "Verification session expired — try again." + Try again button
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Verification session expired — try again.');
		});

		// 2. Try again -> NOT_FOUND
		pollMode = 'NOT_FOUND';
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Try again' }));
		await waitFor(() => expect(within(dialog).getByTestId('self-link-qc-code').textContent?.trim()).toBe('100002'));
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('No matching user found');
			expect(dialog.textContent).toContain('No matching active user was found on Studio Jellyfin.');
		});

		// 3. Try again -> CONFLICT
		pollMode = 'CONFLICT';
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Try again' }));
		await waitFor(() => expect(within(dialog).getByTestId('self-link-qc-code').textContent?.trim()).toBe('100003'));
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Unable to link automatically');
			expect(dialog.textContent).toContain('This media profile cannot be linked automatically.');
		});

		// 4. Slow /start can be canceled cleanly via Cancel button (aborts AbortSignal)
		rendered.unmount();
		postSpy.mockImplementationOnce(((_url: string, opts?: { signal?: AbortSignal }) => {
			capturedStartSignal = opts?.signal;
			return new Promise(() => {});
		}) as never);
		const renderedPending = render(SelfLinkMediaServerModal, {
			props: { open: true, options: [jfOption] }
		});
		const cancelBtn = screen.getByRole('button', { name: 'Cancel' }) as HTMLButtonElement;
		expect(cancelBtn.disabled).toBe(false);
		await fireEvent.click(cancelBtn);
		expect(capturedStartSignal?.aborted).toBe(true);
		renderedPending.unmount();

		// 5. Re-open with PENDING and unmount -> issues DELETE cleanup
		pollMode = 'PENDING';
		const rendered2 = render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [jfOption]
			}
		});
		await waitFor(() => expect(screen.getByTestId('self-link-qc-code').textContent?.trim()).toBe('100004'));
		rendered2.unmount();
		expect(deleteSpy).toHaveBeenCalledWith(
			'/api/v1/auth/me/media-links/attempts/{attemptId}',
			{ params: { path: { attemptId: 'att-4' } } }
		);
	});

	it('completes Silo Device Login with 4+4 code, raw auto-copy, verificationUrl button, OPENED announcement, and multi-profile confirmation', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date('2027-01-02T12:00:00Z'));
		const now = Date.now();
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

		const onlinked = vi.fn();
		let pollCount = 0;
		const postSpy = vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				return ok({
					attemptId: 'att-silo-1',
					serverId: 'srv-silo',
					serverName: 'Vault Silo',
					serverType: 'silo',
					flowType: 'SILO_DEVICE_LOGIN',
					code: '48217730',
					authUrl: null,
					verificationUrl: 'https://silo.example.com/activate?user_code=48217730',
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 3
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/poll') {
				pollCount += 1;
				if (pollCount === 1) {
					return ok({
						attemptId: 'att-silo-1',
						status: 'PENDING',
						expiresAtMs: now + 177_000,
						pollIntervalSeconds: 3,
						candidates: [],
						pinProtectedProfilesExcluded: false
					});
				}
				if (pollCount === 2) {
					return ok({
						attemptId: 'att-silo-1',
						status: 'OPENED',
						expiresAtMs: now + 174_000,
						pollIntervalSeconds: 3,
						candidates: [],
						pinProtectedProfilesExcluded: false
					});
				}
				return ok({
					attemptId: 'att-silo-1',
					status: 'CONFIRM_REQUIRED',
					expiresAtMs: now + 171_000,
					candidate: null,
					candidates: [
						{
							mediaUserId: 'u-silo-elena',
							serverId: 'srv-silo',
							username: 'elena_silo',
							displayName: 'Elena'
						},
						{
							mediaUserId: 'u-silo-kids',
							serverId: 'srv-silo',
							username: 'kids_silo',
							displayName: 'Kids'
						}
					],
					pinProtectedProfilesExcluded: true
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/confirm') {
				return ok({
					attemptId: 'att-silo-1',
					status: 'LINKED',
					serverId: 'srv-silo',
					mediaUserId: 'u-silo-kids',
					username: 'kids_silo',
					displayName: 'Kids',
					linkSource: 'SELF_VERIFIED'
				});
			}
			return ok({});
		}) as never);
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me') {
				return ok({ ...unlinkedPrincipal, linkedMediaUserIds: ['u-silo-kids'] });
			}
			return ok({ servers: [] });
		}) as never);

		render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [siloOption],
				onlinked
			}
		});

		const dialog = screen.getByRole('dialog');
		await waitFor(() => {
			expect(within(dialog).getByTestId('self-link-silo-code').textContent?.trim()).toBe('4821 7730');
		});
		expect(dialog.textContent).toContain('Waiting for Silo approval…');
		expect(dialog.textContent).toContain('Miru (@elena)');

		// Auto-copies raw unspaced code
		await waitFor(() => {
			expect(writeText).toHaveBeenCalledWith('48217730');
			expect(within(dialog).getByRole('button', { name: 'Code copied' })).toBeTruthy();
		});

		// verificationUrl renders Open Silo approval page link
		const approvalLink = within(dialog).getByRole('link', { name: 'Open Silo approval page' });
		expect(approvalLink.getAttribute('href')).toBe('https://silo.example.com/activate?user_code=48217730');
		expect(approvalLink.getAttribute('target')).toBe('_blank');
		expect(approvalLink.getAttribute('rel')).toBe('noopener noreferrer');

		// Poll 1: PENDING -> stays Waiting
		await vi.advanceTimersByTimeAsync(3_000);
		expect(pollCount).toBe(1);
		expect(dialog.textContent).toContain('Waiting for Silo approval…');

		// Poll 2: OPENED -> updates visible indicator and announces once via persistent sr-only live region
		await vi.advanceTimersByTimeAsync(3_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Continue approval in Silo…');
			expect(within(dialog).getByRole('status').textContent).toContain(
				'Verification opened in Silo. Continue approval there, then return here to confirm.'
			);
		});

		// Poll 3: multi-profile CONFIRM_REQUIRED with pinProtectedProfilesExcluded=true
		await vi.advanceTimersByTimeAsync(3_000);
		const kidsRadio = await within(dialog).findByRole('radio', { name: /Kids/i });
		expect(dialog.textContent).toContain('Linking to Miru');
		expect(dialog.textContent).toContain('@elena');
		expect(dialog.textContent).toContain('Only an administrator can change or remove links afterward.');
		expect(dialog.textContent).toContain('PIN-protected profiles were excluded');

		await fireEvent.click(kidsRadio);
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Confirm link' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/auth/me/media-links/attempts/{attemptId}/confirm',
				{
					params: { path: { attemptId: 'att-silo-1' } },
					body: { mediaUserId: 'u-silo-kids' }
				}
			);
			expect(onlinked).toHaveBeenCalledWith(
				expect.objectContaining({
					status: 'LINKED',
					mediaUserId: 'u-silo-kids',
					linkSource: 'SELF_VERIFIED'
				}),
				'Vault Silo'
			);
		});
	});

	it('omits Silo approval link when verificationUrl is null, hides PIN note when false, and renders DENIED/CANCELED/EXPIRED/NOT_FOUND/FAILED states', async () => {
		vi.useFakeTimers();
		const now = Date.now();
		type SiloPollMode = 'CONFIRM_NO_PIN' | 'DENIED' | 'CANCELED' | 'EXPIRED' | 'NOT_FOUND' | 'FAILED';
		let startSeq = 0;
		let pollMode: SiloPollMode = 'CONFIRM_NO_PIN';

		vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				startSeq += 1;
				return ok({
					attemptId: `att-silo-term-${startSeq}`,
					serverId: 'srv-silo',
					serverName: 'Vault Silo',
					serverType: 'silo',
					flowType: 'SILO_DEVICE_LOGIN',
					code: '90123456',
					authUrl: null,
					verificationUrl: null,
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			if (pollMode === 'CONFIRM_NO_PIN') {
				return ok({
					attemptId: `att-silo-term-${startSeq}`,
					status: 'CONFIRM_REQUIRED',
					expiresAtMs: now + 170_000,
					candidate: null,
					candidates: [
						{ mediaUserId: 'u-1', serverId: 'srv-silo', username: 'elena', displayName: 'Elena' },
						{ mediaUserId: 'u-2', serverId: 'srv-silo', username: 'guest', displayName: 'Guest' }
					],
					pinProtectedProfilesExcluded: false
				});
			}
			const messages: Record<string, string> = {
				DENIED: 'Device login request was denied in Silo.',
				CANCELED: 'Device login request was canceled.',
				EXPIRED: 'Silo device login code expired. Start again to generate a new code.',
				NOT_FOUND: 'No matching active user was found on Vault Silo.',
				FAILED:
					'Your Silo account requires a password change before linking. Sign in to Silo to update your password, then try again.'
			};
			return ok({
				attemptId: `att-silo-term-${startSeq}`,
				status: pollMode,
				expiresAtMs: now + 170_000,
				message: messages[pollMode],
				candidates: [],
				pinProtectedProfilesExcluded: false
			});
		}) as never);
		vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));
		vi.spyOn(api, 'GET').mockResolvedValue(ok({ ...unlinkedPrincipal, servers: [] }));

		render(SelfLinkMediaServerModal, {
			props: {
				open: true,
				options: [siloOption]
			}
		});

		const dialog = screen.getByRole('dialog');
		await waitFor(() => {
			expect(within(dialog).getByTestId('self-link-silo-code').textContent?.trim()).toBe('9012 3456');
		});
		// verificationUrl=null -> no external approval button, fallback activation instructions shown
		expect(within(dialog).queryByRole('link', { name: 'Open Silo approval page' })).toBeNull();
		expect(dialog.textContent).toContain('device activation page');

		// Confirm with pinProtectedProfilesExcluded=false hides PIN exclusion note
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => expect(within(dialog).getByTestId('self-link-confirm-card')).toBeTruthy());
		expect(dialog.textContent).not.toContain('PIN-protected profiles were excluded');

		// Verify all Silo terminal states cleanly
		const cases: Array<{ mode: SiloPollMode; heading: string; expectedText: string }> = [
			{ mode: 'DENIED', heading: 'Verification unavailable', expectedText: 'denied in Silo' },
			{ mode: 'CANCELED', heading: 'Verification canceled', expectedText: 'request was canceled' },
			{ mode: 'EXPIRED', heading: 'Verification expired', expectedText: 'code expired' },
			{ mode: 'NOT_FOUND', heading: 'No matching user found', expectedText: 'No matching active user' },
			{ mode: 'FAILED', heading: 'Verification failed', expectedText: 'password change before linking' }
		];

		for (const item of cases) {
			cleanup();
			pollMode = item.mode;
			render(SelfLinkMediaServerModal, { props: { open: true, options: [siloOption] } });
			const cur = screen.getByRole('dialog');
			await waitFor(() => expect(within(cur).getByTestId('self-link-silo-code')).toBeTruthy());
			await vi.advanceTimersByTimeAsync(2_000);
			await waitFor(() => {
				expect(cur.textContent).toContain(item.heading);
				expect(cur.textContent).toContain(item.expectedText);
			});
		}
	});
});
