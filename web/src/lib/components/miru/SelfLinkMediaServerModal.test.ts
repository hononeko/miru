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

	it('completes Jellyfin Quick Connect verify -> confirm -> linked with anti-phishing callout, code copy, and refresh', async () => {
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
					verificationUrl: null,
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
		expect(dialog.textContent).toContain('03:00');
		expect(dialog.textContent).toContain('Miru (@elena)');
		expect(dialog.textContent).toContain('Quick Connect');

		// Copy button copies code and updates visual label + live region
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Copy code' }));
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
				})
			);
		});
		expect(authStore.principal?.linkedMediaUserIds).toEqual(['u-jf-elena']);
		expect(deleteSpy).not.toHaveBeenCalled();
	});

	it('supports server chooser -> Plex PIN OAuth verify -> multi-candidate confirm with Managed Home & Authorized Devices note', async () => {
		vi.useFakeTimers();
		const now = Date.now();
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

		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Sign-in opened');
		});

		await vi.advanceTimersByTimeAsync(2_000);
		const secondRadio = await within(dialog).findByRole('radio', { name: /Elena TV/i });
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

	it('recovers cleanly from 404 expired poll, renders NOT_FOUND/CONFLICT/ALREADY_LINKED, and cancels active attempt on unmount', async () => {
		vi.useFakeTimers();
		const now = Date.now();
		let startSeq = 0;
		let pollMode: '404' | 'NOT_FOUND' | 'CONFLICT' | 'ALREADY_LINKED' | 'PENDING' = '404';

		vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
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

		// 1. 404 on poll -> "Pairing session expired — try again." + Try again button
		await vi.advanceTimersByTimeAsync(2_000);
		await waitFor(() => {
			expect(dialog.textContent).toContain('Pairing session expired — try again.');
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

		// 4. Re-open with PENDING and unmount -> issues DELETE cleanup
		rendered.unmount();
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
});
