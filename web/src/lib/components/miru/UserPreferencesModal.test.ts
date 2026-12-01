import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { api } from '$api/client';
import type { PrincipalResponse } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import { preferencesStore } from '$stores/preferences.svelte';
import { themeStore } from '$stores/theme.svelte';
import UserPreferencesModal from './UserPreferencesModal.svelte';

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

describe('UserPreferencesModal password change', () => {
	beforeEach(() => {
		HTMLDialogElement.prototype.showModal = vi.fn(function (this: HTMLDialogElement) {
			this.setAttribute('open', '');
		});
		HTMLDialogElement.prototype.close = vi.fn(function (this: HTMLDialogElement) {
			this.removeAttribute('open');
		});
		authStore.authMode = 'local';
		authStore.principal = {
			accountId: 'acc-local-1',
			username: 'alice',
			email: 'alice@miru.local',
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		preferencesStore.openModal();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		preferencesStore.closeModal();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

	it('styles every selected and unselected choice the same way', () => {
		render(UserPreferencesModal);

		// One segmented control draws every group; ranges only switch to monospace for their numbers
		const groups = ['Color theme', 'Time format', 'Default stats range', 'Rank stats by', 'Animation preference'];
		const radios = (checked: string) =>
			groups.flatMap((name) =>
				Array.from(screen.getByRole('radiogroup', { name }).querySelectorAll(`[role="radio"][aria-checked="${checked}"]`))
			);
		expect(radios('true')).toHaveLength(5);
		for (const radio of radios('true')) expect(radio.className).toContain('bg-cyan-soft');
		for (const radio of radios('false')) {
			expect(radio.className).toContain('border-transparent');
			expect(radio.className).not.toContain('bg-cyan-soft');
		}

		const rangeRadios = Array.from(
			screen.getByRole('radiogroup', { name: 'Default stats range' }).querySelectorAll('[role="radio"]'),
			(el) => el.textContent?.trim()
		);
		expect(rangeRadios).toEqual(['7d', '30d', '90d']);
	});

	it('renders Change Password for LOCAL accounts, validates inputs, and submits to /api/v1/auth/me/password', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(UserPreferencesModal);

		expect(screen.getByRole('region', { name: 'Change Password' })).toBeTruthy();

		const currentInput = screen.getByLabelText('Current Password') as HTMLInputElement;
		const newInput = screen.getByLabelText('New Password') as HTMLInputElement;
		const confirmInput = screen.getByLabelText('Confirm New Password') as HTMLInputElement;
		const fixtureCurrent = ['Test', 'Current', '0001'].join('');
		const fixtureNext = ['Test', 'Updated', '0002'].join('');
		const fixtureMismatch = ['Test', 'Mismatch', '0003'].join('');
		const updateBtn = screen.getByRole('button', { name: 'Update Password' });

		// Weak new password caught client-side
		await fireEvent.input(currentInput, { target: { value: fixtureCurrent } });
		await fireEvent.input(newInput, { target: { value: 'weak' } });
		await fireEvent.input(confirmInput, { target: { value: 'weak' } });
		await fireEvent.click(updateBtn);
		expect(screen.getByRole('alert').textContent).toContain('12 characters');
		expect(postSpy).not.toHaveBeenCalled();

		// Mismatch caught client-side
		await fireEvent.input(newInput, { target: { value: fixtureNext } });
		await fireEvent.input(confirmInput, { target: { value: fixtureMismatch } });
		await fireEvent.click(updateBtn);
		expect(screen.getByRole('alert').textContent).toContain('do not match');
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
			expect(screen.getByRole('status').textContent).toContain('Password updated');
		});
	});

	it('submits password change on Enter inside any password input without saving preferences or closing', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			response: new Response(null, { status: 204 })
		} as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: { ...preferencesStore.prefs, updatedAtMs: Date.now() },
			response: new Response(null, { status: 200 })
		} as never);
		const patchSpy = vi.spyOn(api, 'PATCH');

		render(UserPreferencesModal);

		const currentInput = screen.getByLabelText('Current Password') as HTMLInputElement;
		const newInput = screen.getByLabelText('New Password') as HTMLInputElement;
		const confirmInput = screen.getByLabelText('Confirm New Password') as HTMLInputElement;
		const fixtureCurrent = ['Test', 'Current', '0001'].join('');
		const fixtureNext = ['Test', 'Updated', '0002'].join('');

		// Non-Enter keys are left alone
		const typingEvent = new KeyboardEvent('keydown', { key: 'a', bubbles: true, cancelable: true });
		await fireEvent(currentInput, typingEvent);
		expect(typingEvent.defaultPrevented).toBe(false);
		expect(postSpy).not.toHaveBeenCalled();

		for (const targetInput of [currentInput, newInput, confirmInput]) {
			postSpy.mockClear();
			await fireEvent.input(currentInput, { target: { value: fixtureCurrent } });
			await fireEvent.input(newInput, { target: { value: fixtureNext } });
			await fireEvent.input(confirmInput, { target: { value: fixtureNext } });

			const enterEvent = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
			await fireEvent(targetInput, enterEvent);

			expect(enterEvent.defaultPrevented).toBe(true);
			await waitFor(() => {
				expect(postSpy).toHaveBeenCalledTimes(1);
				expect(postSpy).toHaveBeenCalledWith('/api/v1/auth/me/password', {
					body: {
						currentPassword: fixtureCurrent,
						newPassword: fixtureNext
					}
				});
				expect(screen.getByRole('status').textContent).toContain('Password updated');
			});
			expect(putSpy).not.toHaveBeenCalled();
			expect(patchSpy).not.toHaveBeenCalled();
			expect(preferencesStore.modalOpen).toBe(true);
			expect(document.querySelector('dialog')?.open).toBe(true);
		}

		// Pressing Enter again while password submission is already in flight still prevents outer form submission
		postSpy.mockClear();
		let resolvePending!: (value: unknown) => void;
		postSpy.mockReturnValueOnce(new Promise((resolve) => (resolvePending = resolve)) as never);

		await fireEvent.input(currentInput, { target: { value: fixtureCurrent } });
		await fireEvent.input(newInput, { target: { value: fixtureNext } });
		await fireEvent.input(confirmInput, { target: { value: fixtureNext } });

		const firstEnter = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
		await fireEvent(confirmInput, firstEnter);
		expect(firstEnter.defaultPrevented).toBe(true);
		expect(postSpy).toHaveBeenCalledTimes(1);

		const secondEnter = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
		await fireEvent(confirmInput, secondEnter);
		expect(secondEnter.defaultPrevented).toBe(true);
		expect(postSpy).toHaveBeenCalledTimes(1);
		expect(putSpy).not.toHaveBeenCalled();
		expect(preferencesStore.modalOpen).toBe(true);

		resolvePending({ response: new Response(null, { status: 204 }) });
		await waitFor(() => expect(screen.getByRole('status').textContent).toContain('Password updated'));
	});

	it('hides Change Password for OIDC accounts and AUTH_MODE=none', () => {
		authStore.principal = {
			accountId: 'acc-oidc-1',
			username: 'sso.user',
			email: 'sso@miru.local',
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'OIDC',
			avatarUrl: null
		};
		render(UserPreferencesModal);
		expect(screen.queryByRole('region', { name: 'Change Password' })).toBeNull();

		cleanup();
		authStore.authMode = 'none';
		authStore.principal = {
			accountId: 'dev-admin',
			username: 'local-dev',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'DEV_BYPASS',
			authProvider: 'NONE',
			avatarUrl: null
		};
		render(UserPreferencesModal);
		expect(screen.queryByRole('region', { name: 'Change Password' })).toBeNull();
	});
});

describe('UserPreferencesModal sign out', () => {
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
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
		preferencesStore.openModal();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		preferencesStore.closeModal();
		authStore.principal = null;
		authStore.oidcEnabled = false;
		authStore.oidcLogoutUrl = null;
	});

	const button = (name: string) => screen.getByRole('button', { name });
	const confirmation = () => screen.queryByRole('group', { name: 'Sign out of Miru?' });
	const dialog = () => document.querySelector('dialog')!;
	const timeFormat = (name: string) => screen.getByRole('radio', { name });

	async function openConfirmation() {
		await fireEvent.click(button('Sign Out'));
		await waitFor(() => expect(confirmation()).toBeTruthy());
	}

	it('places Sign Out outside the preferences form in the account header', () => {
		render(UserPreferencesModal);
		const signOutBtn = button('Sign Out');
		expect(signOutBtn.closest('form')).toBeNull();
	});

	it('asks before signing out and returns to the draft when cancelled', async () => {
		const logout = vi.spyOn(authStore, 'logout');
		render(UserPreferencesModal);

		await openConfirmation();
		expect(screen.queryByText('Your unsaved changes will be lost.')).toBeNull();
		await fireEvent.click(button('Cancel'));
		await waitFor(() => expect(confirmation()).toBeNull());

		await fireEvent.click(timeFormat('12-hour'));
		const dismissals: Array<() => Promise<unknown>> = [
			() => fireEvent.click(button('Cancel')),
			// Escape and the Android back gesture
			() => {
				const cancel = new Event('cancel', { cancelable: true });
				const result = fireEvent(dialog(), cancel);
				expect(cancel.defaultPrevented).toBe(true);
				return result;
			},
			// Elsewhere in the dialog, and on its backdrop
			() => fireEvent.click(screen.getByText('Time Format')),
			async () => {
				vi.spyOn(dialog(), 'getBoundingClientRect').mockReturnValue({ left: 100, right: 500, top: 100, bottom: 500 } as DOMRect);
				await fireEvent.pointerDown(dialog(), { clientX: 5, clientY: 5 });
				await fireEvent.click(dialog(), { clientX: 5, clientY: 5 });
			}
		];
		for (const dismiss of dismissals) {
			await openConfirmation();
			expect(document.activeElement).toBe(button('Cancel'));
			expect(screen.getByText('Your unsaved changes will be lost.')).toBeTruthy();

			await dismiss();
			await waitFor(() => expect(confirmation()).toBeNull());
			await waitFor(() => expect(document.activeElement).toBe(button('Sign Out')));
			expect(dialog().open).toBe(true);
			expect(timeFormat('12-hour').getAttribute('aria-checked')).toBe('true');
		}

		// Without the confirmation, Escape closes the dialog as before
		const cancel = new Event('cancel', { cancelable: true });
		await fireEvent(dialog(), cancel);
		expect(cancel.defaultPrevented).toBe(false);

		expect(logout).not.toHaveBeenCalled();
		expect(goto).not.toHaveBeenCalled();
	});

	it('keeps the focus on a control that the dismissing click was meant for', async () => {
		render(UserPreferencesModal);
		await openConfirmation();

		const password = screen.getByLabelText('Current Password');
		password.focus();
		await fireEvent.click(password);
		await waitFor(() => expect(confirmation()).toBeNull());
		expect(document.activeElement).toBe(password);
	});

	it('signs out once, drops the draft and goes to the login page when confirmed', async () => {
		let answer!: (value: unknown) => void;
		const post = vi.spyOn(api, 'POST').mockReturnValue(new Promise((resolve) => (answer = resolve)) as never);
		const savedTheme = preferencesStore.prefs.theme;
		render(UserPreferencesModal);

		await fireEvent.click(screen.getByRole('radio', { name: savedTheme === 'light' ? 'Dark' : 'Light' }));
		await openConfirmation();
		await fireEvent.click(button('Sign Out'));
		const pending = button('Signing out…') as HTMLButtonElement;
		expect(pending.disabled).toBe(true);

		pending.disabled = false;
		await fireEvent.click(pending);
		const cancel = new Event('cancel', { cancelable: true });
		await fireEvent(dialog(), cancel);
		expect(cancel.defaultPrevented).toBe(true);
		expect(confirmation()).toBeTruthy();

		answer({ response: new Response(null, { status: 204 }) });
		await waitFor(() => expect(goto).toHaveBeenCalledWith('/login'));
		expect(post).toHaveBeenCalledTimes(1);
		expect(post).toHaveBeenCalledWith('/api/v1/auth/logout');
		expect(authStore.authenticated).toBe(false);
		expect(preferencesStore.modalOpen).toBe(false);
		expect(themeStore.mode).toBe(savedTheme);
	});

	it('leaves the redirect to the identity provider to the server when confirmed', async () => {
		authStore.oidcEnabled = true;
		authStore.oidcLogoutUrl = '/api/v1/auth/oidc/logout';
		const assign = vi.spyOn(window.location, 'assign').mockImplementation(() => {});
		render(UserPreferencesModal);

		await openConfirmation();
		expect(assign).not.toHaveBeenCalled();
		const confirm = button('Sign Out');
		// Twice before the page has a chance to update
		confirm.click();
		confirm.click();
		await waitFor(() => expect(assign).toHaveBeenCalledWith('/api/v1/auth/oidc/logout'));
		await waitFor(() => expect(preferencesStore.modalOpen).toBe(false));
		expect(assign).toHaveBeenCalledTimes(1);
		expect(goto).not.toHaveBeenCalled();
	});
});

describe('UserPreferencesModal profile', () => {
	const linkedPrincipal: PrincipalResponse = {
		accountId: 'acc-elena',
		username: 'elena',
		email: null,
		role: 'USER',
		linkedMediaUserIds: ['u-plex', 'u-jelly'],
		authSource: 'SESSION_COOKIE',
		authProvider: 'LOCAL',
		displayName: 'Elena P',
		hasCustomDisplayName: false,
		avatarUrl: '/api/v1/users/u-plex/avatar',
		hasCustomAvatar: false
	};

	const ok = <T>(data: T) => ({ data, response: new Response(null, { status: 200 }) }) as never;

	beforeEach(() => {
		HTMLDialogElement.prototype.showModal = vi.fn(function (this: HTMLDialogElement) {
			this.setAttribute('open', '');
		});
		HTMLDialogElement.prototype.close = vi.fn(function (this: HTMLDialogElement) {
			this.removeAttribute('open');
		});
		authStore.authMode = 'local';
		authStore.principal = { ...linkedPrincipal };
		vi.spyOn(api, 'GET').mockResolvedValue(ok({}));
		preferencesStore.openModal();
	});

	afterEach(() => {
		vi.restoreAllMocks();
		vi.unstubAllGlobals();
		cleanup();
		preferencesStore.closeModal();
		authStore.principal = null;
		authStore.authMode = 'local';
	});

	const profile = () => screen.getByRole('region', { name: 'Profile' });

	it('stages display name changes and saves or clears them with Save Preferences', async () => {
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValueOnce(
			ok({ ...linkedPrincipal, displayName: 'Elena K', hasCustomDisplayName: true })
		);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue(ok({ ...preferencesStore.prefs, updatedAtMs: Date.now() }));
		render(UserPreferencesModal);

		const input = within(profile()).getByLabelText('Display Name') as HTMLInputElement;
		expect(input.value).toBe('');
		expect(input.placeholder).toBe('Elena P');
		expect(within(profile()).queryByRole('button', { name: 'Save Name' })).toBeNull();
		expect(within(profile()).queryByRole('button', { name: 'Clear' })).toBeNull();

		// Typing stages the change without sending a request yet
		await fireEvent.input(input, { target: { value: '  Elena K  ' } });
		expect(patchSpy).not.toHaveBeenCalled();

		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { displayName: 'Elena K' } });
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', expect.anything());
		});
		expect(authStore.principal?.displayName).toBe('Elena K');
		expect(preferencesStore.modalOpen).toBe(false);

		// Re-open, clear display name, and save
		preferencesStore.openModal();
		await waitFor(() => expect((within(profile()).getByLabelText('Display Name') as HTMLInputElement).value).toBe('Elena K'));

		patchSpy.mockResolvedValueOnce(ok({ ...linkedPrincipal }));
		await fireEvent.click(within(profile()).getByRole('button', { name: 'Clear' }));
		expect(patchSpy).toHaveBeenCalledTimes(1); // Not sent until Save Preferences

		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => {
			expect(patchSpy).toHaveBeenLastCalledWith('/api/v1/auth/me/profile', { body: { clearDisplayName: true } });
		});
		expect(authStore.principal?.hasCustomDisplayName).toBe(false);
	});

	it('saves display name via PATCH before saving preferences and closing when submitted from #profile-display-name', async () => {
		let resolvePatch!: (value: unknown) => void;
		const patchSpy = vi
			.spyOn(api, 'PATCH')
			.mockReturnValueOnce(new Promise((resolve) => (resolvePatch = resolve)) as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue(ok({ ...preferencesStore.prefs, updatedAtMs: Date.now() }));
		render(UserPreferencesModal);

		const input = within(profile()).getByLabelText('Display Name') as HTMLInputElement;
		expect(input.id).toBe('profile-display-name');
		const form = input.form!;
		expect(form).toBeTruthy();
		const submitBtn = within(form).getByRole('button', { name: 'Save Preferences' }) as HTMLButtonElement;
		expect(submitBtn.type).toBe('submit');
		expect(submitBtn.disabled).toBe(false);

		await fireEvent.input(input, { target: { value: '  Elena K  ' } });

		// Pressing Enter in #profile-display-name is not prevented so the browser submits the outer preferences form
		const enterEvent = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
		await fireEvent(input, enterEvent);
		expect(enterEvent.defaultPrevented).toBe(false);

		await fireEvent.submit(form);

		// Profile PATCH runs before preferences PUT and before closing the modal
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { displayName: 'Elena K' } });
		});
		expect(putSpy).not.toHaveBeenCalled();
		expect(preferencesStore.modalOpen).toBe(true);

		resolvePatch(ok({ ...linkedPrincipal, displayName: 'Elena K', hasCustomDisplayName: true }));

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', expect.anything());
			expect(preferencesStore.modalOpen).toBe(false);
		});
		expect(authStore.principal?.displayName).toBe('Elena K');
		expect(authStore.principal?.hasCustomDisplayName).toBe(true);
	});

	it('clears a custom display name on form submit when #profile-display-name is emptied', async () => {
		authStore.principal = { ...linkedPrincipal, displayName: 'Elena K', hasCustomDisplayName: true };
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValueOnce(ok({ ...linkedPrincipal }));
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue(ok({ ...preferencesStore.prefs, updatedAtMs: Date.now() }));
		render(UserPreferencesModal);

		const input = within(profile()).getByLabelText('Display Name') as HTMLInputElement;
		expect(input.value).toBe('Elena K');

		await fireEvent.input(input, { target: { value: '' } });
		const enterEvent = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
		await fireEvent(input, enterEvent);
		expect(enterEvent.defaultPrevented).toBe(false);

		await fireEvent.submit(input.form!);

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { clearDisplayName: true } });
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', expect.anything());
			expect(preferencesStore.modalOpen).toBe(false);
		});
		expect(authStore.principal?.hasCustomDisplayName).toBe(false);
		expect(authStore.principal?.displayName).toBe('Elena P');
	});

	it('ignores form submission while sign-out confirmation is open and resumes after cancelling', async () => {
		const patchSpy = vi
			.spyOn(api, 'PATCH')
			.mockResolvedValueOnce(ok({ ...linkedPrincipal, displayName: 'Elena K', hasCustomDisplayName: true }));
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue(ok({ ...preferencesStore.prefs, updatedAtMs: Date.now() }));
		render(UserPreferencesModal);

		const input = within(profile()).getByLabelText('Display Name') as HTMLInputElement;
		await fireEvent.input(input, { target: { value: 'Elena K' } });

		await fireEvent.click(screen.getByRole('button', { name: 'Sign Out' }));
		await waitFor(() => expect(screen.getByRole('group', { name: 'Sign out of Miru?' })).toBeTruthy());
		expect(screen.queryByRole('button', { name: 'Save Preferences' })).toBeNull();

		await fireEvent.submit(input.form!);
		expect(patchSpy).not.toHaveBeenCalled();
		expect(putSpy).not.toHaveBeenCalled();
		expect(preferencesStore.modalOpen).toBe(true);

		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.queryByRole('group', { name: 'Sign out of Miru?' })).toBeNull());

		await fireEvent.submit(input.form!);
		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/auth/me/profile', { body: { displayName: 'Elena K' } });
			expect(putSpy).toHaveBeenCalledWith('/api/v1/auth/me/preferences', expect.anything());
			expect(preferencesStore.modalOpen).toBe(false);
		});
	});

	it('leaves importing from a linked server to admins and keeps the Profile section lean without an inline Upload Avatar row', () => {
		render(UserPreferencesModal);
		expect(within(profile()).getByLabelText('Display Name')).toBeTruthy();
		expect(within(profile()).queryByRole('button', { name: /Upload Avatar|Choose Image/ })).toBeNull();
		expect(screen.getByRole('button', { name: 'Change avatar' })).toBeTruthy();
		expect(within(profile()).queryByLabelText('Import from server')).toBeNull();
		expect(within(profile()).queryByRole('button', { name: /^Import/ })).toBeNull();
		expect(vi.mocked(api.GET)).not.toHaveBeenCalledWith('/api/v1/users/{id}', expect.anything());
	});

	it('opens the inline avatar panel with constraints on avatar click, validates and stages changes until Save Preferences, and discards on Cancel', async () => {
		const fetchMock = vi.fn(async () =>
			new Response(
				JSON.stringify({
					...linkedPrincipal,
					hasCustomAvatar: true,
					avatarUrl: '/api/v1/users/acc-elena/avatar?v=7'
				}),
				{ status: 200, headers: { 'Content-Type': 'application/json' } }
			)
		);
		vi.stubGlobal('fetch', fetchMock);
		vi.spyOn(api, 'PUT').mockResolvedValue(ok({ ...preferencesStore.prefs, updatedAtMs: Date.now() }));
		render(UserPreferencesModal);

		// Avatar panel is closed at rest; clicking the header avatar expands it with constraints upfront
		expect(screen.queryByRole('group', { name: 'Profile Avatar' })).toBeNull();
		const avatarCollapse = document.getElementById('preferences-avatar-panel')!;
		expect(avatarCollapse.getAttribute('data-open')).toBe('false');
		const avatarTrigger = screen.getByRole('button', { name: 'Change avatar' });
		expect(avatarTrigger.className).toContain('h-11');
		expect(avatarTrigger.className).toContain('w-11');
		await fireEvent.click(avatarTrigger);
		expect(avatarCollapse.getAttribute('data-open')).toBe('true');

		const avatarPanel = screen.getByRole('group', { name: 'Profile Avatar' });
		expect(avatarPanel.textContent).toContain('PNG, JPEG, or WebP · max 512 KiB');

		const fileInput = screen.getByLabelText('Upload Avatar') as HTMLInputElement;
		const gif = new File([new Uint8Array([0x47, 0x49, 0x46])], 'me.gif', { type: 'image/gif' });
		await fireEvent.change(fileInput, { target: { files: [gif] } });
		expect(within(avatarPanel).getByRole('alert').textContent).toContain('PNG, JPEG, or WebP');
		expect(fetchMock).not.toHaveBeenCalled();

		// Valid PNG is staged locally, not uploaded yet
		const png = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'me.png', { type: 'image/png' });
		await fireEvent.change(fileInput, { target: { files: [png] } });
		expect(fetchMock).not.toHaveBeenCalled();
		expect(within(avatarPanel).getByText(/New avatar staged/i)).toBeTruthy();

		// Closing the panel keeps a compact staged notice with an Edit trigger
		await fireEvent.click(within(avatarPanel).getByRole('button', { name: 'Close avatar options' }));
		expect(avatarCollapse.getAttribute('data-open')).toBe('false');
		expect(screen.queryByRole('group', { name: 'Profile Avatar' })).toBeNull();
		expect(screen.getByText(/New avatar staged/i)).toBeTruthy();

		// Cancel discards staged avatar without calling fetch
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		expect(fetchMock).not.toHaveBeenCalled();

		// Re-open, open avatar panel, stage PNG again, and submit Save Preferences directly
		preferencesStore.openModal();
		await waitFor(() => expect(screen.getByRole('button', { name: 'Change avatar' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Change avatar' }));
		await fireEvent.change(screen.getByLabelText('Upload Avatar'), { target: { files: [png] } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(fetchMock).toHaveBeenCalledWith('/api/v1/auth/me/avatar', {
				method: 'PUT',
				credentials: 'include',
				headers: { 'Content-Type': 'image/png' },
				body: png
			});
			expect(preferencesStore.modalOpen).toBe(false);
		});
		expect(authStore.principal?.hasCustomAvatar).toBe(true);

		// Re-open, open avatar panel, stage removal, and submit Save Preferences
		preferencesStore.openModal();
		await waitFor(() => expect(screen.getByRole('button', { name: 'Change avatar' })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Change avatar' }));
		const removePanel = screen.getByRole('group', { name: 'Profile Avatar' });
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce(ok({ ...linkedPrincipal }));
		await fireEvent.click(within(removePanel).getByRole('button', { name: 'Remove Avatar' }));
		expect(deleteSpy).not.toHaveBeenCalled();

		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));
		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/auth/me/avatar');
		});
		expect(authStore.principal?.hasCustomAvatar).toBe(false);
	});

	it('hides the profile editor when authentication is disabled', () => {
		authStore.authMode = 'none';
		render(UserPreferencesModal);
		expect(screen.queryByRole('region', { name: 'Profile' })).toBeNull();
	});

	it('reflects a theme chosen via preferencesStore.toggleTheme() and persists modal changes back', async () => {
		vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, init: { body: Record<string, unknown> }) => ({
			data: { ...preferencesStore.prefs, ...init.body, updatedAtMs: Date.now() },
			response: new Response(null, { status: 200 })
		})) as never);

		preferencesStore.closeModal();
		await preferencesStore.setTheme('light');
		preferencesStore.openModal();

		render(UserPreferencesModal);
		const themeGroup = screen.getByRole('radiogroup', { name: 'Color theme' });
		expect(within(themeGroup).getByRole('radio', { name: 'Light' }).getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(within(themeGroup).getByRole('radio', { name: 'Dark' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Preferences' }));

		await waitFor(() => {
			expect(preferencesStore.prefs.theme).toBe('dark');
			expect(themeStore.mode).toBe('dark');
		});
	});

	it('renders a single avatar in the header for OIDC accounts, displays SSO tag, hides Change Password, and opens avatar panel before file pick', async () => {
		authStore.authMode = 'oidc';
		authStore.principal = {
			accountId: 'acc-oidc-1',
			username: 'sso.user',
			displayName: 'SSO User',
			hasCustomDisplayName: false,
			email: 'sso@miru.local',
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'OIDC',
			avatarUrl: '/api/v1/users/acc-oidc-1/avatar',
			hasCustomAvatar: false
		};

		render(UserPreferencesModal);

		expect(document.querySelectorAll('img')).toHaveLength(1);
		expect(profile().querySelectorAll('img')).toHaveLength(0);
		expect(screen.getByText('SSO')).toBeTruthy();
		expect(screen.queryByRole('region', { name: 'Change Password' })).toBeNull();

		const fileInput = screen.getByLabelText('Upload Avatar') as HTMLInputElement;
		const inputClickSpy = vi.spyOn(fileInput, 'click').mockImplementation(() => {});

		await fireEvent.click(screen.getByRole('button', { name: 'Change avatar' }));
		expect(inputClickSpy).not.toHaveBeenCalled();
		const panel = screen.getByRole('group', { name: 'Profile Avatar' });
		expect(panel.textContent).toContain('PNG, JPEG, or WebP · max 512 KiB');

		await fireEvent.click(within(panel).getByRole('button', { name: 'Choose Image' }));
		expect(inputClickSpy).toHaveBeenCalledTimes(1);

		// Escape closes the inline avatar panel first while keeping the modal open
		const cancelEvent = new Event('cancel', { cancelable: true });
		document.querySelector('dialog')!.dispatchEvent(cancelEvent);
		expect(cancelEvent.defaultPrevented).toBe(true);
		await waitFor(() => expect(screen.queryByRole('group', { name: 'Profile Avatar' })).toBeNull());
		expect(preferencesStore.modalOpen).toBe(true);
	});

	it('places Relative Timestamps in Date & Time Format, updates Preview immediately, and shows Unsaved changes in footer', async () => {
		render(UserPreferencesModal);

		const dateTimeSection = screen.getByRole('region', { name: 'Date & Time Format' });
		const relSwitch = within(dateTimeSection).getByRole('switch', { name: 'Relative Timestamps' });
		const previewRow = within(dateTimeSection).getByText('Preview').parentElement!;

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

	it('shows the Year in Review link for linked users, admins, and AUTH_MODE=none, hides it for unlinked viewers, and navigates on click', async () => {
		vi.mocked(goto).mockClear();
		const savedTheme = preferencesStore.prefs.theme;

		// Linked USER sees personal subtitle and clicking closes modal, reverts unsaved preview, and navigates
		render(UserPreferencesModal);
		const userLink = screen.getByRole('link', { name: /Year in Review/ });
		expect(userLink.getAttribute('href')).toBe('/wrapped');
		expect(userLink.textContent).toContain('View your annual playback highlights');

		await fireEvent.click(screen.getByRole('radio', { name: savedTheme === 'light' ? 'Dark' : 'Light' }));
		await fireEvent.click(userLink);
		expect(preferencesStore.modalOpen).toBe(false);
		expect(themeStore.mode).toBe(savedTheme);
		expect(goto).toHaveBeenCalledWith('/wrapped');

		// Unlinked regular USER does not see the Year in Review link
		cleanup();
		vi.mocked(goto).mockClear();
		authStore.authMode = 'local';
		authStore.principal = { ...linkedPrincipal, role: 'USER', linkedMediaUserIds: [] };
		preferencesStore.openModal();
		render(UserPreferencesModal);
		expect(screen.queryByRole('link', { name: /Year in Review/ })).toBeNull();

		// Unlinked ADMIN sees the Year in Review link with server-wide subtitle
		cleanup();
		authStore.principal = { ...linkedPrincipal, role: 'ADMIN', linkedMediaUserIds: [] };
		preferencesStore.openModal();
		render(UserPreferencesModal);
		const adminLink = screen.getByRole('link', { name: /Year in Review/ });
		expect(adminLink.getAttribute('href')).toBe('/wrapped');
		expect(adminLink.textContent).toContain('View server-wide annual playback highlights');

		// Linked ADMIN sees personal subtitle
		cleanup();
		authStore.principal = { ...linkedPrincipal, role: 'ADMIN', linkedMediaUserIds: ['u-plex'] };
		preferencesStore.openModal();
		render(UserPreferencesModal);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View your annual playback highlights'
		);

		// AUTH_MODE=none shows the server-wide link
		cleanup();
		authStore.authMode = 'none';
		authStore.principal = {
			...linkedPrincipal,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'DEV_BYPASS',
			authProvider: 'NONE'
		};
		preferencesStore.openModal();
		render(UserPreferencesModal);
		expect(screen.getByRole('link', { name: /Year in Review/ }).textContent).toContain(
			'View server-wide annual playback highlights'
		);
	});
});
