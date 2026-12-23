import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { consumePendingAuthRedirect } from '$lib/authRedirect';
import { authStore } from '$stores/auth.svelte';
import { testPassword, testWeakPassword } from '$testing/testCredentials';
import LoginPage from './+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/login') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

describe('Login page OIDC click handling', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		sessionStorage.clear();
		authStore.oidcEnabled = true;
		authStore.localEnabled = true;
		authStore.oidcDisplayName = 'Mock SSO';
		authStore.oidcLoginUrl = '/api/v1/auth/oidc/login';
	});

	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		cleanup();
		sessionStorage.clear();
		pageState.url = new URL('http://localhost/login');
		authStore.oidcEnabled = false;
		authStore.localEnabled = true;
		authStore.oidcDisplayName = 'SSO';
		authStore.oidcLoginUrl = null;
	});

	it('disables the OIDC link on primary click, blocks repeat clicks, and resets on pageshow', async () => {
		render(LoginPage);

		const ssoLink = screen.getByRole('link', { name: 'Sign in with Mock SSO' });
		const submitBtn = screen.getByRole('button', { name: 'Sign In' }) as HTMLButtonElement;
		expect(ssoLink.getAttribute('aria-disabled')).toBeNull();
		expect(submitBtn.disabled).toBe(false);

		// Modifier clicks (e.g. open in new tab) should not lock the current tab button.
		await fireEvent.click(ssoLink, { ctrlKey: true });
		expect(ssoLink.getAttribute('aria-disabled')).toBeNull();
		expect(screen.getByText('Sign in with Mock SSO')).toBeTruthy();

		// Primary click triggers processing state and disables both buttons.
		await fireEvent.click(ssoLink, { button: 0 });
		expect(ssoLink.getAttribute('aria-disabled')).toBe('true');
		expect(ssoLink.getAttribute('aria-busy')).toBe('true');
		expect(ssoLink.getAttribute('tabindex')).toBe('-1');
		expect(screen.getByText('Redirecting to Mock SSO…')).toBeTruthy();
		expect(submitBtn.disabled).toBe(true);

		// Repeat click while redirecting is cancelled.
		const repeatEvent = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0 });
		ssoLink.dispatchEvent(repeatEvent);
		expect(repeatEvent.defaultPrevented).toBe(true);

		// Browser bfcache pageshow restores interactive state.
		await fireEvent(window, new Event('pageshow'));
		expect(ssoLink.getAttribute('aria-disabled')).toBeNull();
		expect(ssoLink.getAttribute('aria-busy')).toBeNull();
		expect(screen.getByText('Sign in with Mock SSO')).toBeTruthy();
		expect(submitBtn.disabled).toBe(false);
	});

	it('recovers automatically after the 10s safety fallback timeout if navigation stalls', async () => {
		vi.useFakeTimers();
		render(LoginPage);

		const ssoLink = screen.getByRole('link', { name: 'Sign in with Mock SSO' });
		await fireEvent.click(ssoLink, { button: 0 });
		expect(ssoLink.getAttribute('aria-disabled')).toBe('true');

		await vi.advanceTimersByTimeAsync(10_000);
		expect(ssoLink.getAttribute('aria-disabled')).toBeNull();
		expect(screen.getByText('Sign in with Mock SSO')).toBeTruthy();
	});

	it('renders the login error alert with shake feedback and remounts it on consecutive failures', async () => {
		const loginSpy = vi.spyOn(authStore, 'login').mockRejectedValue(new Error('Invalid credentials'));
		try {
			render(LoginPage);

			const usernameInput = screen.getByLabelText('Username');
			const passwordInput = screen.getByLabelText('Password');
			const submitBtn = screen.getByRole('button', { name: 'Sign In' });
			const ssoLink = screen.getByRole('link', { name: 'Sign in with Mock SSO' });
			// Only one primary filled button when both SSO and local sign-in are shown
			expect(submitBtn.className).toContain('btn-sheen');
			expect(submitBtn.className).toContain('bg-primary');
			expect(ssoLink.className).toContain('bg-transparent');
			expect(ssoLink.className).not.toContain('bg-accent');

			await fireEvent.input(usernameInput, { target: { value: 'admin' } });
			await fireEvent.input(passwordInput, { target: { value: testWeakPassword() } });
			await fireEvent.submit(submitBtn.closest('form')!);

			const firstAlert = await screen.findByRole('alert');
			expect(firstAlert.className).toContain('animate-shake');
			// Local credential error sits inside the form near the submit button
			expect(submitBtn.closest('form')?.contains(firstAlert)).toBe(true);

			await fireEvent.submit(submitBtn.closest('form')!);
			const secondAlert = await screen.findByRole('alert');
			expect(secondAlert.className).toContain('animate-shake');
			expect(secondAlert).not.toBe(firstAlert);
		} finally {
			loginSpy.mockRestore();
		}
	});

	it('redirects to validated ?next=/info?rating_key=42 after local login and saves it for OIDC', async () => {
		pageState.url = new URL('http://localhost/login?next=%2Finfo%3Frating_key%3D42');
		const loginSpy = vi.spyOn(authStore, 'login').mockResolvedValue({
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		});

		render(LoginPage);

		const ssoLink = screen.getByRole('link', { name: 'Sign in with Mock SSO' });
		await fireEvent.click(ssoLink, { button: 0 });
		expect(consumePendingAuthRedirect()).toBe('/info?rating_key=42');

		// Reset OIDC pending state via pageshow so local submit button becomes enabled again
		const loginPassword = testPassword();
		await fireEvent(window, new Event('pageshow'));
		await fireEvent.input(screen.getByLabelText('Username'), { target: { value: 'admin' } });
		await fireEvent.input(screen.getByLabelText('Password'), { target: { value: loginPassword } });
		await fireEvent.submit(screen.getByRole('button', { name: 'Sign In' }).closest('form')!);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/info?rating_key=42');
		});
		expect(loginSpy).toHaveBeenCalledWith('admin', loginPassword);
	});

	it('rejects unsafe external ?next=//evil.com for both local login and OIDC redirect storage', async () => {
		pageState.url = new URL('http://localhost/login?next=%2F%2Fevil.com');
		vi.spyOn(authStore, 'login').mockResolvedValue({
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		});

		render(LoginPage);

		const ssoLink = screen.getByRole('link', { name: 'Sign in with Mock SSO' });
		await fireEvent.click(ssoLink, { button: 0 });
		expect(consumePendingAuthRedirect()).toBeNull();

		await fireEvent(window, new Event('pageshow'));
		await fireEvent.input(screen.getByLabelText('Username'), { target: { value: 'admin' } });
		await fireEvent.input(screen.getByLabelText('Password'), { target: { value: testPassword() } });
		await fireEvent.submit(screen.getByRole('button', { name: 'Sign In' }).closest('form')!);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/');
		});
	});
});
