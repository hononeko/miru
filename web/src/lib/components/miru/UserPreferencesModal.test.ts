import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { api } from '$api/client';
import { authStore } from '$stores/auth.svelte';
import { DEFAULT_USER_PREFERENCES, preferencesStore } from '$stores/preferences.svelte';
import { themeStore } from '$stores/theme.svelte';
import UserPreferencesModal from './UserPreferencesModal.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

describe('UserPreferencesModal (Quick Preferences)', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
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
	});

	it('renders the slim Quick Preferences dialog without account identity, password, sign-out, or Year in Review duplication', () => {
		const { container } = render(UserPreferencesModal);

		expect(screen.getByRole('heading', { name: 'Quick Preferences' })).toBeTruthy();

		// Initial focus stays on the <dialog> container rather than jumping to the profile link (prevents stray focus ring on tablet)
		const dialog = container.querySelector('dialog')!;
		const profileLink = screen.getByRole('link', { name: /Open full Profile & account settings/ });
		expect(dialog.getAttribute('tabindex')).toBe('-1');
		expect(document.activeElement).toBe(dialog);
		expect(document.activeElement).not.toBe(profileLink);

		// Only the 3 high-frequency segmented controls exist in Quick Preferences
		const groups = ['Color theme', 'Time format', 'Animation preference'];
		const radios = (checked: string) =>
			groups.flatMap((name) =>
				Array.from(screen.getByRole('radiogroup', { name }).querySelectorAll(`[role="radio"][aria-checked="${checked}"]`))
			);
		expect(radios('true')).toHaveLength(3);
		for (const radio of radios('true')) expect(radio.className).toContain('bg-cyan-soft');
		for (const radio of radios('false')) {
			expect(radio.className).toContain('border-transparent');
			expect(radio.className).not.toContain('bg-cyan-soft');
		}

		// Account & analytics settings live on /profile, not in Quick Preferences
		expect(screen.queryByRole('region', { name: 'Profile' })).toBeNull();
		expect(screen.queryByRole('region', { name: 'Change Password' })).toBeNull();
		expect(screen.queryByLabelText('Display Name')).toBeNull();
		expect(screen.queryByLabelText('Upload Avatar')).toBeNull();
		expect(screen.queryByLabelText('Current Password')).toBeNull();
		expect(screen.queryByRole('button', { name: 'Sign Out' })).toBeNull();
		expect(screen.queryByRole('link', { name: /Year in Review/ })).toBeNull();
		expect(screen.queryByLabelText('Date layout')).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Default stats range' })).toBeNull();
		expect(screen.queryByRole('radiogroup', { name: 'Rank stats by' })).toBeNull();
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

	it('updates live Preview for Time Format and Relative Timestamps and tracks Unsaved changes', async () => {
		render(UserPreferencesModal);

		const timeSection = screen.getByRole('region', { name: 'Time & Timestamps' });
		const relSwitch = within(timeSection).getByRole('switch', { name: 'Relative Timestamps' });
		const previewRow = within(timeSection).getByText('Preview').parentElement!;

		expect(screen.queryByText('Unsaved changes')).toBeNull();
		expect(relSwitch.getAttribute('aria-checked')).toBe('true');
		expect(previewRow.textContent).toContain('ago');

		await fireEvent.click(relSwitch);
		expect(relSwitch.getAttribute('aria-checked')).toBe('false');
		expect(previewRow.textContent).not.toContain('ago');
		expect(screen.getByText('Unsaved changes')).toBeTruthy();

		await fireEvent.click(relSwitch);
		expect(relSwitch.getAttribute('aria-checked')).toBe('true');
		expect(previewRow.textContent).toContain('ago');
		expect(screen.queryByText('Unsaved changes')).toBeNull();
	});

	it('saves Quick Preferences while preserving dateFormat, defaultStatsRange, and analyticsMetric, and reverts on Cancel', async () => {
		preferencesStore.prefs = {
			...DEFAULT_USER_PREFERENCES,
			dateFormat: 'dmy',
			defaultStatsRange: '90d',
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

		// Re-open, update quick preferences, and save
		preferencesStore.openModal();
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Quick Preferences' })).toBeTruthy());

		await fireEvent.click(screen.getByRole('radio', { name: 'Dark' }));
		await fireEvent.click(screen.getByRole('radio', { name: '12-hour' }));
		await fireEvent.click(screen.getByRole('switch', { name: 'Relative Timestamps' }));
		await fireEvent.click(screen.getByRole('radio', { name: 'Full' }));
		await fireEvent.click(screen.getByRole('switch', { name: 'Smooth Live Progress' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', {
				body: {
					theme: 'dark',
					timeFormat: '12h',
					dateFormat: 'dmy',
					defaultStatsRange: '90d',
					relativeTimestamps: false,
					analyticsMetric: 'duration',
					motionPreference: 'full',
					smoothLiveProgress: true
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
