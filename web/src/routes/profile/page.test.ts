import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { api } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { themeStore } from '$stores/theme.svelte';
import ProfilePage from './+page.svelte';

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
	authSource: 'SESSION_COOKIE',
	authProvider: 'LOCAL',
	displayName: 'Elena P',
	hasCustomDisplayName: false,
	avatarUrl: '/api/v1/users/u-plex/avatar',
	hasCustomAvatar: false
};

describe('Profile page (/profile)', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		authStore.authMode = 'local';
		authStore.oidcEnabled = false;
		authStore.oidcLogoutUrl = null;
		authStore.principal = { ...linkedUserPrincipal };
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
		cleanup();
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.oidcEnabled = false;
		authStore.oidcLogoutUrl = null;
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
	});

	it('renders Year in Review card year-round with seasonal accent during Dec 1–Jan 7 and hides it for unlinked non-admin users', () => {
		vi.useFakeTimers();
		// Off-season (Jul 15): Year in Review card is still present without seasonal year pill/sparkle
		vi.setSystemTime(new Date(2026, 6, 15));
		render(ProfilePage);
		const userLink = screen.getByRole('link', { name: /Year in Review/ });
		expect(userLink.getAttribute('href')).toBe('/wrapped');
		expect(userLink.textContent).toContain('View your annual playback highlights');
		expect(userLink.querySelector('.miru-seasonal-sparkle')).toBeNull();
		expect(userLink.querySelector('[data-badge="tag"]')).toBeNull();

		// In-season (Dec 15): applies subtle seasonal accent + year tag
		cleanup();
		vi.setSystemTime(new Date(2026, 11, 15));
		authStore.principal = { ...linkedUserPrincipal, role: 'ADMIN', linkedMediaUserIds: ['u-plex'] };
		render(ProfilePage);
		const seasonalLink = screen.getByRole('link', { name: /Year in Review/ });
		expect(seasonalLink.textContent).toContain('View your annual playback highlights');
		expect(seasonalLink.textContent).toContain('2026');
		expect(seasonalLink.querySelector('.miru-seasonal-sparkle')).toBeTruthy();

		// Unlinked ADMIN sees server-wide subtitle
		cleanup();
		authStore.principal = { ...linkedUserPrincipal, role: 'ADMIN', linkedMediaUserIds: [] };
		render(ProfilePage);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View server-wide annual playback highlights'
		);

		// Unlinked regular USER does not see Year in Review card
		cleanup();
		authStore.principal = { ...linkedUserPrincipal, role: 'USER', linkedMediaUserIds: [] };
		render(ProfilePage);
		expect(screen.queryByRole('link', { name: /Year in Review/ })).toBeNull();

		// AUTH_MODE=none sees server-wide subtitle and hides Identity & Security sections
		cleanup();
		authStore.authMode = 'none';
		authStore.principal = {
			...linkedUserPrincipal,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'DEV_BYPASS',
			authProvider: 'NONE'
		};
		render(ProfilePage);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View server-wide annual playback highlights'
		);
		expect(screen.queryByRole('heading', { name: 'Identity & Account' })).toBeNull();
		expect(screen.queryByRole('heading', { name: 'Security & Session' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Sign Out' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Display, Analytics & Motion' })).toBeTruthy();
	});

	it('renders calm resting identity row and updates or resets Display name while preserving linked placeholder semantics', async () => {
		const patchSpy = vi
			.spyOn(api, 'PATCH')
			.mockResolvedValueOnce(ok({ ...linkedUserPrincipal, displayName: 'Elena K', hasCustomDisplayName: true }))
			.mockResolvedValueOnce(ok({ ...linkedUserPrincipal }));

		render(ProfilePage);

		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		// Resting state: plain middot metadata with no tag pile for regular USER and collapsed upload dropzone
		expect(identity.textContent).toContain('@elena · Local · elena@miru.local');
		expect(identity.querySelectorAll('[data-badge="tag"]')).toHaveLength(0);
		expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();
		expect(within(identity).queryByLabelText('Upload Avatar')).toBeNull();

		const input = within(identity).getByLabelText('Display name') as HTMLInputElement;
		expect(input.value).toBe('');
		expect(input.placeholder).toBe('Elena P');
		expect(within(identity).getByText('Using your media server name. Enter a name to override.')).toBeTruthy();
		expect(within(identity).queryByRole('button', { name: 'Use server name' })).toBeNull();

		// Enter custom name and save
		await fireEvent.input(input, { target: { value: '  Elena K  ' } });
		const saveNameBtn = within(identity).getByRole('button', { name: 'Save' }) as HTMLButtonElement;
		expect(saveNameBtn.disabled).toBe(false);
		await fireEvent.click(saveNameBtn);

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { displayName: 'Elena K' } });
			expect(within(identity).getByRole('status').textContent).toContain('Display name updated');
		});
		expect(authStore.principal?.displayName).toBe('Elena K');
		expect(authStore.principal?.hasCustomDisplayName).toBe(true);
		expect(within(identity).getByText('Shown across Miru instead of your media server name.')).toBeTruthy();

		// Reset custom display name via Use server name button
		const resetBtn = within(identity).getByRole('button', { name: 'Use server name' });
		await fireEvent.click(resetBtn);
		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/profile', {
				body: { clearDisplayName: true }
			});
			expect(within(identity).getByRole('status').textContent).toContain('Custom display name cleared');
		});
		expect(authStore.principal?.hasCustomDisplayName).toBe(false);
		expect(input.value).toBe('');

		// ADMIN renders a single Admin tag beside plain metadata
		cleanup();
		authStore.principal = { ...linkedUserPrincipal, username: 'admin', role: 'ADMIN', email: null };
		render(ProfilePage);
		const adminIdentity = screen.getByRole('region', { name: 'Identity & Account' });
		expect(Array.from(adminIdentity.querySelectorAll('[data-badge="tag"]'), (t) => t.textContent?.trim())).toEqual([
			'Admin'
		]);
		expect(adminIdentity.textContent).toContain('@admin · Local');
	});

	it('expands dashed avatar dropzone on avatar tap, validates, uploads via picker and drag-and-drop, and removes custom avatars', async () => {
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

		render(ProfilePage);

		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		const avatarToggle = within(identity).getByRole('button', { name: 'Change profile picture' });
		expect(avatarToggle.getAttribute('aria-expanded')).toBe('false');
		expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();

		// Tap avatar to reveal dashed dropzone
		await fireEvent.click(avatarToggle);
		expect(avatarToggle.getAttribute('aria-expanded')).toBe('true');
		const dropZone = within(identity).getByRole('group', { name: 'Profile Avatar' });
		expect(dropZone.textContent).toContain('Choose image');
		expect(dropZone.textContent).toContain('PNG, JPEG, or WebP · up to 512 KiB');
		const fileInput = within(dropZone).getByLabelText('Upload Avatar') as HTMLInputElement;

		// Reject unsupported file type (dropzone stays open)
		const gif = new File([new Uint8Array([0x47, 0x49, 0x46])], 'me.gif', { type: 'image/gif' });
		await fireEvent.change(fileInput, { target: { files: [gif] } });
		expect(within(identity).getByRole('alert').textContent).toContain('PNG, JPEG, or WebP');
		expect(fetchMock).not.toHaveBeenCalled();
		expect(within(identity).getByRole('group', { name: 'Profile Avatar' })).toBeTruthy();

		// Valid PNG via file picker uploads immediately and collapses dropzone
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
		expect(authStore.principal?.hasCustomAvatar).toBe(true);
		expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();

		// Re-open dropzone and remove custom avatar via Remove photo
		await fireEvent.click(avatarToggle);
		const removeBtn = within(identity).getByRole('button', { name: 'Remove photo' });
		await fireEvent.click(removeBtn);
		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/auth/me/avatar');
			expect(within(identity).getByRole('status').textContent).toContain('Custom avatar removed');
		});
		expect(authStore.principal?.hasCustomAvatar).toBe(false);

		// Re-open dropzone and verify drag-and-drop upload also works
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
		});
	});

	it('previews theme & motion live, reverts unsaved previews on unmount, and persists all preferences on save', async () => {
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) => ({
			data: { ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() },
			response: new Response(null, { status: 200 })
		})) as never);

		const { unmount } = render(ProfilePage);

		const prefsSection = screen.getByRole('region', { name: 'Display, Analytics & Motion' });
		// Preview Light + Reduced motion without saving
		await fireEvent.click(within(prefsSection).getByRole('radio', { name: 'Light' }));
		await fireEvent.click(within(prefsSection).getByRole('radio', { name: 'Reduced' }));
		expect(themeStore.mode).toBe('light');
		expect(document.documentElement.dataset.motion).toBe('reduced');
		expect(within(prefsSection).getByText('Unsaved changes')).toBeTruthy();

		// Unmounting without saving reverts theme & motion to saved preferences
		unmount();
		expect(themeStore.mode).toBe('system');
		expect(document.documentElement.dataset.motion).toBeUndefined();

		// Re-render, change every preference, verify live preview updates, and save
		render(ProfilePage);
		const section = screen.getByRole('region', { name: 'Display, Analytics & Motion' });
		const previewRow = within(section).getByText('Preview').parentElement!;
		expect(previewRow.textContent).toContain('ago');

		await fireEvent.click(within(section).getByRole('radio', { name: 'Dark' }));
		await fireEvent.click(within(section).getByRole('radio', { name: '12-hour' }));
		await fireEvent.change(within(section).getByLabelText('Date layout'), { target: { value: 'mdy' } });
		await fireEvent.click(within(section).getByRole('switch', { name: 'Relative Timestamps' }));
		expect(previewRow.textContent).not.toContain('ago');
		await fireEvent.click(within(section).getByRole('radio', { name: '90d' }));
		await fireEvent.click(within(section).getByRole('radio', { name: 'Watch time' }));
		await fireEvent.click(within(section).getByRole('radio', { name: 'Full' }));
		await fireEvent.click(within(section).getByRole('switch', { name: 'Smooth Live Progress' }));

		await fireEvent.click(within(section).getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
				body: {
					theme: 'dark',
					timeFormat: '12h',
					dateFormat: 'mdy',
					defaultStatsRange: '90d',
					relativeTimestamps: false,
					analyticsMetric: 'duration',
					motionPreference: 'full',
					smoothLiveProgress: true
				}
			});
			expect(within(section).getByRole('status').textContent).toContain('Preferences saved');
		});
		expect(preferencesStore.prefs.theme).toBe('dark');
		expect(themeStore.mode).toBe('dark');
		expect(document.documentElement.dataset.motion).toBe('full');
	});

	it('validates and submits Change Password for LOCAL accounts and hides it for OIDC accounts', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(ProfilePage);

		const security = screen.getByRole('region', { name: 'Security & Session' });
		expect(within(security).getByRole('form', { name: 'Change Password' })).toBeTruthy();

		const currentInput = within(security).getByLabelText('Current Password') as HTMLInputElement;
		const newInput = within(security).getByLabelText('New Password') as HTMLInputElement;
		const confirmInput = within(security).getByLabelText('Confirm New Password') as HTMLInputElement;
		const updateBtn = within(security).getByRole('button', { name: 'Update Password' });

		const fixtureCurrent = ['Test', 'Current', '0001'].join('');
		const fixtureNext = ['Test', 'Updated', '0002'].join('');
		const fixtureMismatch = ['Test', 'Mismatch', '0003'].join('');

		// Weak password caught client-side
		await fireEvent.input(currentInput, { target: { value: fixtureCurrent } });
		await fireEvent.input(newInput, { target: { value: 'weak' } });
		await fireEvent.input(confirmInput, { target: { value: 'weak' } });
		await fireEvent.click(updateBtn);
		expect(within(security).getByRole('alert').textContent).toContain('12 characters');
		expect(postSpy).not.toHaveBeenCalled();

		// Mismatch caught client-side
		await fireEvent.input(newInput, { target: { value: fixtureNext } });
		await fireEvent.input(confirmInput, { target: { value: fixtureMismatch } });
		await fireEvent.click(updateBtn);
		expect(within(security).getByRole('alert').textContent).toContain('do not match');
		expect(postSpy).not.toHaveBeenCalled();

		// Valid submission succeeds
		await fireEvent.input(confirmInput, { target: { value: fixtureNext } });
		await fireEvent.click(updateBtn);
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/me/password', {
				body: {
					currentPassword: fixtureCurrent,
					newPassword: fixtureNext
				}
			});
			expect(within(security).getByRole('status').textContent).toContain('Password updated');
		});

		// OIDC account hides Change Password but still shows SSO metadata and Sign Out
		cleanup();
		authStore.authMode = 'oidc';
		authStore.principal = {
			...linkedUserPrincipal,
			authProvider: 'OIDC'
		};
		render(ProfilePage);
		expect(screen.getByRole('region', { name: 'Identity & Account' }).textContent).toContain('@elena · SSO');
		expect(screen.queryByRole('form', { name: 'Change Password' })).toBeNull();
		expect(screen.getByRole('button', { name: 'Sign Out' })).toBeTruthy();
	});

	it('confirms before signing out, warns about unsaved changes, and supports Cancel, Escape, and confirmed logout', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(ProfilePage);

		const security = screen.getByRole('region', { name: 'Security & Session' });
		const prefs = screen.getByRole('region', { name: 'Display, Analytics & Motion' });

		// Make an unsaved preference change first
		await fireEvent.click(within(prefs).getByRole('radio', { name: 'Light' }));
		expect(themeStore.mode).toBe('light');

		// Open inline sign-out confirmation
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		const confirmation = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		expect(confirmation.textContent).toContain('Your unsaved changes will be lost.');

		// Cancel closes confirmation and keeps session
		await fireEvent.click(within(confirmation).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(within(security).queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());
		expect(authStore.authenticated).toBe(true);

		// Escape also cancels confirmation
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		const confirmAgain = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		await fireEvent.keyDown(confirmAgain, { key: 'Escape' });
		await waitFor(() => expect(within(security).queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());

		// Confirm sign out logs out, reverts unsaved theme preview, and navigates to /login
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		const confirmFinal = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		await fireEvent.click(within(confirmFinal).getByRole('button', { name: 'Sign Out' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/logout');
			expect(goto).toHaveBeenCalledWith('/login');
		});
		expect(authStore.authenticated).toBe(false);
		expect(themeStore.mode).toBe('system');
	});
});
