import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import ErrorPage from './+error.svelte';

const pageState = vi.hoisted(() => ({
	status: 500,
	error: { message: 'Internal Error' } as { message?: string } | null
}));

vi.mock('$app/state', () => ({
	page: pageState
}));

describe('+error.svelte', () => {
	const reloadSpy = vi.fn();

	beforeEach(() => {
		reloadSpy.mockClear();
		vi.stubGlobal('location', { ...window.location, reload: reloadSpy });
		pageState.status = 500;
		pageState.error = { message: 'Internal Error' };
	});

	afterEach(() => {
		cleanup();
		vi.unstubAllGlobals();
	});

	it('renders an alert error state for 500/chunk errors with reload and Live Activity actions', async () => {
		render(ErrorPage);

		expect(screen.getByRole('alert')).toBeTruthy();
		expect(screen.getByText('Something went wrong')).toBeTruthy();
		expect(screen.getByText('HTTP 500')).toBeTruthy();
		expect(screen.queryByText('Internal Error')).toBeNull();
		expect(screen.getByRole('link', { name: 'Go to Live Activity' }).getAttribute('href')).toBe('/');

		await fireEvent.click(screen.getByRole('button', { name: 'Reload page' }));
		expect(reloadSpy).toHaveBeenCalledTimes(1);
	});

	it('displays a friendly custom error message when provided', () => {
		pageState.error = {
			message: "Couldn't load the updated page assets. Please reload the page to finish updating."
		};
		render(ErrorPage);

		expect(
			screen.getByText(
				"Couldn't load the updated page assets. Please reload the page to finish updating."
			)
		).toBeTruthy();
	});

	it('renders a non-alert 404 state with Live Activity link and Reload button', () => {
		pageState.status = 404;
		pageState.error = { message: 'Not Found' };
		render(ErrorPage);

		expect(screen.queryByRole('alert')).toBeNull();
		expect(screen.getByText('Page not found')).toBeTruthy();
		expect(screen.getByText('HTTP 404')).toBeTruthy();
		expect(screen.getByRole('link', { name: 'Go to Live Activity' }).getAttribute('href')).toBe('/');
		expect(screen.getByRole('button', { name: 'Reload page' })).toBeTruthy();
	});
});
