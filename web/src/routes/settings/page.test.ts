import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { beforeNavigate, goto } from '$app/navigation';
import { api } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import Toaster from '$components/ui/Toaster.svelte';
import { clearRouteCache, readRouteCache, writeRouteCache } from '$lib/routeCache';
import { HIGHLIGHTS_DISMISSED_STORAGE_KEY } from '$lib/wrappedHighlights';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { serversStore } from '$stores/servers.svelte';
import { themeStore } from '$stores/theme.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import { testPassword, testWeakPassword } from '$testing/testCredentials';
import SettingsPage from './+page.svelte';

let registeredBeforeNavigate: ((nav: unknown) => void) | null = null;

vi.mock('$app/navigation', () => ({
	goto: vi.fn(),
	replaceState: vi.fn((url: string | URL) => {
		window.history.replaceState(null, '', url);
	}),
	beforeNavigate: vi.fn((cb: (nav: unknown) => void) => {
		registeredBeforeNavigate = cb;
	})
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
		registeredBeforeNavigate = null;
		vi.mocked(goto).mockClear();
		vi.mocked(beforeNavigate).mockClear();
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
		capabilitiesStore.features = {
			seerrIntegration: false,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		serversStore.reset();
		preferencesStore.clearLoadedAccount();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		themeStore.setPalette(DEFAULT_USER_PREFERENCES.palette);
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
		preferencesStore.clearLoadedAccount();
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		themeStore.setPalette(DEFAULT_USER_PREFERENCES.palette);
		delete document.documentElement.dataset.motion;
	});

	it('renders BackLink to /profile, URL-synced tabs, and omits Security in AUTH_MODE=none with deep-link fallback', async () => {
		window.history.replaceState(null, '', '/settings#account');
		render(SettingsPage);

		const header = screen.getByTestId('page-header');
		expect(header.parentElement?.className).not.toContain('max-w-3xl');
		expect(within(header).getByRole('heading', { level: 1, name: 'Settings' })).toBeTruthy();
		expect(within(header).getByRole('link', { name: 'Profile' }).getAttribute('href')).toBe('/profile');

		const tablist = screen.getByRole('tablist', { name: 'Settings sections' });
		const tabsBar = screen.getByTestId('settings-tabs-bar');
		expect(tabsBar.dataset.stuck).toBe('false');
		expect(tabsBar.className).toContain('border-transparent');
		const prefsTab = within(tablist).getByRole('tab', { name: 'Preferences' });
		expect(prefsTab.className).toContain('min-h-[30px]');
		const notificationsTab = within(tablist).getByRole('tab', { name: 'Notifications' });
		const accountTab = within(tablist).getByRole('tab', { name: 'Account' });
		const securityTab = within(tablist).getByRole('tab', { name: 'Security' });
		expect(within(tablist).getAllByRole('tab').map((t) => t.textContent?.trim())).toEqual([
			'Preferences',
			'Notifications',
			'Account',
			'Security'
		]);
		expect(accountTab.getAttribute('aria-selected')).toBe('true');
		expect(prefsTab.getAttribute('aria-selected')).toBe('false');
		expect(notificationsTab.getAttribute('aria-selected')).toBe('false');
		expect(securityTab.getAttribute('aria-selected')).toBe('false');

		// Clicking Notifications syncs URL hash
		await fireEvent.click(notificationsTab);
		expect(notificationsTab.getAttribute('aria-selected')).toBe('true');
		expect(window.location.hash).toBe('#notifications');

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
		expect(within(noAuthTablist).getByRole('tab', { name: 'Notifications' })).toBeTruthy();
		expect(within(noAuthTablist).getByRole('tab', { name: 'Account' })).toBeTruthy();
		expect(within(noAuthTablist).queryByRole('tab', { name: 'Security' })).toBeNull();
		await waitFor(() => {
			expect(window.location.hash).toBe('#preferences');
		});

		// Unlinked no-auth admin sees Manage Media Links in Account tab and no Live Activity highlights toggle
		expect(screen.queryByRole('switch', { name: 'Show highlights on Live Activity' })).toBeNull();
		await fireEvent.click(within(noAuthTablist).getByRole('tab', { name: 'Account' }));
		expect(screen.getByRole('region', { name: 'Identity & Account' }).textContent).toContain('Authentication disabled');
		expect(screen.getByRole('region', { name: 'Identity & Account' }).textContent).not.toContain('__miru_noauth_admin__');
		expect(screen.getByRole('button', { name: 'Manage media links' })).toBeTruthy();
		expect(within(screen.getByTestId('page-header')).getByRole('link', { name: /Server & system settings/i }).getAttribute('href')).toBe('/admin');
	});

	it('instant-saves Appearance & Motion with unified compact toast feedback and rolls back with error toast on failure', async () => {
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
		render(Toaster);

		const appearance = screen.getByRole('region', { name: 'Appearance & Motion' });
		expect(appearance.textContent).toContain('System (full)');

		// Change Color Theme -> saves immediately and pushes compact Saved toast
		await fireEvent.click(within(appearance).getByRole('radio', { name: 'Light' }));
		let firstToast: HTMLElement | null = null;
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ theme: 'light' })
			});
			const toast = screen.getByTestId('miru-toast');
			expect(toast.dataset.toastVariant).toBe('compact');
			expect(toast.dataset.toastKey).toBe('settings:preferences:appearance');
			expect(toast.dataset.toastUpdates).toBe('1');
			expect(toast.textContent).toContain('Saved');
			firstToast = toast;
		});
		expect(preferencesStore.prefs.theme).toBe('light');

		// Change Animations -> applies data-motion, updates toast in place (updateCount = 2), shows paused cue, and saves immediately
		const animationsGroup = within(appearance).getByRole('radiogroup', { name: 'Animations' });
		await fireEvent.click(within(animationsGroup).getByRole('radio', { name: 'Reduced' }));
		expect(within(appearance).queryByText('Saving…')).toBeNull();
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ theme: 'light', motionPreference: 'reduced' })
			});
			const nextToast = screen.getByTestId('miru-toast');
			expect(nextToast).toBe(firstToast);
			expect(nextToast.dataset.toastUpdates).toBe('2');
		});
		expect(document.documentElement.dataset.motion).toBe('reduced');
		expect(within(appearance).getByText('Paused in reduced motion')).toBeTruthy();

		// Toggle Smooth live progress with server failure -> rolls back switch and replaces toast with sticky error toast
		const smoothSwitch = within(appearance).getByRole('switch', { name: 'Smooth live progress' });
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('true');
		await fireEvent.click(within(appearance).getByText('Smooth live progress'));
		await waitFor(() => {
			const errorToast = screen.getByTestId('miru-toast');
			expect(errorToast.dataset.toastTone).toBe('error');
			expect(errorToast.textContent).toContain('Database busy');
		});
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('true');
		expect(preferencesStore.prefs.smoothLiveProgress).toBe(true);
	});

	it('instant-saves Display & Analytics with live Preview, Timezone clear, highlights restore, and rollback on error', async () => {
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
		render(Toaster);

		const appearance = screen.getByRole('region', { name: 'Appearance & Motion' });
		expect(appearance.textContent).toContain('System (full)');
		const display = screen.getByRole('region', { name: 'Display & Analytics' });

		const previewRow = within(display).getByText('Preview').parentElement!;
		expect(previewRow.textContent).toContain('ago');

		// No manual Save Preferences button or dirty indicator on instant-save Display & Analytics
		expect(within(display).queryByRole('button', { name: 'Save Preferences' })).toBeNull();
		expect(within(display).queryByText('Unsaved changes')).toBeNull();

		// Edit all Display & Analytics fields -> each persists immediately and updates Preview + compact Saved toast
		await fireEvent.click(within(display).getByRole('radio', { name: '12-hour' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ timeFormat: '12h' })
			});
			const toast = screen.getByTestId('miru-toast');
			expect(toast.dataset.toastVariant).toBe('compact');
			expect(toast.dataset.toastKey).toBe('settings:preferences:display');
			expect(toast.textContent).toContain('Saved');
		});
		expect(screen.queryByRole('tab', { name: /Preferences.*unsaved changes/i })).toBeNull();

		// Non-admin viewer does not see admin-only scheduled task copy in Timezone help text
		expect(display.textContent).not.toContain('scheduled task run times');

		await fireEvent.click(within(display).getByLabelText('Date layout'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: 'MMM D, YYYY (US)' }));
		await fireEvent.click(within(display).getByLabelText('Timezone'));
		const tzSearch = await screen.findByPlaceholderText(/Search city, region, or UTC offset/i);
		await fireEvent.input(tzSearch, { target: { value: 'New_York' } });
		await fireEvent.pointerUp(await screen.findByRole('option', { name: /^America\/New_York/ }));
		await fireEvent.click(within(display).getByRole('switch', { name: 'Relative timestamps' }));
		expect(previewRow.textContent).not.toContain('ago');
		await fireEvent.click(within(display).getByRole('radio', { name: '90d' }));
		await fireEvent.click(within(display).getByRole('radio', { name: 'Watch time' }));

		// Appearance & Motion instant-saves coexist cleanly with Display & Analytics
		await fireEvent.click(within(appearance).getByRole('radio', { name: 'Light' }));
		await fireEvent.click(within(appearance).getByRole('radio', { name: 'Full' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: {
					theme: 'light',
					palette: 'hononeko',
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
		});

		// Switching Timezone to UTC reflects UTC in Preview; switching back to Auto sends timeZone: "" to clear server value back to null
		await fireEvent.click(within(display).getByLabelText('Timezone'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: /^UTC/i }));
		await waitFor(() => {
			expect(previewRow.textContent).toContain('UTC');
		});

		await fireEvent.click(within(display).getByLabelText('Timezone'));
		await fireEvent.pointerUp(await screen.findByRole('option', { name: /^Auto/i }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ timeZone: '' })
			});
		});
		expect(preferencesStore.prefs.timeZone).toBeNull();

		// Re-enabling Show highlights on Live Activity clears any dismissed window key immediately
		const highlightsSwitch = within(display).getByRole('switch', { name: 'Show highlights on Live Activity' });
		await fireEvent.click(highlightsSwitch);
		await waitFor(() => expect(preferencesStore.prefs.showDashboardHighlights).toBe(false));

		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, '2026-10:halloween');
		await fireEvent.click(highlightsSwitch);
		await waitFor(() => expect(preferencesStore.prefs.showDashboardHighlights).toBe(true));
		expect(localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)).toBeNull();

		// Server error rolls back the changed Display & Analytics field and surfaces sticky error toast
		putSpy.mockResolvedValueOnce({
			error: { title: 'Unavailable', detail: 'Database busy', status: 503 },
			response: new Response(null, { status: 503 })
		} as never);
		await fireEvent.click(within(display).getByRole('radio', { name: '7d' }));
		await waitFor(() => {
			const errorToast = screen
				.getAllByTestId('miru-toast')
				.find((el) => el.dataset.toastKey === 'settings:preferences:display');
			expect(errorToast?.dataset.toastTone).toBe('error');
			expect(errorToast?.textContent).toContain('Database busy');
		});
		expect(within(display).getByRole('radio', { name: '90d' }).getAttribute('aria-checked')).toBe('true');
		expect(preferencesStore.prefs.defaultStatsRange).toBe('90d');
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
		expect(identity.textContent).toContain('@elena');
		expect(identity.textContent).toContain('Local');
		expect(identity.textContent).toContain('elena@miru.local');
		expect(identity.querySelectorAll('[data-badge="tag"]')).toHaveLength(0);
		expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();

		const input = within(identity).getByLabelText('Display name') as HTMLInputElement;
		expect(input.value).toBe('');
		expect(input.placeholder).toBe('Elena P');
		expect(
			within(identity).getByText('Inherited from your media server (Elena P). Enter a name to override.')
		).toBeTruthy();
		expect(within(identity).queryByRole('button', { name: 'Use server name' })).toBeNull();

		// Save custom display name (also works via Cmd/Ctrl+S)
		await fireEvent.input(input, { target: { value: '  Elena K  ' } });
		await fireEvent.keyDown(window, { key: 's', ctrlKey: true });
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { displayName: 'Elena K' } });
			expect(within(identity).getByRole('status').textContent).toContain('Display name updated');
		});
		expect(authStore.principal?.displayName).toBe('Elena K');
		expect(authStore.principal?.hasCustomDisplayName).toBe(true);

		// Clearing the custom display name input relabels the submit button to "Use server name"
		await fireEvent.input(input, { target: { value: '' } });
		expect(within(identity).getByRole('button', { name: 'Use server name' }).getAttribute('type')).toBe('submit');

		// While editing an existing custom name, Discard replaces the secondary "Use server name" action
		await fireEvent.input(input, { target: { value: 'Typo' } });
		expect(within(identity).queryByRole('button', { name: 'Use server name' })).toBeNull();
		await fireEvent.click(within(identity).getByRole('button', { name: 'Discard' }));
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
		expect(within(linksCard).queryByRole('button', { name: 'Manage media links' })).toBeNull();

		cleanup();
		authStore.principal = { ...linkedUserPrincipal, username: 'admin', role: 'ADMIN', email: null };
		render(SettingsPage);
		const adminIdentity = screen.getByRole('region', { name: 'Identity & Account' });
		expect(Array.from(adminIdentity.querySelectorAll('[data-badge="tag"]'), (t) => t.textContent?.trim())).toEqual([
			'Admin'
		]);
		expect(screen.getByRole('button', { name: 'Manage media links' })).toBeTruthy();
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
		expect(within(identity).queryByRole('button', { name: 'Change profile picture' })).toBeNull();
		const avatarToggle = within(identity).getByRole('button', { name: 'Change photo' });
		expect(avatarToggle.getAttribute('aria-expanded')).toBe('false');

		await fireEvent.click(avatarToggle);
		expect(avatarToggle.getAttribute('aria-expanded')).toBe('true');
		const dropZone = within(identity).getByRole('group', { name: 'Profile Avatar' });
		expect(document.activeElement).toBe(dropZone);

		// Escape closes dropzone and restores focus to Change photo
		await fireEvent.keyDown(window, { key: 'Escape' });
		await waitFor(() => {
			expect(within(identity).queryByRole('group', { name: 'Profile Avatar' })).toBeNull();
			expect(document.activeElement).toBe(avatarToggle);
		});

		await fireEvent.click(avatarToggle);
		const reopenedForUpload = within(identity).getByRole('group', { name: 'Profile Avatar' });
		const fileInput = within(reopenedForUpload).getByLabelText('Upload Avatar') as HTMLInputElement;
		const fileClickSpy = vi.spyOn(fileInput, 'click').mockImplementation(() => {});
		await fireEvent.click(reopenedForUpload);
		expect(fileClickSpy).toHaveBeenCalledTimes(1);
		fileClickSpy.mockRestore();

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

		// Reopening dropzone clears stale Avatar updated banner
		await fireEvent.click(avatarToggle);
		expect(within(identity).queryByRole('status')).toBeNull();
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

		// Make an unsaved Display name change on Account tab (tab gains title tooltip), then switch to Security tab
		await fireEvent.click(screen.getByRole('tab', { name: 'Account' }));
		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		await fireEvent.input(within(identity).getByLabelText('Display name'), { target: { value: 'Elena Draft' } });
		expect(screen.getByRole('tab', { name: /Account/i }).getAttribute('title')).toBe('Unsaved changes');
		await fireEvent.click(screen.getByRole('tab', { name: 'Security' }));

		const security = screen.getByRole('region', { name: 'Security & Session' });
		expect(within(security).getByRole('form', { name: 'Change password' })).toBeTruthy();

		const currentInput = within(security).getByLabelText('Current password') as HTMLInputElement;
		const newInput = within(security).getByLabelText('New password') as HTMLInputElement;
		const confirmInput = within(security).getByLabelText('Confirm new password') as HTMLInputElement;
		const updateBtn = within(security).getByRole('button', { name: 'Update password' }) as HTMLButtonElement;

		// Disabled while empty + password visibility toggle works + proactive session sign-out notice visible
		expect(updateBtn.disabled).toBe(true);
		expect(security.textContent).toContain('Updating your password signs out other active sessions.');
		expect(currentInput.type).toBe('password');
		await fireEvent.click(within(security).getByRole('button', { name: 'Show current password' }));
		expect(currentInput.type).toBe('text');
		await fireEvent.click(within(security).getByRole('button', { name: 'Hide current password' }));
		expect(currentInput.type).toBe('password');

		const fixtureCurrent = testPassword();
		const fixtureNext = testPassword();
		const fixtureMismatch = testPassword();
		const weakPwd = testWeakPassword();

		// Weak password caught client-side with aria-invalid + focus
		await fireEvent.input(currentInput, { target: { value: fixtureCurrent } });
		await fireEvent.input(newInput, { target: { value: weakPwd } });
		await fireEvent.input(confirmInput, { target: { value: weakPwd } });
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

		// Inline Sign out confirmation names the exact dirty section from Account tab
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign out' }));
		const confirmation = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		expect(confirmation.textContent).toContain('Your unsaved changes in Account (display name) will be lost.');

		// Cancel & Escape dismiss confirmation
		await fireEvent.click(within(confirmation).getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(within(security).queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign out' }));
		await fireEvent.keyDown(within(security).getByRole('group', { name: 'Sign out of Miru?' }), { key: 'Escape' });
		await waitFor(() => expect(within(security).queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());

		// Confirm sign out logs out and redirects to /login
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign out' }));
		await fireEvent.click(
			within(within(security).getByRole('group', { name: 'Sign out of Miru?' })).getByRole('button', {
				name: 'Sign out'
			})
		);
		await waitFor(() => {
			expect(postSpy).toHaveBeenLastCalledWith('/api/v1/auth/logout');
			expect(goto).toHaveBeenCalledWith('/login');
		});
		expect(authStore.authenticated).toBe(false);

		// OIDC account renders Sign-in method notice with custom provider name and SSO sign-out copy
		cleanup();
		window.history.replaceState(null, '', '/settings#security');
		authStore.authMode = 'oidc';
		authStore.oidcDisplayName = 'Authentik';
		authStore.principal = { ...linkedUserPrincipal, authProvider: 'OIDC' };
		render(SettingsPage);
		const ssoSecurity = screen.getByRole('region', { name: 'Security & Session' });
		expect(within(ssoSecurity).queryByRole('form', { name: 'Change password' })).toBeNull();
		expect(ssoSecurity.textContent).toContain('Sign-in method');
		expect(ssoSecurity.textContent).toContain('Authentik account');
		expect(ssoSecurity.textContent).toContain(
			'Signed in via Authentik. Password and account credentials are managed by Authentik.'
		);
		expect(ssoSecurity.textContent).toContain('End your Miru session and sign out via Authentik.');
	});

	it('hardens SPA navigation guard, initial preference load failure, SignOut errors, and password form error recovery', async () => {
		// 1. Initial preferences load failure renders EmptyState with Retry instead of interactive cards
		preferencesStore.loadFailed = true;
		preferencesStore.error = 'Database unavailable';
		preferencesStore.loadedAccountId = null;

		const getSpy = vi.spyOn(api, 'GET').mockResolvedValueOnce(
			ok({ ...DEFAULT_USER_PREFERENCES, timeZone: 'Europe/Helsinki', updatedAtMs: 1_000 })
		);

		render(SettingsPage);
		expect(screen.queryByRole('region', { name: 'Appearance & Motion' })).toBeNull();
		expect(screen.queryByRole('region', { name: 'Display & Analytics' })).toBeNull();
		const loadAlert = screen.getByRole('alert');
		expect(loadAlert.textContent).toContain('Unable to load preferences');
		expect(loadAlert.textContent).toContain('Database unavailable');
		await fireEvent.click(within(loadAlert).getByRole('button', { name: 'Retry' }));
		await waitFor(() => {
			expect(getSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences');
			expect(screen.getByRole('region', { name: 'Appearance & Motion' })).toBeTruthy();
		});

		// 2. SPA beforeNavigate cancels leaving Settings while Display name is dirty and opens ConfirmDialog
		await fireEvent.click(screen.getByRole('tab', { name: 'Account' }));
		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		await fireEvent.input(within(identity).getByLabelText('Display name'), { target: { value: 'Unsaved Name' } });

		const cancelSpy = vi.fn();
		registeredBeforeNavigate?.({
			type: 'link',
			from: { url: new URL('http://localhost/settings#account') },
			to: { url: new URL('http://localhost/profile') },
			cancel: cancelSpy
		});
		expect(cancelSpy).toHaveBeenCalledTimes(1);

		const leaveDialog = await screen.findByRole('dialog', { name: 'Discard unsaved changes?' });
		expect(leaveDialog.textContent).toContain('Account (display name)');
		await fireEvent.click(within(leaveDialog).getByRole('button', { name: 'Discard & leave' }));
		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/profile');
		});

		// 3. Password form: empty confirm on Enter, server 401 flags/focuses Current password, Clear button resets form
		await fireEvent.click(screen.getByRole('tab', { name: 'Security' }));
		const security = screen.getByRole('region', { name: 'Security & Session' });
		const form = within(security).getByRole('form', { name: 'Change password' });
		const currentInput = within(security).getByLabelText('Current password') as HTMLInputElement;
		const newInput = within(security).getByLabelText('New password') as HTMLInputElement;
		const confirmInput = within(security).getByLabelText('Confirm new password') as HTMLInputElement;

		const wrongCurrentPwd = testPassword();
		const strongNewPwd = testPassword();
		await fireEvent.input(currentInput, { target: { value: wrongCurrentPwd } });
		await fireEvent.input(newInput, { target: { value: strongNewPwd } });
		await fireEvent.submit(form);
		expect(within(security).getByRole('alert').textContent).toContain('Please confirm your new password.');
		expect(confirmInput.getAttribute('aria-invalid')).toBe('true');
		expect(document.activeElement).toBe(confirmInput);

		// Server 401 error flags and focuses Current password inline
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			error: { title: 'Unauthorized', detail: 'Current password is incorrect.', status: 401 },
			response: new Response(null, { status: 401 })
		} as never);
		await fireEvent.input(confirmInput, { target: { value: strongNewPwd } });
		await fireEvent.click(within(security).getByRole('button', { name: 'Update password' }));
		await waitFor(() => {
			expect(within(security).getByRole('alert').textContent).toContain('Current password is incorrect.');
			expect(currentInput.getAttribute('aria-invalid')).toBe('true');
			expect(document.activeElement).toBe(currentInput);
		});

		// Clear ghost button resets all password inputs
		await fireEvent.click(within(security).getByRole('button', { name: 'Clear' }));
		expect(currentInput.value).toBe('');
		expect(newInput.value).toBe('');
		expect(confirmInput.value).toBe('');

		// 4. SignOutConfirmation surfaces logout error and stays open instead of swallowing it
		postSpy.mockResolvedValueOnce({
			error: { title: 'Unavailable', detail: 'Session store unreachable', status: 503 },
			response: new Response(null, { status: 503 })
		} as never);
		await fireEvent.click(within(security).getByRole('button', { name: 'Sign out' }));
		const signOutGroup = within(security).getByRole('group', { name: 'Sign out of Miru?' });
		await fireEvent.click(within(signOutGroup).getByRole('button', { name: 'Sign out' }));
		await waitFor(() => {
			expect(within(signOutGroup).getByRole('alert').textContent).toContain('Session store unreachable');
		});
		expect(authStore.authenticated).toBe(true);
		expect(within(security).getByRole('group', { name: 'Sign out of Miru?' })).toBeTruthy();
	});

	it('renders Color palette picker with roving tabindex, inline Telemetry Preview, Undo, Reset to default, and rollback Retry', async () => {
		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never)
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never)
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never)
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never)
			.mockResolvedValueOnce({
				error: { title: 'Unavailable', detail: 'DB read-only', status: 503 },
				response: new Response(null, { status: 503 })
			} as never)
			.mockImplementationOnce((async (_url: string, init: { body: Record<string, unknown> }) =>
				ok({ ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() })) as never);

		render(SettingsPage);
		render(Toaster);

		const appearance = screen.getByRole('region', { name: 'Appearance & Motion' });

		const paletteGroup = within(appearance).getByRole('radiogroup', { name: 'Color palette' });
		const radios = within(paletteGroup).getAllByRole('radio');
		expect(radios).toHaveLength(8);
		expect(paletteGroup.querySelector('[data-palette-option="kintsugi"]')).toBeTruthy();

		// Roving tabindex: only checked Hononeko radio has tabindex=0
		expect(radios[0].getAttribute('aria-checked')).toBe('true');
		expect(radios[0].getAttribute('tabindex')).toBe('0');
		for (const r of radios.slice(1)) {
			expect(r.getAttribute('tabindex')).toBe('-1');
		}
		expect(within(appearance).queryByRole('button', { name: 'Reset to default' })).toBeNull();

		// Inline Telemetry Preview renders all 4 invariant stream-delivery badges + Offline (full labels, no live glow)
		const preview = within(appearance).getByTestId('palette-telemetry-preview');
		expect(preview.className).not.toContain('stream-card-live');
		expect(preview.textContent).toContain('Direct Play');
		expect(preview.textContent).toContain('Direct Stream');
		expect(preview.textContent).toContain('HW Transcode');
		expect(preview.textContent).toContain('SW Transcode');
		expect(preview.textContent).toContain('Offline');
		expect(preview.textContent).not.toContain('Primary');
		expect(within(appearance).getByTestId('active-palette-summary').textContent).not.toMatch(/\((dark|light)\)$/i);

		// 1. Click OLED Cobalt -> persists, updates summary, exposes Reset to default and unified compact Undo toast
		const oledRadio = paletteGroup.querySelector('[data-palette-option="oled-cobalt"]') as HTMLButtonElement;
		await fireEvent.click(oledRadio);
		await waitFor(() => {
			expect(putSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/preferences', {
				body: expect.objectContaining({ palette: 'oled-cobalt' })
			});
			expect(screen.getByRole('button', { name: 'Undo' })).toBeTruthy();
		});
		const savedToastWithUndo = screen.getByTestId('miru-toast');
		expect(savedToastWithUndo.dataset.toastVariant).toBe('compact');
		expect(savedToastWithUndo.dataset.toastKey).toBe('settings:preferences:appearance');
		expect(savedToastWithUndo.textContent).toContain('Saved');
		expect(within(savedToastWithUndo).getByRole('button', { name: 'Undo' })).toBeTruthy();
		expect(document.documentElement.dataset.palette).toBe('oled-cobalt');
		expect(within(appearance).getByTestId('active-palette-summary').textContent).toContain('OLED Cobalt');
		expect(within(appearance).getByRole('button', { name: 'Reset to default' })).toBeTruthy();

		// 2. Click Undo -> reverts back to Hononeko
		await fireEvent.click(screen.getByRole('button', { name: 'Undo' }));
		await waitFor(() => {
			expect(preferencesStore.prefs.palette).toBe('hononeko');
		});
		expect(document.documentElement.dataset.palette).toBeUndefined();

		// 3. Rapid keyboard ArrowRight x2 debounces to a single PUT and preserves Hononeko as Undo origin
		const callsBeforeArrows = putSpy.mock.calls.length;
		radios[0].focus();
		await fireEvent.keyDown(radios[0], { key: 'ArrowRight' });
		await fireEvent.keyDown(radios[1], { key: 'ArrowRight' });
		expect(document.activeElement).toBe(radios[2]);
		expect(document.documentElement.dataset.palette).toBe('oled-cobalt');
		await waitFor(() => {
			expect(preferencesStore.prefs.palette).toBe('oled-cobalt');
			expect(screen.getByRole('button', { name: 'Undo' })).toBeTruthy();
		});
		expect(putSpy.mock.calls.length).toBe(callsBeforeArrows + 1);

		// 4. Reset to default returns to Hononeko
		await fireEvent.click(within(appearance).getByRole('button', { name: 'Reset to default' }));
		await waitFor(() => {
			expect(preferencesStore.prefs.palette).toBe('hononeko');
		});

		// 5. Failed palette PUT reverts visibly, names reverted palette, and offers working Retry in unified error toast
		const nordRadio = paletteGroup.querySelector('[data-palette-option="nord"]') as HTMLButtonElement;
		await fireEvent.click(nordRadio);
		await waitFor(() => {
			const errorToast = screen.getByTestId('miru-toast');
			expect(errorToast.dataset.toastTone).toBe('error');
			expect(errorToast.textContent).toContain('Couldn’t save palette');
			expect(errorToast.textContent).toContain('Reverted to Hononeko.');
			expect(within(errorToast).getByRole('button', { name: 'Retry' })).toBeTruthy();
		});
		expect(preferencesStore.prefs.palette).toBe('hononeko');
		expect(document.documentElement.dataset.palette).toBeUndefined();

		await fireEvent.click(screen.getByRole('button', { name: 'Retry' }));
		await waitFor(() => {
			expect(preferencesStore.prefs.palette).toBe('nord');
			const retrySuccessToast = screen.getByTestId('miru-toast');
			expect(retrySuccessToast.dataset.toastTone).toBe('success');
			expect(retrySuccessToast.dataset.toastVariant).toBe('compact');
		});
		expect(document.documentElement.dataset.palette).toBe('nord');
		expect(toastsStore.items.some((t) => t.tone === 'error')).toBe(false);
	});

	it('preserves unrelated routeCache entries when editing display name while invalidating user queries', async () => {
		window.history.replaceState(null, '', '/settings#account');
		writeRouteCache('libraries:all', ['Movies']);
		writeRouteCache('history:log:all', { items: ['p-1'] });
		writeRouteCache('users:all', ['Elena P']);
		writeRouteCache('user:detail:acc-elena:all', { displayName: 'Elena P' });
		writeRouteCache('history:users:all', ['Elena P']);

		vi.spyOn(api, 'PATCH').mockResolvedValueOnce(
			ok({ ...linkedUserPrincipal, displayName: 'Elena Renamed', hasCustomDisplayName: true })
		);

		render(SettingsPage);

		const identity = screen.getByRole('region', { name: 'Identity & Account' });
		const input = within(identity).getByLabelText('Display name') as HTMLInputElement;
		await fireEvent.input(input, { target: { value: 'Elena Renamed' } });
		await fireEvent.click(within(identity).getByRole('button', { name: 'Save' }));

		await waitFor(() => {
			expect(authStore.principal?.displayName).toBe('Elena Renamed');
		});

		expect(readRouteCache('libraries:all')).toEqual(['Movies']);
		expect(readRouteCache('history:log:all')).toEqual({ items: ['p-1'] });
		expect(readRouteCache('users:all')).toBeNull();
		expect(readRouteCache('user:detail:acc-elena:all')).toBeNull();
		expect(readRouteCache('history:users:all')).toBeNull();
	});

	it('hides the Keyboard shortcuts button row on mobile viewports (< md) and opens shortcuts on desktop click', async () => {
		const openSpy = vi.fn();
		window.addEventListener('miru:open-shortcuts', openSpy);
		try {
			render(SettingsPage);
			const row = screen.getByTestId('settings-keyboard-shortcuts-row');
			expect(row.className).toContain('hidden');
			expect(row.className).toContain('md:flex');
			await fireEvent.click(within(row).getByRole('button', { name: 'View shortcuts' }));
			expect(openSpy).toHaveBeenCalledOnce();
		} finally {
			window.removeEventListener('miru:open-shortcuts', openSpy);
		}
	});

	it('updates mediaLinksUsers and invalidates user/guardrail caches when toggling Live Tracking from Settings ManageAccountSheet', async () => {
		window.history.replaceState(null, '', '/settings#account');
		authStore.principal = {
			...linkedUserPrincipal,
			accountId: 'acc-admin',
			username: 'admin',
			role: 'ADMIN',
			linkedMediaUserIds: ['u-plex'],
			linkedMediaUsers: [
				{ id: 'u-plex', serverId: 'srv-plex', username: 'admin_plex', displayName: 'Admin Plex' }
			]
		};
		writeRouteCache('users:all', [{ id: 'u-plex' }]);
		writeRouteCache('admin:guardrails', { rules: [], trackingIgnoredUserCount: 0 });
		writeRouteCache('admin:console', { guardrails: [], trackingIgnoredUserCount: 0 });

		let ignored = false;
		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async () => {
			ignored = true;
			return ok({
				userId: 'u-plex',
				serverId: 'srv-plex',
				trackingIgnored: true,
				discardedStreamCount: 1
			});
		}) as never);
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/accounts') {
				return ok({
					accounts: [
						{
							id: 'acc-admin',
							username: 'admin',
							email: 'admin@miru.local',
							displayName: 'Admin',
							role: 'ADMIN',
							roleMode: 'MANUAL',
							mediaUserLinkMode: 'MANUAL',
							authProvider: 'LOCAL',
							disabled: false,
							linkedMediaUserIds: ['u-plex'],
							createdAtMs: 1000,
							updatedAtMs: 1000,
							lastLoginAtMs: 1000
						}
					],
					emailLinkingEnabled: false
				});
			}
			if (url === '/api/v1/users') {
				return ok({
					users: [
						{
							id: 'u-plex',
							serverId: 'srv-plex',
							serverName: 'Home Plex',
							serverType: 'plex',
							externalUserId: '10',
							username: 'admin_plex',
							displayName: 'Admin Plex',
							isAdmin: true,
							isStreaming: false,
							activeStreamCount: 0,
							totalPlays: 0,
							totalWatchDurationSec: 0,
							trackingIgnored: ignored
						}
					]
				});
			}
			if (url === '/api/v1/admin/guardrails') {
				return ok({ rules: [], trackingIgnoredUserCount: ignored ? 1 : 0 });
			}
			if (url === '/api/v1/streams') {
				return ok({ streams: [], serverName: null });
			}
			return ok({});
		}) as never);

		render(SettingsPage);
		await fireEvent.click(await screen.findByRole('button', { name: 'Manage media links' }));

		const trackingSection = await screen.findByTestId('manage-account-tracking-section');
		await fireEvent.click(
			within(trackingSection).getByRole('button', {
				name: 'Turn off tracking for Admin Plex on Home Plex'
			})
		);
		await fireEvent.click(await screen.findByRole('button', { name: 'Turn off tracking' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/users/{id}/tracking', {
				params: { path: { id: 'u-plex' } },
				body: { trackingIgnored: true }
			});
			expect(readRouteCache('users:all')).toBeNull();
			expect(readRouteCache('admin:console')).toBeNull();
			expect(readRouteCache('admin:guardrails')).toEqual({ rules: [], trackingIgnoredUserCount: 1 });
			const mediaLinksList = screen.getByRole('list', { name: 'Linked media server profiles' });
			expect(within(mediaLinksList).getByText('Tracking off').closest('[data-badge="status"]')).toBeTruthy();
		});
	});

	it('renders link provenance tags, link-only guidance, eligible self-link servers, and locked notice in Settings Account', async () => {
		window.history.replaceState(null, '', '/settings#account');
		authStore.principal = {
			...linkedUserPrincipal,
			linkedMediaUserIds: ['u-plex', 'u-jelly'],
			linkedMediaUsers: [
				{
					id: 'u-plex',
					serverId: 'srv-plex',
					username: 'elena',
					displayName: 'Elena P',
					linkSource: 'AUTO_EMAIL'
				},
				{
					id: 'u-jelly',
					serverId: 'srv-jelly',
					username: 'elena_jf',
					displayName: 'Elena JF',
					linkSource: 'SELF_VERIFIED'
				}
			]
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/options') {
				return ok({
					selfLinkLocked: false,
					servers: [
						{
							serverId: 'srv-jf-2',
							serverSlug: 'anime-jf',
							serverName: 'Anime Jellyfin',
							serverType: 'jellyfin',
							flowType: 'QUICK_CONNECT'
						}
					]
				});
			}
			return ok({});
		}) as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
			ok({
				attemptId: 'att-settings-1',
				serverId: 'srv-jf-2',
				serverName: 'Anime Jellyfin',
				serverType: 'jellyfin',
				flowType: 'QUICK_CONNECT',
				code: '774411',
				expiresAtMs: Date.now() + 180_000,
				pollIntervalSeconds: 2
			})
		);
		vi.spyOn(api, 'DELETE').mockResolvedValue(ok({}));

		render(SettingsPage);

		const mediaSection = screen.getByRole('region', { name: 'Media Server Links' });
		expect(within(mediaSection).getByText('Linked by email')).toBeTruthy();
		expect(within(mediaSection).getByText('Self-linked')).toBeTruthy();
		expect(within(mediaSection).getByText(/Need to change or remove a link\?/i)).toBeTruthy();
		// Strictly link-only for viewers: zero unlink/remove buttons in Media Server Links
		expect(within(mediaSection).queryByRole('button', { name: /unlink|remove/i })).toBeNull();

		const availableSection = await within(mediaSection).findByTestId('settings-self-link-options');
		expect(availableSection.textContent).toContain('Anime Jellyfin');
		await fireEvent.click(
			within(availableSection).getByRole('button', { name: 'Link account on Anime Jellyfin' })
		);

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/me/media-links/start', {
				body: { serverId: 'srv-jf-2' },
				signal: expect.any(AbortSignal)
			});
			expect(screen.getByTestId('self-link-qc-code').textContent?.trim()).toBe('774411');
		});

		// Locked unlinked viewer sees calm locked notice and no self-link buttons
		cleanup();
		authStore.principal = {
			...linkedUserPrincipal,
			linkedMediaUserIds: [],
			linkedMediaUsers: []
		};
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/auth/me/media-links/options') {
				return ok({ selfLinkLocked: true, servers: [] });
			}
			return ok({});
		}) as never);

		render(SettingsPage);
		const lockedNotice = await screen.findByTestId('settings-self-link-locked-notice');
		expect(lockedNotice.textContent).toContain('locked for your account by an administrator');
		expect(screen.queryByTestId('settings-self-link-options')).toBeNull();

		// Admins do NOT query viewer self-link options (they have Manage media links directly)
		cleanup();
		authStore.principal = {
			...linkedUserPrincipal,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			linkedMediaUsers: []
		};
		const adminGetSpy = vi.spyOn(api, 'GET');
		adminGetSpy.mockClear();
		adminGetSpy.mockResolvedValue(ok({}));
		render(SettingsPage);
		expect(
			(adminGetSpy.mock.calls as unknown[][]).filter(
				(call) => call[0] === '/api/v1/auth/me/media-links/options'
			)
		).toHaveLength(0);
	});
});
