import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { api } from '$api/client';
import type { PersonalHighlightsResponse, PrincipalResponse, WrappedPatternDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { authStore } from '$stores/auth.svelte';
import { mediaDetailsModal } from '$stores/mediaDetails.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { themeStore } from '$stores/theme.svelte';
import ProfilePage from './+page.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

function makeHighlightsResponse(
	overrides: Partial<PersonalHighlightsResponse> = {}
): PersonalHighlightsResponse {
	return {
		window: 'evergreen',
		title: 'Your Highlights',
		theme: null,
		isYearInReviewSeason: false,
		yearInReviewYear: 2025,
		patterns: [],
		computedAtMs: Date.now(),
		...overrides
	};
}

const samplePatterns: WrappedPatternDto[] = [
	{
		id: 'pat-festive',
		kind: 'holiday_ritual',
		family: 'seasonal',
		theme: 'festive',
		headline: 'Festive Rewatch Ritual',
		subtitle: 'You revisited holiday favorites across December evenings.',
		metricLabel: '4 holiday films',
		surpriseScore: 94,
		mediaRef: {
			serverId: 'srv-plex',
			ratingKey: 'rk-diehard',
			mediaType: 'movie',
			title: 'Die Hard',
			year: 1988,
			mediaAvailable: true
		}
	},
	{
		id: 'pat-night-owl',
		kind: 'night_owl',
		family: 'habits',
		theme: 'halloween',
		headline: 'Late-Night Thriller Streak',
		subtitle: 'Most October sessions wrapped up after midnight.',
		metricLabel: '1:15 AM avg',
		surpriseScore: 88,
		mediaRef: null
	},
	{
		id: 'pat-third-hidden',
		kind: 'favorite_decade',
		family: 'library_era',
		theme: 'spring',
		headline: 'Third Pattern Should Be Sliced Out',
		subtitle: 'Only top 2 patterns should appear on Profile.',
		metricLabel: '9 plays',
		surpriseScore: 70,
		mediaRef: null
	}
];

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
		clearRouteCache();
		vi.spyOn(api, 'GET').mockResolvedValue(ok(makeHighlightsResponse()));
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.localEnabled = true;
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLogoutUrl = null;
		authStore.principal = { ...linkedUserPrincipal };
		preferencesStore.closeModal();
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
		preferencesStore.closeModal();
		authStore.principal = null;
		authStore.authMode = 'local';
		authStore.oidcEnabled = false;
		authStore.oidcDisplayName = 'SSO';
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
		expect(userLink.querySelector('.miru-seasonal-shimmer')).toBeNull();
		expect(userLink.querySelector('[data-badge="tag"]')).toBeNull();

		// In-season (Dec 15): applies calm pine seasonal accent, soft shimmer badge, and year tag
		cleanup();
		vi.setSystemTime(new Date(2026, 11, 15));
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'festive',
					title: 'Festive Season',
					theme: 'festive',
					isYearInReviewSeason: true,
					yearInReviewYear: 2026,
					patterns: []
				})
			)
		);
		authStore.principal = { ...linkedUserPrincipal, role: 'ADMIN', linkedMediaUserIds: ['u-plex'] };
		render(ProfilePage);
		const seasonalLink = screen.getByRole('link', { name: /Year in Review/ });
		expect(seasonalLink.getAttribute('href')).toBe('/wrapped?year=2026');
		expect(seasonalLink.textContent).toContain('View your annual playback highlights');
		expect(seasonalLink.textContent).toContain('2026');
		expect(seasonalLink.querySelector('.miru-seasonal-sparkle')).toBeTruthy();
		expect(seasonalLink.querySelector('.miru-seasonal-shimmer')).toBeTruthy();
		expect(seasonalLink.querySelector('[data-badge="tag"]')?.className).toContain('text-cyan-hi');

		// Unlinked ADMIN sees server-wide subtitle
		cleanup();
		authStore.principal = { ...linkedUserPrincipal, role: 'ADMIN', linkedMediaUserIds: [] };
		render(ProfilePage);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View server-wide annual playback highlights'
		);

		// Unlinked regular USER does not see Year in Review card or Live Activity highlights preference toggle
		cleanup();
		authStore.principal = { ...linkedUserPrincipal, role: 'USER', linkedMediaUserIds: [] };
		render(ProfilePage);
		expect(screen.queryByRole('link', { name: /Year in Review/ })).toBeNull();
		expect(screen.queryByRole('switch', { name: 'Show highlights on Live Activity' })).toBeNull();

		// AUTH_MODE=none with persisted no-auth admin shows Identity & Media Links + Display & Analytics, hides Security & Session, and unlocks personal highlights once linked
		cleanup();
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
		render(ProfilePage);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View server-wide annual playback highlights'
		);
		const noAuthIdentity = screen.getByRole('region', { name: 'Identity & Account' });
		expect(noAuthIdentity.textContent).toContain('Admin');
		expect(noAuthIdentity.textContent).toContain('No-auth admin');
		expect(noAuthIdentity.textContent).not.toContain('__miru_noauth_admin__');
		expect(screen.getByRole('button', { name: 'Manage Media Links' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Security & Session' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Sign Out' })).toBeNull();
		expect(screen.queryByRole('switch', { name: 'Show highlights on Live Activity' })).toBeNull();
		expect(screen.getByRole('heading', { name: 'Display & Analytics' })).toBeTruthy();
		expect(screen.getByRole('button', { name: /Appearance & Motion/ })).toBeTruthy();

		// Once linked in AUTH_MODE=none, personal Year in Review subtitle & Live Activity highlights toggle unlock
		cleanup();
		authStore.principal = {
			...authStore.principal,
			linkedMediaUserIds: ['u-plex-1']
		};
		render(ProfilePage);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View your annual playback highlights'
		);
		expect(screen.getByRole('switch', { name: 'Show highlights on Live Activity' })).toBeTruthy();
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

	it('uses a full-width responsive xl:grid-cols-2 layout without max-w-3xl, launches Quick Preferences for Appearance & Motion, and persists Display & Analytics without clobbering Quick Preferences', async () => {
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) => ({
			data: { ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() },
			response: new Response(null, { status: 200 })
		})) as never);

		const { container } = render(ProfilePage);

		// No narrow max-w-3xl cap; wide desktop uses 2-column grid with Identity+Security in col 1 and Display & Analytics in col 2
		expect(container.querySelector('.max-w-3xl')).toBeNull();
		const grid = container.querySelector('.xl\\:grid-cols-2')!;
		expect(grid).toBeTruthy();
		expect(grid.children).toHaveLength(2);
		expect(within(grid.children[0] as HTMLElement).getByRole('heading', { name: 'Identity & Account' })).toBeTruthy();
		expect(within(grid.children[0] as HTMLElement).getByRole('heading', { name: 'Security & Session' })).toBeTruthy();
		expect(within(grid.children[1] as HTMLElement).getByRole('heading', { name: 'Display & Analytics' })).toBeTruthy();

		const section = screen.getByRole('region', { name: 'Display & Analytics' });

		// Theme & Motion controls live exclusively in Quick Preferences, not duplicated on /profile
		expect(within(section).queryByRole('radiogroup', { name: 'Color theme' })).toBeNull();
		expect(within(section).queryByRole('radiogroup', { name: 'Animation preference' })).toBeNull();
		expect(within(section).queryByRole('switch', { name: 'Smooth Live Progress' })).toBeNull();

		// 1-tap Appearance & Motion launcher sits outside the form, displays live active summary, and opens Quick Preferences
		const launcher = within(section).getByRole('button', { name: /Appearance & Motion/ });
		expect(launcher.closest('form')).toBeNull();
		expect(launcher.textContent).toContain(`System (${themeStore.systemTheme}) · System motion`);
		await fireEvent.click(launcher);
		expect(preferencesStore.modalOpen).toBe(true);
		expect(putSpy).not.toHaveBeenCalled();
		preferencesStore.closeModal();

		// Summary reacts live to Quick Preferences updates (theme, motion, smooth progress)
		preferencesStore.prefs = {
			...preferencesStore.prefs,
			theme: 'dark',
			motionPreference: 'reduced',
			smoothLiveProgress: false
		};
		await waitFor(() => {
			expect(launcher.textContent).toContain('Dark · Reduced motion');
			expect(launcher.textContent).not.toContain('Smooth progress');
		});

		const previewRow = within(section).getByText('Preview').parentElement!;
		expect(previewRow.textContent).toContain('ago');

		// Edit all 6 Display & Analytics fields on /profile (including explicit Timezone)
		await fireEvent.click(within(section).getByRole('radio', { name: '12-hour' }));
		await fireEvent.click(within(section).getByLabelText('Date layout'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'MMM D, YYYY (US)' }));
		await fireEvent.click(within(section).getByLabelText('Timezone'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'America/New_York' }));
		await fireEvent.click(within(section).getByRole('switch', { name: 'Relative Timestamps' }));
		expect(previewRow.textContent).not.toContain('ago');
		await fireEvent.click(within(section).getByRole('radio', { name: '90d' }));
		await fireEvent.click(within(section).getByRole('radio', { name: 'Watch time' }));
		expect(within(section).getByText('Unsaved changes')).toBeTruthy();

		// Simulate Quick Preferences saving Light + Full + Smooth Progress while /profile has unsaved display changes
		preferencesStore.prefs = {
			...preferencesStore.prefs,
			theme: 'light',
			motionPreference: 'full',
			smoothLiveProgress: true
		};
		await waitFor(() => {
			expect(launcher.textContent).toContain('Light · Full motion · Smooth progress');
		});

		// Saving /profile merges with latest preferencesStore.prefs so Quick Preferences fields are never clobbered
		await fireEvent.click(within(section).getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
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
			expect(within(section).getByRole('status').textContent).toContain('Preferences saved');
		});
		expect(preferencesStore.prefs.timeFormat).toBe('12h');
		expect(preferencesStore.prefs.theme).toBe('light');
		expect(preferencesStore.prefs.motionPreference).toBe('full');
		expect(preferencesStore.prefs.smoothLiveProgress).toBe(true);
		expect(preferencesStore.prefs.timeZone).toBe('America/New_York');

		// Switching Timezone back to Auto sends timeZone: "" to clear server value back to null
		await fireEvent.click(within(section).getByLabelText('Timezone'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: /^Auto/i }));
		await fireEvent.click(within(section).getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({
					timeZone: ''
				})
			});
		});
		expect(preferencesStore.prefs.timeZone).toBeNull();
	});

	it('validates and submits Change Password for LOCAL accounts and shows calm SSO password notice for OIDC accounts', async () => {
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

		// OIDC account with default display name ('SSO') shows calm SSO password notice + top divider above Sign Out
		cleanup();
		authStore.authMode = 'oidc';
		authStore.oidcDisplayName = 'SSO';
		authStore.principal = {
			...linkedUserPrincipal,
			authProvider: 'OIDC'
		};
		render(ProfilePage);
		expect(screen.getByRole('region', { name: 'Identity & Account' }).textContent).toContain('@elena · SSO');
		const ssoSecurity = screen.getByRole('region', { name: 'Security & Session' });
		expect(within(ssoSecurity).queryByRole('form', { name: 'Change Password' })).toBeNull();
		expect(ssoSecurity.textContent).toContain('Change Password');
		expect(ssoSecurity.textContent).toContain('SSO account');
		expect(ssoSecurity.textContent).toContain(
			'Password changes are unavailable for SSO accounts; credentials are managed by your SSO provider.'
		);
		const signOutBtn = within(ssoSecurity).getByRole('button', { name: 'Sign Out' });
		expect(signOutBtn.closest('div.border-t')).toBeTruthy();

		// OIDC account with custom provider display name (e.g. 'Authentik') uses provider name in heading & body
		cleanup();
		authStore.oidcDisplayName = 'Authentik';
		render(ProfilePage);
		const customSsoSecurity = screen.getByRole('region', { name: 'Security & Session' });
		expect(customSsoSecurity.textContent).toContain('Authentik account');
		expect(customSsoSecurity.textContent).toContain(
			'Password changes are unavailable for Authentik accounts; credentials are managed by Authentik.'
		);
	});

	it('confirms before signing out, warns about unsaved changes, and supports Cancel, Escape, and confirmed logout', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(ProfilePage);

		const security = screen.getByRole('region', { name: 'Security & Session' });
		const prefs = screen.getByRole('region', { name: 'Display & Analytics' });

		// Make an unsaved preference change first
		await fireEvent.click(within(prefs).getByRole('radio', { name: '12-hour' }));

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

		// Confirm sign out logs out and navigates to /login
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign Out' }));
		const confirmFinal = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		await fireEvent.click(within(confirmFinal).getByRole('button', { name: 'Sign Out' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/logout');
			expect(goto).toHaveBeenCalledWith('/login');
		});
		expect(authStore.authenticated).toBe(false);
	});

	it('renders calendar-gated Timely Personal Highlights outside Dec 1–Jan 7 with seasonal title, up to 3 patterns, Past Years in Review link, and routeCache reuse', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 9, 20)); // Oct 20 (Spooky Season)
		const browserTz = Intl.DateTimeFormat().resolvedOptions().timeZone;
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'halloween',
					title: 'Spooky Season',
					theme: 'halloween',
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: samplePatterns
				})
			)
		);

		// 1. Default Auto timezone sends browser timezone to /api/v1/stats/highlights/current
		render(ProfilePage);

		const region = await screen.findByRole('region', { name: /Spooky Season/ });
		expect(region.getAttribute('data-highlights-window')).toBe('halloween');
		expect(getSpy).toHaveBeenCalledTimes(1);
		expect(getSpy).toHaveBeenCalledWith('/api/v1/stats/highlights/current', {
			params: {
				query: {
					...(browserTz ? { tz: browserTz } : {})
				}
			},
			signal: expect.any(AbortSignal)
		});

		// Outside Dec 1–Jan 7: renders up to 3 patterns + quiet Past Years in Review archive link
		expect(within(region).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(within(region).getByText('4 holiday films')).toBeTruthy();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();
		expect(within(region).getByText('1:15 AM avg')).toBeTruthy();
		expect(within(region).getByText('Third Pattern Should Be Sliced Out')).toBeTruthy();
		expect(region.querySelector('[data-pattern-theme="festive"]')).toBeTruthy();
		expect(region.querySelector('[data-pattern-theme="halloween"]')).toBeTruthy();

		const archiveLink = within(region).getByRole('link', { name: /Past Years in Review/ });
		expect(archiveLink.getAttribute('href')).toBe('/wrapped');

		// 2. Revisiting /profile reuses routeCache instantly with zero extra API requests
		cleanup();
		render(ProfilePage);
		const cachedRegion = screen.getByRole('region', { name: /Spooky Season/ });
		expect(within(cachedRegion).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(getSpy).toHaveBeenCalledTimes(1);

		// 3. Explicit timezone preference overrides browser timezone and renders evergreen fallback title
		cleanup();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES, timeZone: 'Asia/Tokyo' };
		getSpy.mockResolvedValueOnce(
			ok(
				makeHighlightsResponse({
					window: 'evergreen',
					title: 'Your Highlights',
					theme: null,
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: [samplePatterns[1]]
				})
			)
		);
		render(ProfilePage);
		const evergreenRegion = await screen.findByRole('region', { name: /Your Highlights/ });
		expect(evergreenRegion.getAttribute('data-highlights-window')).toBe('evergreen');
		expect(getSpy).toHaveBeenCalledTimes(2);
		expect(getSpy).toHaveBeenLastCalledWith('/api/v1/stats/highlights/current', {
			params: {
				query: {
					tz: 'Asia/Tokyo'
				}
			},
			signal: expect.any(AbortSignal)
		});
		expect(within(evergreenRegion).getByRole('link', { name: /Past Years in Review/ }).getAttribute('href')).toBe(
			'/wrapped'
		);
	});

	it('spotlights Year in Review with top 2 patterns and /wrapped?year= link during Dec 1–Jan 7', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 11, 15)); // Dec 15 (Year in Review season)
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'festive',
					title: 'Festive Season',
					theme: 'festive',
					isYearInReviewSeason: true,
					yearInReviewYear: 2026,
					patterns: samplePatterns
				})
			)
		);

		render(ProfilePage);

		const region = await screen.findByRole('region', { name: /Year in Review/ });
		expect(within(region).getByText('2026')).toBeTruthy();
		expect(within(region).getByText('Festive Rewatch Ritual')).toBeTruthy();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();
		// During Year in Review spotlight, top 2 patterns are shown
		expect(within(region).queryByText('Third Pattern Should Be Sliced Out')).toBeNull();
		const seeAllLink = within(region).getByRole('link', { name: /See all in Year in Review/ });
		expect(seeAllLink.getAttribute('href')).toBe('/wrapped?year=2026');
	});

	it('opens MediaDetailsModal when clicking a surfaced pattern with mediaRef and leaves non-media patterns static', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'autumn',
					title: 'Autumn Return',
					theme: 'autumn',
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: samplePatterns
				})
			)
		);
		const openSpy = vi.spyOn(mediaDetailsModal, 'open').mockResolvedValue(undefined);
		vi.spyOn(serversStore, 'byId').mockReturnValue({
			id: 'srv-plex',
			name: 'Home Plex'
		} as never);

		render(ProfilePage);

		const region = await screen.findByRole('region', { name: /Autumn Return/ });
		const clickablePattern = within(region).getByRole('button', { name: /Festive Rewatch Ritual/ });
		await fireEvent.click(clickablePattern);

		expect(openSpy).toHaveBeenCalledWith('rk-diehard', {
			serverId: 'srv-plex',
			mediaAvailable: true,
			title: 'Die Hard',
			serverName: 'Home Plex',
			anchorEl: clickablePattern
		});

		// Pattern without mediaRef is rendered as a non-interactive raised row
		expect(within(region).queryByRole('button', { name: /Late-Night Thriller Streak/ })).toBeNull();
		expect(within(region).getByText('Late-Night Thriller Streak')).toBeTruthy();

		// Generic preference helper copy uses "highlights" instead of "Year in Review"
		expect(
			screen.getByText(
				'Used for timestamps, analytics charts, scheduled task run times, and highlights; overrides browser detection when set.'
			)
		).toBeTruthy();
		expect(
			screen.getByText('Orders Top Watched, heatmaps, breakdowns, and highlights.')
		).toBeTruthy();
	});

	it('falls back cleanly to the compact Year in Review link card when patterns are empty, fetch fails, or user has no linked media activity', async () => {
		vi.useFakeTimers();
		vi.setSystemTime(new Date(2026, 6, 15)); // Jul 15 (off-season)

		// 1. Empty patterns -> compact Year in Review link card, no alert banner
		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce(ok(makeHighlightsResponse()));
		render(ProfilePage);
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(1));
		expect(screen.queryByRole('alert')).toBeNull();
		const compactLink = screen.getByRole('link', { name: /Year in Review/ });
		expect(compactLink.getAttribute('href')).toBe('/wrapped');
		expect(screen.queryByRole('region', { name: 'Year in Review' })).toBeNull();

		// 2. Fetch failure -> non-blocking fallback, no error banner, Year in Review link still works
		cleanup();
		clearRouteCache();
		getSpy.mockRejectedValueOnce(new Error('network offline'));
		render(ProfilePage);
		await waitFor(() => expect(getSpy).toHaveBeenCalledTimes(2));
		expect(screen.queryByRole('alert')).toBeNull();
		expect(screen.getByRole('link', { name: /Year in Review/ }).getAttribute('href')).toBe('/wrapped');

		// 3. Unlinked ADMIN and AUTH_MODE=none do not fire personal highlights requests
		cleanup();
		clearRouteCache();
		getSpy.mockClear();
		authStore.principal = { ...linkedUserPrincipal, role: 'ADMIN', linkedMediaUserIds: [] };
		render(ProfilePage);
		expect(getSpy).not.toHaveBeenCalled();
		expect(screen.getByRole('link', { name: /Year in Review/ }).getAttribute('href')).toBe('/wrapped');

		cleanup();
		authStore.authMode = 'none';
		render(ProfilePage);
		expect(getSpy).not.toHaveBeenCalled();
		expect(screen.getByRole('link', { name: /Year in Review/ }).getAttribute('href')).toBe('/wrapped');
	});

	it('renders per-window Show on Live Activity restore button when dismissed and clears dismissal when re-enabling showDashboardHighlights', async () => {
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');
		vi.spyOn(api, 'GET').mockResolvedValue(
			ok(
				makeHighlightsResponse({
					window: 'halloween',
					windowKey: '2026-10:halloween',
					title: 'Spooky Season',
					theme: 'halloween',
					isYearInReviewSeason: false,
					yearInReviewYear: 2025,
					patterns: samplePatterns
				})
			)
		);
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) =>
			ok({
				...DEFAULT_USER_PREFERENCES,
				...init.body,
				timeZone:
					typeof init.body.timeZone === 'string' && init.body.timeZone.trim()
						? init.body.timeZone.trim()
						: null,
				updatedAtMs: Date.now()
			})) as never);

		render(ProfilePage);

		const highlightsRegion = await screen.findByRole('region', { name: /Spooky Season/ });
		const restoreBtn = within(highlightsRegion).getByRole('button', { name: 'Show on Live Activity' });
		await fireEvent.click(restoreBtn);

		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
		await waitFor(() => {
			expect(within(highlightsRegion).queryByRole('button', { name: 'Show on Live Activity' })).toBeNull();
			expect(within(highlightsRegion).getByRole('status').textContent).toContain('Shown on Live Activity');
		});

		// Toggle Show highlights on Live Activity off and save
		const prefsRegion = screen.getByRole('region', { name: 'Display & Analytics' });
		const highlightsSwitch = within(prefsRegion).getByRole('switch', {
			name: 'Show highlights on Live Activity'
		});
		expect(highlightsSwitch.getAttribute('aria-checked')).toBe('true');
		expect(highlightsSwitch.getAttribute('aria-describedby')).toBe('profile-dashboard-highlights-desc');
		expect(
			within(prefsRegion).getByText(
				'Display timely personal highlights below Recently Watched on Live Activity.'
			)
		).toBeTruthy();

		await fireEvent.click(highlightsSwitch);
		expect(highlightsSwitch.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(within(prefsRegion).getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ showDashboardHighlights: false })
			});
		});
		expect(preferencesStore.prefs.showDashboardHighlights).toBe(false);

		// Even if a window key is in localStorage while preference is false, restore button stays hidden
		cleanup();
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');
		render(ProfilePage);
		const regionWhileOff = await screen.findByRole('region', { name: /Spooky Season/ });
		expect(within(regionWhileOff).queryByRole('button', { name: 'Show on Live Activity' })).toBeNull();

		// Re-enabling Show highlights on Live Activity and saving clears any dismissed window key
		const prefsWhileOff = screen.getByRole('region', { name: 'Display & Analytics' });
		const switchWhileOff = within(prefsWhileOff).getByRole('switch', {
			name: 'Show highlights on Live Activity'
		});
		expect(switchWhileOff.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(switchWhileOff);
		await fireEvent.click(within(prefsWhileOff).getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ showDashboardHighlights: true })
			});
		});
		expect(preferencesStore.prefs.showDashboardHighlights).toBe(true);
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();
		expect(within(regionWhileOff).queryByRole('button', { name: 'Show on Live Activity' })).toBeNull();
	});
});
