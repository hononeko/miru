import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { toastsStore } from '$stores/toasts.svelte';
import Toaster from './Toaster.svelte';

describe('Toaster', () => {
	beforeEach(() => {
		document.documentElement.dataset.motion = 'reduced';
		toastsStore.reset();
	});

	afterEach(() => {
		toastsStore.reset();
		cleanup();
		delete document.documentElement.dataset.motion;
		vi.restoreAllMocks();
	});

	it('renders notifications with tone, detail, action link, and dismiss button', async () => {
		render(Toaster);

		// Idle live regions must not expose phantom empty role="status" / role="alert" nodes globally.
		expect(screen.queryByRole('status')).toBeNull();
		expect(screen.queryByRole('alert')).toBeNull();
		expect(screen.getByTestId('toast-announcer-polite').getAttribute('aria-live')).toBe('polite');
		expect(screen.getByTestId('toast-announcer-assertive').getAttribute('aria-live')).toBe('assertive');

		toastsStore.push({
			tone: 'success',
			title: 'Backup created',
			detail: 'miru.db.gz (14 MiB)',
			action: { label: 'View backups', href: '/admin#backups' },
			durationMs: null
		});

		const toast = await screen.findByTestId('miru-toast');
		expect(toast.dataset.toastTone).toBe('success');
		expect(screen.getByText('Backup created')).toBeTruthy();
		expect(screen.getByText('miru.db.gz (14 MiB)')).toBeTruthy();

		const link = screen.getByRole('link', { name: 'View backups' });
		expect(link.getAttribute('href')).toBe('/admin#backups');
		expect(screen.getByTestId('toast-announcer-polite').textContent).toContain('Backup created');

		const dismissBtn = screen.getByRole('button', { name: 'Dismiss notification' });
		await fireEvent.click(dismissBtn);
		expect(toastsStore.items).toHaveLength(0);
	});

	it('dismisses the focused toast on Escape and uses assertive announcer for errors', async () => {
		render(Toaster);

		toastsStore.push({
			tone: 'error',
			title: 'Tautulli import failed',
			detail: 'Remote API timed out',
			durationMs: null
		});

		const toast = await screen.findByTestId('miru-toast');
		expect(toast.dataset.toastTone).toBe('error');
		expect(screen.getByTestId('toast-announcer-assertive').textContent).toContain('Tautulli import failed');

		await fireEvent.keyDown(toast, { key: 'Escape' });
		expect(toastsStore.items).toHaveLength(0);
	});

	it('caps desktop visible stack at 3 and displays an overflow count chip', async () => {
		render(Toaster);

		for (let i = 1; i <= 4; i++) {
			toastsStore.push({
				tone: 'info',
				title: `Job ${i} finished`,
				durationMs: null
			});
		}

		const toasts = await screen.findAllByTestId('miru-toast');
		expect(toasts).toHaveLength(3);
		expect(screen.getByText('+1 earlier')).toBeTruthy();
	});

	it('opens and closes HTML popover top-layer when supported', async () => {
		const showPopover = vi.fn();
		const hidePopover = vi.fn();
		let open = false;
		showPopover.mockImplementation(() => {
			open = true;
		});
		hidePopover.mockImplementation(() => {
			open = false;
		});

		const { getByTestId } = render(Toaster);
		const viewport = getByTestId('miru-toaster') as HTMLElement & {
			showPopover?: () => void;
			hidePopover?: () => void;
		};
		viewport.showPopover = showPopover;
		viewport.hidePopover = hidePopover;
		const origMatches = viewport.matches.bind(viewport);
		vi.spyOn(viewport, 'matches').mockImplementation((sel) =>
			sel === ':popover-open' ? open : origMatches(sel)
		);

		toastsStore.push({
			tone: 'info',
			title: 'Libraries synced',
			durationMs: null
		});
		const toast = await screen.findByTestId('miru-toast');
		expect(toast.textContent).toContain('Libraries synced');
		expect(showPopover).toHaveBeenCalledTimes(1);
		expect(viewport.dataset.miruToasterOpen).toBe('true');

		toastsStore.dismiss(toast.dataset.toastId!);
		await vi.waitFor(() => {
			expect(hidePopover).toHaveBeenCalledTimes(1);
			expect(viewport.dataset.miruToasterOpen).toBe('false');
		});
	});
});
