import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { api } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { themeStore } from '$stores/theme.svelte';
import SettingsPage from './+page.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

const linkedUserPrincipal: PrincipalResponse = {
	accountId: 'acc-elena',
	username: 'elena',
	email: 'elena@miru.local',
	role: 'USER',
	linkedMediaUserIds: ['u-plex', 'u-jelly'],
	linkedMediaUsers: [
		{ id: 'u-plex', serverId: 'srv-plex', username: 'elena', displayName: 'Elena P' },
		{ id: 'u-jelly', serverId: 'srv-jelly', username: 'elena_jf', displayName: 'elena_jf' }
	],
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	displayName: 'Elena P',
	hasCustomDisplayName: false,
	avatarUrl: '/api/v1/users/u-plex/avatar',
	hasCustomAvatar: false
};

describe('Settings page (/settings)', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		clearRouteCache();
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		window.history.replaceState(null, '', '/settings');
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLogoutUrl = null;
		authStore.principal = { ...linkedUserPrincipal };
		capabilitiesStore.reset();
		serversStore.reset();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
		cleanup();
		clearRouteCache();
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
		window.history.replaceState(null, '', '/');
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLogoutUrl = null;
		capabilitiesStore.reset();
		serversStore.reset();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	it('renders BackLink to /profile, URL-synced tabs, and omits Security in AUTH_MODE=none with deep-link fallback', async () => {
		window.history.replaceState(null, '', '/settings#account');
		render(SettingsPage);

		const header = screen.getByTestId('page-header');
		expect(within(header).getByRole('heading', { level: 1, name: 'Settings' })).toBeTruthy();
		expect(within(header).getByRole('link', { name: 'Profile' }).getAttribute('href')).toBe('/profile');

		const tablist = screen.getByRole('tablist', { name: 'Settings sections' });
		const prefsTab = within(tablist).getByRole('tab', { name: 'Preferences' });
		const accountTab = within(tablist).getByRole('tab', { name: 'Account' });
		const securityTab = within(tablist).getByRole('tab', { name: 'Security' });
		expect(accountTab.getAttribute('aria-selected')).toBe('true');
		expect(prefsTab.getAttribute('aria-selected')).toBe('false');
		expect(securityTab.getAttribute('aria-selected')).toBe('false');

		// Clicking Security syncs URL hash
		await fireEvent.click(securityTab);
		expect(securityTab.getAttribute('aria-selected')).toBe('true');
		expect(window.location.hash).toBe('#security');

		// AUTH_MODE=none hides Security tab and redirects #security deep-link back to #preferences
		cleanup();
		window.history.replaceState(null, '', '/settings#security');
		authStore.authMode = 'none';
		authStore.localEnabled = false;
		authStore.principal = {
			...linkedUserPrincipal,
			accountId: 'system-noauth-admin',
			username: '__miru_noauth_admin__',
			displayName: null,
			hasCustomDisplayName: false,
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'NO_AUTH',
			authProvider: 'NONE'
		};
		render(SettingsPage);

		const noAuthTablist = screen.getByRole('tablist', { name: 'Settings sections' });
		expect(within(noAuthTablist).getByRole('tab', { name: 'Preferences' }).getAttribute('aria-selected')).toBe('true');
		expect(within(noAuthTablist).getByRole('tab', { name: 'Account' })).toBeTruthy();
		expect(within(noAuthTablist).queryByRole('tab', { name: 'Security' })).toBeNull();
		await waitFor(() => {
			expect(window.location.hash).toBe('#preferences');
		});

		// Unlinked no-auth admin sees Manage Media Links in Account tab and no Live Activity highlights toggle
		expect(screen.queryByRole('switch', { name: 'Show highlights on Live Activity' })).toBeNull();
		await fireEvent.click(within(noAuthTablist).getByRole('tab', { name: 'Account' }));
		expect(screen.getByRole('region', { name: 'Identity & Account' }).textContent).toContain('No-auth admin');
		expect(screen.getByRole('region', { name: 'Identity & Account' }).textContent).not.toContain('__miru_noauth_admin__');
		expect(screen.getByRole('button', { name: 'Manage Media Links' })).toBeTruthy();
	});

	it('instant-saves Appearance & Motion with inline Saved feedback and rolls back with alert on error', async () => {
		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never)
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never)
			.mockResolvedValueOnce({
				error: { title: 'Unavailable', detail: 'Database busy', status: 503 },
				response: new Response(null, { status: 503 })
			} as never);

		render(SettingsPage);

		const appearance = screen.getByRole('region', { name: 'Appearance & Motion' });

		// Change Color Theme -> saves immediately and shows inline Saved badge
		await fireEvent.click(within(appearance).getByRole('radio', { name: 'Light' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ theme: 'light' })
			});
			expect(within(appearance).getByRole('status').textContent).toContain('Saved');
		});
		expect(preferencesStore.prefs.theme).toBe('light');

		// Change Animations (accessible name matches visible label verbatim) -> applies data-motion and saves immediately
		const animationsGroup = within(appearance).getByRole('radiogroup', { name: 'Animations' });
		await fireEvent.click(within(animationsGroup).getByRole('radio', { name: 'Reduced' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ theme: 'light', motionPreference: 'reduced' })
			});
		});
		expect(document.documentElement.dataset.motion).toBe('reduced');

		// Toggle Smooth Live Progress via its clickable text label with server failure -> rolls back switch and displays alert
		const smoothSwitch = within(appearance).getByRole('switch', { name: 'Smooth Live Progress' });
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('true');
		await fireEvent.click(within(appearance).getByText('Smooth Live Progress'));
		await waitFor(() => {
			expect(within(appearance).getByRole('alert').textContent).toContain('Database busy');
		});
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('true');
		expect(preferencesStore.prefs.smoothLiveProgress).toBe(true);
	});

	it('saves Display & Analytics with live Preview, Reset, Timezone clear, and without clobbering instant-saved Appearance & Motion', async () => {
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) =>
			ok({
				...preferencesStore.prefs,
				...init.body,
				timeZone:
					typeof init.body.timeZone === 'string' && init.body.timeZone.trim()
						? init.body.timeZone.trim()
						: null,
				updatedAtMs: Date.now()
			})) as never);

		render(SettingsPage);

		const appearance = screen.getByRole('region', { name: 'Appearance & Motion' });
		const display = screen.getByRole('region', { name: 'Display & Analytics' });

		const previewRow = within(display).getByText('Preview').parentElement!;
		expect(previewRow.textContent).toContain('ago');

		// Save Preferences is disabled at rest when no edits exist
		const saveBtn = within(display).getByRole('button', { name: 'Save Preferences' }) as HTMLButtonElement;
		expect(saveBtn.disabled).toBe(true);

		// Edit all Display & Analytics fields (including searchable Timezone filter)
		await fireEvent.click(within(display).getByRole('radio', { name: '12-hour' }));
		expect(saveBtn.disabled).toBe(false);
		expect(screen.getByRole('tab', { name: /Preferences.*unsaved changes/i })).toBeTruthy();

		await fireEvent.click(within(display).getByLabelText('Date layout'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'MMM D, YYYY (US)' }));
		await fireEvent.click(within(display).getByLabelText('Timezone'));
		const tzSearch = await screen.findByPlaceholderText(/Search city, region, or UTC offset/i);
		await fireEvent.input(tzSearch, { target: { value: 'New_York' } });
		await fireEvent.click(await screen.findByRole('option', { name: /^America\/New_York/ }));
		await fireEvent.click(within(display).getByRole('switch', { name: 'Relative Timestamps' }));
		expect(previewRow.textContent).not.toContain('ago');
		await fireEvent.click(within(display).getByRole('radio', { name: '90d' }));
		await fireEvent.click(within(display).getByRole('radio', { name: 'Watch time' }));
		expect(within(display).getByText('Unsaved changes')).toBeTruthy();

		// Instant-save Appearance & Motion while Display & Analytics has unsaved draft edits
		await fireEvent.click(within(appearance).getByRole('radio', { name: 'Light' }));
		await fireEvent.click(within(appearance).getByRole('radio', { name: 'Full' }));
		await waitFor(() => {
			expect(preferencesStore.prefs.theme).toBe('light');
			expect(preferencesStore.prefs.motionPreference).toBe('full');
		});

		// Saving Display & Analytics merges with latest Appearance & Motion instead of clobbering it
		await fireEvent.click(within(display).getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: {
					theme: 'light',
					timeFormat: '12h',
					dateFormat: 'mdy',
					defaultStatsRange: '90d',
					relativeTimestamps: false,
					analyticsMetric: 'duration',
					motionPreference: 'full',
					smoothLiveProgress: true,
					showDashboardHighlights: true,
					timeZone: 'America/New_York'
				}
			});
			expect(within(display).getByRole('status').textContent).toContain('Preferences saved');
		});

		// Switching Timezone back to Auto sends timeZone: "" to clear server value back to null
		await fireEvent.click(within(display).getByLabelText('Timezone'));
		await fireEvent.click(await screen.findByRole('option', { name: /^Auto/i }));
		await fireEvent.click(within(display).getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ timeZone: '' })
			});
		});
		expect(preferencesStore.prefs.timeZone).toBeNull();

		// Re-enabling Show highlights on Live Activity clears any dismissed window key
		const highlightsSwitch = within(display).getByRole('switch', { name: 'Show highlights on Live Activity' });
		await fireEvent.click(highlightsSwitch);
		await fireEvent.click(within(display).getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => expect(preferencesStore.prefs.showDashboardHighlights).toBe(false));

		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');
		await fireEvent.click(highlightsSwitch);
		await fireEvent.click(within(display).getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => expect(preferencesStore.prefs.showDashboardHighlights).toBe(true));
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();

		// Reset restores saved state without calling PUT
		const callsBeforeReset = putSpy.mock.calls.length;
		await fireEvent.click(within(display).getByRole('radio', { name: '7d' }));
		expect(within(display).getByText('Unsaved changes')).toBeTruthy();
		await fireEvent.click(within(display).getByRole('button', { name: 'Reset' }));
		expect(within(display).queryByText('Unsaved changes')).toBeNull();
		expect(within(display).getByRole('radio', { name: '90d' }).getAttribute('aria-checked')).toBe('true');
		expect(putSpy.mock.calls.length).toBe(callsBeforeReset);
	});

	it('updates and resets Display name on Account tab while preserving linked placeholder semantics', async () => {
		window.history.replaceState(null, '', '/settings#account');
		serversStore.servers = [
			{
				id: 'srv-plex',
				slug: 'home-plex',
				name: 'Home Plex',
				serverType: 'plex',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			},
			{
				id: 'srv-jelly',
				slug: 'studio-jellyfin',
				name: 'Studio Jellyfin',
				serverType: 'jellyfin',
				configured: true,
				reachable: true,
				websocketEnabled: true,
				websocketState: 'CONNECTED'
			}
		];
		const patchSpy = vi
			.spyOn(api, 'PATCH')
			.mockResolvedValueOnce(ok({ ...linkedUserPrincipal, displayName: 'Elena K', hasCustomDisplayName: true }))
			.mockResolvedValueOnce(ok({ ...linkedUserPrincipal }));

		render(SettingsPage);

		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		expect(identity.textContent).toContain('@elena · Local · elena@miru.local');
		expect(identity.querySelectorAll('[data-badge="tag"]')).toHaveLength(0);
		expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();

		const input = within(identity).getByLabelText('Display name') as HTMLInputElement;
		expect(input.value).toBe('');
		expect(input.placeholder).toBe('Elena P');
		expect(within(identity).getByText('Using your media server name. Enter a name to override.')).toBeTruthy();
		expect(within(identity).queryByRole('button', { name: 'Use server name' })).toBeNull();

		// Save custom display name
		await fireEvent.input(input, { target: { value: '  Elena K  ' } });
		await fireEvent.click(within(identity).getByRole('button', { name: 'Save' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { displayName: 'Elena K' } });
			expect(within(identity).getByRole('status').textContent).toContain('Display name updated');
		});
		expect(authStore.principal?.displayName).toBe('Elena K');
		expect(authStore.principal?.hasCustomDisplayName).toBe(true);

		// While editing an existing custom name, Reset replaces "Use server name" to prevent accidental server clears
		await fireEvent.input(input, { target: { value: 'Typo' } });
		expect(within(identity).queryByRole('button', { name: 'Use server name' })).toBeNull();
		await fireEvent.click(within(identity).getByRole('button', { name: 'Reset' }));
		expect(input.value).toBe('Elena K');

		// Reset custom display name via Use server name when pristine
		await fireEvent.click(within(identity).getByRole('button', { name: 'Use server name' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/profile', {
				body: { clearDisplayName: true }
			});
			expect(within(identity).getByRole('status').textContent).toContain('Custom display name cleared');
		});
		expect(authStore.principal?.hasCustomDisplayName).toBe(false);
		expect(input.value).toBe('');

		// Media Server Links card shows per-server linked profile rows, read-only for regular USER and Manage Media Links for ADMIN
		const linksCard = screen.getByRole('region', { name: 'Media Server Links' });
		expect(linksCard.textContent).toContain('Linked to 2 media server profiles');
		const linkedRows = within(linksCard).getByRole('list', { name: 'Linked media server profiles' });
		expect(linkedRows.textContent).toContain('PLEX · Home Plex');
		expect(linkedRows.textContent).toContain('Elena P');
		expect(linkedRows.textContent).toContain('@elena');
		expect(linkedRows.textContent).toContain('JELLYFIN · Studio Jellyfin');
		expect(linkedRows.textContent).toContain('elena_jf');
		expect(within(linksCard).queryByRole('button', { name: 'Manage Media Links' })).toBeNull();

		cleanup();
		authStore.principal = { ...linkedUserPrincipal, username: 'admin', role: 'ADMIN', email: null };
		render(SettingsPage);
		const adminIdentity = screen.getByRole('region', { name: 'Identity & Account' });
		expect(Array.from(adminIdentity.querySelectorAll('[data-badge="tag"]'), (t) => t.textContent?.trim())).toEqual([
			'Admin'
		]);
		expect(screen.getByRole('button', { name: 'Manage Media Links' })).toBeTruthy();
	});

	it('expands avatar dropzone on Account tab, validates, uploads via picker and drop, optimizes via OffscreenCanvas, and removes custom avatars', async () => {
		window.history.replaceState(null, '', '/settings#account');
		const fetchMock = vi.fn(async () =>
			new Response(
				JSON.stringify({
					...linkedUserPrincipal,
					hasCustomAvatar: true,
					avatarUrl: '/api/v1/users/acc-elena/avatar?v=7'
				}),
				{ status: 200, headers: { 'Content-Type': 'application/json' } }
			)
		);
		vi.stubGlobal('fetch', fetchMock);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce(ok({ ...linkedUserPrincipal }));

		render(SettingsPage);

		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		const avatarToggle = within(identity).getByRole('button', { name: 'Change profile picture' });
		expect(within(identity).getByRole('button', { name: 'Change photo' })).toBeTruthy();
		expect(avatarToggle.getAttribute('aria-expanded')).toBe('false');

		await fireEvent.click(avatarToggle);
		expect(avatarToggle.getAttribute('aria-expanded')).toBe('true');
		const dropZone = within(identity).getByRole('group', { name: 'Profile Avatar' });

		// Escape closes dropzone and restores focus to avatar trigger
		await fireEvent.keyDown(dropZone, { key: 'Escape' });
		await waitFor(() => {
			expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();
			expect(document.activeElement).toBe(avatarToggle);
		});

		await fireEvent.click(within(identity).getByRole('button', { name: 'Change photo' }));
		const reopenedForUpload = within(identity).getByRole('group', { name: 'Profile Avatar' });
		const fileInput = within(reopenedForUpload).getByLabelText('Upload Avatar') as HTMLInputElement;

		// Reject unsupported file type
		const gif = new File([new Uint8Array([0x47, 0x49, 0x46])], 'me.gif', { type: 'image/gif' });
		await fireEvent.change(fileInput, { target: { files: [gif] } });
		expect(within(identity).getByRole('alert').textContent).toContain('PNG, JPEG, or WebP');
		expect(fetchMock).not.toHaveBeenCalled();

		// Valid PNG upload
		const png = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'me.png', { type: 'image/png' });
		await fireEvent.change(fileInput, { target: { files: [png] } });
		await waitFor(() => {
			expect(fetchMock).toHaveBeenCalledWith('/api/v1/auth/me/avatar', {
				method: 'PUT',
				credentials: 'include',
				headers: { 'Content-Type': 'image/png' },
				body: png
			});
			expect(within(identity).getByRole('status').textContent).toContain('Avatar updated');
		});
		expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();

		// Remove custom avatar requires confirmation via ConfirmDestructiveButton
		await fireEvent.click(avatarToggle);
		await fireEvent.click(within(identity).getByRole('button', { name: 'Remove photo' }));
		const removeConfirm = await screen.findByRole('dialog', { name: 'Remove custom photo?' });
		expect(deleteSpy).not.toHaveBeenCalled();
		await fireEvent.click(within(removeConfirm).getByRole('button', { name: 'Remove photo' }));
		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/auth/me/avatar');
			expect(within(identity).getByRole('status').textContent).toContain('Custom avatar removed');
		});

		// Drag-and-drop WebP upload
		await fireEvent.click(avatarToggle);
		const reopenedDropZone = within(identity).getByRole('group', { name: 'Profile Avatar' });
		const webp = new File([new Uint8Array([0x52, 0x49, 0x46, 0x46])], 'me.webp', { type: 'image/webp' });
		await fireEvent.drop(reopenedDropZone, { dataTransfer: { files: [webp] } });
		await waitFor(() => {
			expect(fetchMock).toHaveBeenLastCalledWith('/api/v1/auth/me/avatar', {
				method: 'PUT',
				credentials: 'include',
				headers: { 'Content-Type': 'image/webp' },
				body: webp
			});
			expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();
		});

		// Oversized JPEG optimized via OffscreenCanvas to WebP
		const closeSpy = vi.fn();
		const drawImageSpy = vi.fn();
		vi.stubGlobal(
			'createImageBitmap',
			vi.fn(async () => ({ width: 2048, height: 2048, close: closeSpy }))
		);
		class MockOffscreenCanvas {
			width: number;
			height: number;
			constructor(width: number, height: number) {
				this.width = width;
				this.height = height;
			}
			getContext() {
				return {
					imageSmoothingEnabled: false,
					imageSmoothingQuality: 'low',
					drawImage: drawImageSpy
				};
			}
			async convertToBlob(opts?: { type?: string }) {
				return new Blob([new Uint8Array([0x52, 0x49, 0x46, 0x46, 0x00, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50])], {
					type: opts?.type ?? 'image/webp'
				});
			}
		}
		vi.stubGlobal('OffscreenCanvas', MockOffscreenCanvas);

		await fireEvent.click(avatarToggle);
		const resizedInput = within(identity).getByLabelText('Upload Avatar') as HTMLInputElement;
		const oversizedJpeg = new File([new Uint8Array(600 * 1024)], 'camera.jpg', { type: 'image/jpeg' });
		await fireEvent.change(resizedInput, { target: { files: [oversizedJpeg] } });

		await waitFor(() => {
			const lastCall = fetchMock.mock.calls.at(-1) as unknown as [string, RequestInit];
			expect(lastCall[0]).toBe('/api/v1/auth/me/avatar');
			expect(lastCall[1].headers).toEqual({ 'Content-Type': 'image/webp' });
			expect((lastCall[1].body as File).name).toBe('camera.webp');
		});
		expect(drawImageSpy).toHaveBeenCalledWith(expect.anything(), 0, 0, 512, 512);
		expect(closeSpy).toHaveBeenCalledTimes(1);
	});

	it('validates Change Password on Security tab, renders SSO notice for OIDC, and warns on Sign Out when another tab has unsaved changes', async () => {
		const postSpy = vi
			.spyOn(api, 'POST')
			.mockResolvedValueOnce({ response: new Response(null, { status: 204 }) } as never)
			.mockResolvedValueOnce({ response: new Response(null, { status: 204 }) } as never);

		render(SettingsPage);

		// Make an unsaved preference change on Preferences tab, then switch to Security tab
		const display = screen.getByRole('region', { name: 'Display & Analytics' });
		await fireEvent.click(within(display).getByRole('radio', { name: '12-hour' }));
		await fireEvent.click(screen.getByRole('tab', { name: 'Security' }));

		const security = screen.getByRole('region', { name: 'Security & Session' });
		expect(within(security).getByRole('form', { name: 'Change Password' })).toBeTruthy();

		const currentInput = within(security).getByLabelText('Current Password') as HTMLInputElement;
		const newInput = within(security).getByLabelText('New Password') as HTMLInputElement;
		const confirmInput = within(security).getByLabelText('Confirm New Password') as HTMLInputElement;
		const updateBtn = within(security).getByRole('button', { name: 'Update Password' }) as HTMLButtonElement;

		// Disabled while empty + password visibility toggle works + proactive session sign-out notice visible
		expect(updateBtn.disabled).toBe(true);
		expect(security.textContent).toContain('Updating your password signs out other active sessions.');
		expect(currentInput.type).toBe('password');
		await fireEvent.click(within(security).getByRole('button', { name: 'Show current password' }));
		expect(currentInput.type).toBe('text');
		await fireEvent.click(within(security).getByRole('button', { name: 'Hide current password' }));
		expect(currentInput.type).toBe('password');

		const fixtureCurrent = ['Test', 'Current', '0001'].join('');
		const fixtureNext = ['Test', 'Updated', '0002'].join('');
		const fixtureMismatch = ['Test', 'Mismatch', '0003'].join('');

		// Weak password caught client-side with aria-invalid + focus
		await fireEvent.input(currentInput, { target: { value: fixtureCurrent } });
		await fireEvent.input(newInput, { target: { value: 'weak' } });
		await fireEvent.input(confirmInput, { target: { value: 'weak' } });
		expect(updateBtn.disabled).toBe(false);
		await fireEvent.click(updateBtn);
		expect(within(security).getByRole('alert').textContent).toContain('12 characters');
		expect(newInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(newInput);
		expect(postSpy).not.toHaveBeenCalled();

		// Mismatch caught client-side
		await fireEvent.input(newInput, { target: { value: fixtureNext } });
		await fireEvent.input(confirmInput, { target: { value: fixtureMismatch } });
		await fireEvent.click(updateBtn);
		expect(within(security).getByRole('alert').textContent).toContain('do not match');
		expect(confirmInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(confirmInput);
		expect(postSpy).not.toHaveBeenCalled();

		// Valid submission succeeds
		await fireEvent.input(confirmInput, { target: { value: fixtureNext } });
		await fireEvent.click(updateBtn);
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/me/password', {
				body: { currentPassword: fixtureCurrent, newPassword: fixtureNext }
			});
			expect(within(security).getByRole('status').textContent).toContain('Password updated');
		});

		// Inline Sign Out confirmation names the exact dirty section from Preferences tab
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		const confirmation = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		expect(confirmation.textContent).toContain('Your unsaved changes in Display & Analytics will be lost.');

		// Cancel & Escape dismiss confirmation
		await fireEvent.click(within(confirmation).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(within(security).queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		await fireEvent.keyDown(within(security).getByRole('group', { name: 'Sign out of Miru?' }), { key: 'Escape' });
		await waitFor(() => expect(within(security).queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());

		// Confirm sign out logs out and redirects to /login
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		await fireEvent.click(
			within(within(security).getByRole('group', { name: 'Sign out of Miru?' })).getByRole('button', {
				name: 'Sign Out'
			})
		);
		await waitFor(() => {
			expect(postSpy).toHaveBeenLastCalledWith('/api/v1/auth/logout');
			expect(goto).toHaveBeenCalledWith('/login');
		});
		expect(authStore.authenticated).toBe(false);

		// OIDC account renders calm SSO password notice with custom provider name
		cleanup();
		window.history.replaceState(null, '', '/settings#security');
		authStore.authMode = 'oidc';
		authStore.oidcDisplayName = 'Authentik';
		authStore.principal = { ...linkedUserPrincipal, authProvider: 'OIDC' };
		render(SettingsPage);
		const ssoSecurity = screen.getByRole('region', { name: 'Security & Session' });
		expect(within(ssoSecurity).queryByRole('form', { name: 'Change Password' })).toBeNull();
		expect(ssoSecurity.textContent).toContain('Authentik account');
		expect(ssoSecurity.textContent).toContain(
			'Password changes are unavailable for Authentik accounts; credentials are managed by Authentik.'
		);
	});
});
