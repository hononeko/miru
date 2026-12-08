import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { page } from '$app/state';
import { api } from '$api/client';
import { authStore } from '$stores/auth.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { themeStore } from '$stores/theme.svelte';
import UserPreferencesModal from './UserPreferencesModal.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

vi.mock('$app/state', () => ({
	page: {
		url: new URL('http://localhost/')
	}
}));

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

describe('UserPreferencesModal (Quick Preferences)', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		(page as unknown as { url: URL }).url = new URL('http://localhost/');
		HTMLDialogElement.prototype.showModal = vi.fn(function (this: HTMLDialogElement) {
			this.setAttribute('open', '');
		});
		HTMLDialogElement.prototype.close = vi.fn(function (this: HTMLDialogElement) {
			if (!this.hasAttribute('open')) return;
			this.removeAttribute('open');
			this.dispatchEvent(new Event('close'));
		});
		authStore.authMode = 'local';
		authStore.principal = {
			accountId: 'acc-local-1',
			username: 'alice',
			email: 'alice@miru.local',
			role: 'USER',
			linkedMediaUserIds: ['u-1'],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
		preferencesStore.openModal();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		preferencesStore.closeModal();
		authStore.principal = null;
		authStore.authMode = 'local';
		preferencesStore.prefs = { ...DEFAULT_USER_PREFERENCES };
		themeStore.set(DEFAULT_USER_PREFERENCES.theme);
		delete document.documentElement.dataset.motion;
		(page as unknown as { url: URL }).url = new URL('http://localhost/');
	});

	it('renders Quick Preferences exclusively for Appearance & Motion with zero overlap with /profile', () => {
		const { container } = render(UserPreferencesModal);

		expect(screen.getByRole('heading', { name: 'Quick Preferences' })).toBeTruthy();

		// Initial focus stays on the <dialog> container rather than jumping to the profile link (prevents stray focus ring on tablet)
		const dialog = container.querySelector('dialog')!;
		const profileLink = screen.getByRole('link', { name: /Open full Profile & account settings/ });
		expect(dialog.getAttribute('tabindex')).toBe('-1');
		expect(document.activeElement).toBe(dialog);
		expect(document.activeElement).not.toBe(profileLink);

		// Only the 2 Appearance & Motion segmented controls + Smooth Live Progress switch exist in Quick Preferences
		const groups = ['Color theme', 'Animation preference'];
		const radios = (checked: string) =>
			groups.flatMap((name) =>
				Array.from(screen.getByRole('radiogroup', { name }).querySelectorAll(`[role="radio"][aria-checked="${checked}"]`))
			);
		expect(radios('true')).toHaveLength(2);
		for (const radio of radios('true')) expect(radio.className).toContain('bg-cyan-soft');
		for (const radio of radios('false')) {
			expect(radio.className).toContain('border-transparent');
			expect(radio.className).not.toContain('bg-cyan-soft');
		}
		expect(screen.getByRole('switch', { name: 'Smooth Live Progress' })).toBeTruthy();

		// Timestamps, analytics, and account settings live exclusively on /profile, not in Quick Preferences
		expect(screen.queryByRole('region', { name: 'Time & Timestamps' })).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Time format' })).toBeNull();
		expect(screen.queryByRole('switch', { name: 'Relative Timestamps' })).toBeNull();
		expect(screen.queryByText('Preview')).toBeNull();
		expect(screen.queryByRole('region', { name: 'Profile' })).toBeNull();
		expect(screen.queryByRole('region', { name: 'Change Password' })).toBeNull();
		expect(screen.queryByLabelText('Display Name')).toBeNull();
		expect(screen.queryByLabelText('Upload Avatar')).toBeNull();
		expect(screen.queryByLabelText('Current Password')).toBeNull();
		expect(screen.queryByRole('button', { name: 'Sign Out' })).toBeNull();
		expect(screen.queryByRole('link', { name: /Year in Review/ })).toBeNull();
		expect(screen.queryByLabelText('Date layout')).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Default stats range' })).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Primary analytics metric' })).toBeNull();
	});

	it('hides the full Profile self-link when already on /profile', () => {
		(page as unknown as { url: URL }).url = new URL('http://localhost/profile');
		render(UserPreferencesModal);

		expect(screen.getByRole('heading', { name: 'Quick Preferences' })).toBeTruthy();
		expect(screen.queryByRole('link', { name: /Open full Profile & account settings/ })).toBeNull();
	});

	it('navigates to /profile via the full Profile link, closing the modal and reverting unsaved previews', async () => {
		render(UserPreferencesModal);

		const profileLink = screen.getByRole('link', { name: /Open full Profile & account settings/ });
		expect(profileLink.getAttribute('href')).toBe('/profile');

		// Preview unsaved theme & motion changes before following the link
		await fireEvent.click(screen.getByRole('radio', { name: 'Light' }));
		await fireEvent.click(screen.getByRole('radio', { name: 'Reduced' }));
		expect(themeStore.mode).toBe('light');
		expect(document.documentElement.dataset.motion).toBe('reduced');

		await fireEvent.click(profileLink);
		expect(preferencesStore.modalOpen).toBe(false);
		expect(themeStore.mode).toBe('system');
		expect(document.documentElement.dataset.motion).toBeUndefined();
		expect(goto).toHaveBeenCalledWith('/profile');
	});

	it('tracks Unsaved changes for Appearance & Motion controls', async () => {
		render(UserPreferencesModal);

		const smoothSwitch = screen.getByRole('switch', { name: 'Smooth Live Progress' });
		expect(screen.queryByText('Unsaved changes')).toBeNull();
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(smoothSwitch);
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('false');
		expect(screen.getByText('Unsaved changes')).toBeTruthy();

		await fireEvent.click(smoothSwitch);
		expect(smoothSwitch.getAttribute('aria-checked')).toBe('true');
		expect(screen.queryByText('Unsaved changes')).toBeNull();
	});

	it('merges Appearance & Motion with latest store preferences on save without clobbering /profile preferences, and reverts on Cancel', async () => {
		preferencesStore.prefs = {
			...DEFAULT_USER_PREFERENCES,
			timeFormat: '12h',
			dateFormat: 'dmy',
			defaultStatsRange: '90d',
			relativeTimestamps: false,
			analyticsMetric: 'duration'
		};

		const putSpy = vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) => ({
			data: { ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() },
			response: new Response(null, { status: 200 })
		})) as never);

		render(UserPreferencesModal);

		// Preview then cancel -> reverts theme & motion without calling PUT
		await fireEvent.click(screen.getByRole('radio', { name: 'Light' }));
		await fireEvent.click(screen.getByRole('radio', { name: 'Reduced' }));
		expect(themeStore.mode).toBe('light');
		expect(document.documentElement.dataset.motion).toBe('reduced');

		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		expect(preferencesStore.modalOpen).toBe(false);
		expect(themeStore.mode).toBe('system');
		expect(document.documentElement.dataset.motion).toBeUndefined();
		expect(putSpy).not.toHaveBeenCalled();

		// Re-open, update quick preferences, and verify store changes made elsewhere before save are preserved
		preferencesStore.openModal();
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Quick Preferences' })).toBeTruthy());

		await fireEvent.click(screen.getByRole('radio', { name: 'Dark' }));
		await fireEvent.click(screen.getByRole('radio', { name: 'Full' }));
		await fireEvent.click(screen.getByRole('switch', { name: 'Smooth Live Progress' }));
		// Simulate an external update to /profile fields while Quick Preferences is open
		preferencesStore.prefs = {
			...preferencesStore.prefs,
			dateFormat: 'mdy',
			defaultStatsRange: '7d'
		};
		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
				body: {
					theme: 'dark',
					timeFormat: '12h',
					dateFormat: 'mdy',
					defaultStatsRange: '7d',
					relativeTimestamps: false,
					analyticsMetric: 'duration',
					motionPreference: 'full',
					smoothLiveProgress: false,
					showDashboardHighlights: true
				}
			});
			expect(preferencesStore.modalOpen).toBe(false);
		});
		expect(preferencesStore.prefs.theme).toBe('dark');
		expect(themeStore.mode).toBe('dark');
		expect(document.documentElement.dataset.motion).toBe('full');
	});

	it('reflects a theme chosen via preferencesStore.toggleTheme() when opened', async () => {
		vi.spyOn(api, 'PUT').mockResolvedValue(ok({ ...DEFAULT_USER_PREFERENCES, theme: 'light', updatedAtMs: Date.now() }));

		preferencesStore.closeModal();
		await preferencesStore.setTheme('light');
		preferencesStore.openModal();

		render(UserPreferencesModal);
		const themeGroup = screen.getByRole('radiogroup', { name: 'Color theme' });
		expect(within(themeGroup).getByRole('radio', { name: 'Light' }).getAttribute('aria-checked')).toBe('true');
	});
});
