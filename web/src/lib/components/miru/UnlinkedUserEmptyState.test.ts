import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import UnlinkedUserEmptyState from './UnlinkedUserEmptyState.svelte';

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

const unlinkedPrincipal: PrincipalResponse = {
	accountId: 'acc-elena',
	username: 'elena',
	email: 'elena@miru.local',
	role: 'USER',
	linkedMediaUserIds: [],
	linkedMediaUsers: [],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	avatarUrl: null
};

describe('UnlinkedUserEmptyState', () => {
	const originalClipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');

	beforeEach(() => {
		clearRouteCache();
		toastsStore.reset();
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
		toastsStore.reset();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

	it('preserves admin-contact copy when no servers exist, shows locked state, and handles options load error with Retry', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok({ selfLinkLocked: false, servers: [] }));

		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });

		await waitFor(() => {
			expect(
				screen.getByText(
					/Ask your server administrator to link your media server profile to @elena so your watch history can appear here\./
				)
			).toBeTruthy();
		});
		expect(screen.queryByRole('button', { name: 'Link a media server' })).toBeNull();
		expect(screen.getByRole('link', { name: 'Go to Profile' })).toBeTruthy();

		// Locked account renders calm locked copy
		cleanup();
		vi.spyOn(api, 'GET').mockResolvedValueOnce(ok({ selfLinkLocked: true, servers: [] }));
		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });
		await waitFor(() => {
			expect(
				screen.getByText(/Self-service account linking is locked for @elena by an administrator\./)
			).toBeTruthy();
		});
		expect(screen.queryByRole('button', { name: 'Link a media server' })).toBeNull();

		// Options fetch error shows compact alert with Retry button
		cleanup();
		const getSpy = vi.spyOn(api, 'GET');
		getSpy.mockClear();
		getSpy
			.mockResolvedValueOnce({
				error: { status: 503, title: 'Unavailable', detail: 'Backend restarting' },
				response: new Response(null, { status: 503 })
			} as never)
			.mockResolvedValueOnce(ok({ selfLinkLocked: false, servers: [] }));
		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });
		const alert = await screen.findByRole('alert');
		expect(alert.textContent).toContain('Backend restarting');
		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledTimes(2);
			expect(screen.queryByRole('alert')).toBeNull();
		});
	});

	it('shows primary Link a media server CTA (dropping redundant Go to Profile), pushes success toast on confirm, and handles copy failure', async () => {
		vi.useFakeTimers();
		const now = Date.now();
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: vi.fn().mockRejectedValue(new Error('denied')) },
			configurable: true
		});

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/options') {
				return ok({
					selfLinkLocked: false,
					servers: [
						{
							serverId: 'srv-jf',
							serverSlug: 'jellyfin',
							serverName: 'Studio Jellyfin',
							serverType: 'jellyfin',
							flowType: 'QUICK_CONNECT'
						}
					]
				});
			}
			if (url === '/api/v1/auth/me') {
				return ok({ ...unlinkedPrincipal, linkedMediaUserIds: ['u-jf-elena'] });
			}
			return ok({ servers: [] });
		}) as never);
		vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/start') {
				return ok({
					attemptId: 'att-empty-1',
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					flowType: 'QUICK_CONNECT',
					code: '551122',
					expiresAtMs: now + 180_000,
					pollIntervalSeconds: 2
				});
			}
			if (url === '/api/v1/auth/me/media-links/attempts/{attemptId}/poll') {
				return ok({
					attemptId: 'att-empty-1',
					status: 'CONFIRM_REQUIRED',
					expiresAtMs: now + 175_000,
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
			return ok({
				attemptId: 'att-empty-1',
				status: 'LINKED',
				serverId: 'srv-jf',
				mediaUserId: 'u-jf-elena',
				username: 'elena_jf',
				displayName: 'Elena JF',
				linkSource: 'SELF_VERIFIED'
			});
		}) as never);

		const toastSpy = vi.spyOn(toastsStore, 'push');
		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });

		const cta = await screen.findByRole('button', { name: 'Link a media server' });
		// Redundant Go to Profile button is omitted when self-linking CTA is present
		expect(screen.queryByRole('link', { name: 'Go to Profile' })).toBeNull();
		expect(screen.getByText(/Plex Managed Home profiles/i)).toBeTruthy();

		// Clipboard failure shows visible fallback text
		await fireEvent.click(screen.getByRole('button', { name: 'Copy @elena' }));
		expect(await screen.findByText(/Couldn’t copy automatically/i)).toBeTruthy();

		// Complete flow and verify peak-end success toast fires
		await fireEvent.click(cta);
		await screen.findByTestId('self-link-qc-code');
		await vi.advanceTimersByTimeAsync(2_000);
		await fireEvent.click(await screen.findByRole('button', { name: 'Confirm link' }));

		await waitFor(() => {
			expect(toastSpy).toHaveBeenCalledWith(
				expect.objectContaining({
					tone: 'success',
					title: 'Media account linked',
					detail: 'Linked Elena JF on Studio Jellyfin.'
				})
			);
		});
	});

	it('does not query options when authenticated with an API key', () => {
		authStore.principal = { ...unlinkedPrincipal, authSource: 'API_KEY' };
		const getSpy = vi.spyOn(api, 'GET');

		render(UnlinkedUserEmptyState, { props: { context: 'watch history' } });

		expect(getSpy).not.toHaveBeenCalled();
		expect(screen.queryByRole('button', { name: 'Link a media server' })).toBeNull();
	});
});
