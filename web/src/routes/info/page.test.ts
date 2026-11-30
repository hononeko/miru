import { cleanup, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { goto } from '$app/navigation';
import { authStore } from '$stores/auth.svelte';
import InfoPage from './+page.svelte';

const pageState = vi.hoisted(() => ({ url: new URL('http://localhost/info') }));

vi.mock('$app/state', () => ({
	page: pageState
}));

vi.mock('$app/navigation', () => ({
	goto: vi.fn()
}));

describe('/info deep-link route', () => {
	beforeEach(() => {
		vi.mocked(goto).mockClear();
		authStore.loading = false;
		authStore.authMode = 'local';
		authStore.setupRequired = false;
		authStore.principal = {
			accountId: 'acc-1',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		authStore.principal = null;
		authStore.loading = true;
		pageState.url = new URL('http://localhost/info');
	});

	it('redirects a valid rating_key to /history?media=... with replaceState: true', async () => {
		pageState.url = new URL('http://localhost/info?rating_key=12345_abc-9');
		render(InfoPage);

		await waitFor(() => {
			expect(goto).toHaveBeenCalledWith('/history?media=12345_abc-9', { replaceState: true });
		});
		expect(screen.getByText('Redirecting to media details…')).toBeTruthy();
	});

	it('does not redirect while unauthenticated so +layout can preserve /info?rating_key= across login', async () => {
		authStore.principal = null;
		pageState.url = new URL('http://localhost/info?rating_key=42');
		render(InfoPage);

		await Promise.resolve();
		expect(goto).not.toHaveBeenCalled();
	});

	it('renders an accessible error state with link to /history when rating_key is missing', async () => {
		pageState.url = new URL('http://localhost/info');
		render(InfoPage);

		await Promise.resolve();
		expect(goto).not.toHaveBeenCalled();
		expect(screen.getByRole('alert')).toBeTruthy();
		expect(screen.getByText('Missing media link')).toBeTruthy();
		const historyLink = screen.getByRole('link', { name: 'Go to Playback History' });
		expect(historyLink.getAttribute('href')).toBe('/history');
	});

	it('renders an accessible error state and does not redirect when rating_key is invalid', async () => {
		pageState.url = new URL('http://localhost/info?rating_key=bad%2Fkey%3B1');
		render(InfoPage);

		await Promise.resolve();
		expect(goto).not.toHaveBeenCalled();
		expect(screen.getByRole('alert')).toBeTruthy();
		expect(screen.getByText('Invalid media link')).toBeTruthy();
		const historyLink = screen.getByRole('link', { name: 'Go to Playback History' });
		expect(historyLink.getAttribute('href')).toBe('/history');
	});
});
