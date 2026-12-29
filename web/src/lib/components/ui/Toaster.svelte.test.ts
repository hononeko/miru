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
		const detail = screen.getByText('miru.db.gz (14 MiB)');
		expect(detail.getAttribute('title')).toBe('miru.db.gz (14 MiB)');

		const link = screen.getByRole('link', { name: 'View backups' });
		expect(link.getAttribute('href')).toBe('/admin#backups');
		expect(screen.getByTestId('toast-announcer-polite').textContent).toContain('Backup created');

		const dismissBtn = screen.getByRole('button', { name: 'Dismiss notification: Backup created' });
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

	it('caps desktop visible stack at 3 and supports clearing overflow bursts', async () => {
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
		const overflow = screen.getByTestId('miru-toast-overflow');
		expect(overflow.textContent).toContain('+1');
		expect(overflow.textContent).toContain('earlier');

		await fireEvent.click(screen.getByRole('button', { name: 'Clear all' }));
		expect(toastsStore.items).toHaveLength(0);
	});

	it('ignores touch pointerenter so mobile taps do not permanently freeze timers', async () => {
		const { getByTestId } = render(Toaster);

		toastsStore.push({
			tone: 'info',
			title: 'Library sync complete',
			durationMs: 5_000
		});

		await screen.findByTestId('miru-toast');
		const viewport = getByTestId('miru-toaster');
		expect(viewport.dataset.paused).toBe('false');

		await fireEvent(
			viewport,
			new PointerEvent('pointerenter', { pointerType: 'touch', bubbles: false })
		);
		expect(viewport.dataset.paused).toBe('false');

		await fireEvent(
			viewport,
			new PointerEvent('pointerenter', { pointerType: 'mouse', bubbles: false })
		);
		expect(viewport.dataset.paused).toBe('true');

		await fireEvent(
			viewport,
			new PointerEvent('pointerleave', { pointerType: 'mouse', bubbles: false })
		);
		expect(viewport.dataset.paused).toBe('false');

		// Hover + keyboard focus track independently: pointerleave must not resume while focused.
		await fireEvent(
			viewport,
			new PointerEvent('pointerenter', { pointerType: 'mouse', bubbles: false })
		);
		await fireEvent.focusIn(viewport);
		await fireEvent(
			viewport,
			new PointerEvent('pointerleave', { pointerType: 'mouse', bubbles: false })
		);
		expect(viewport.dataset.paused).toBe('true');

		await fireEvent.focusOut(viewport, { relatedTarget: document.body });
		expect(viewport.dataset.paused).toBe('false');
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

	it('renders compact save capsules with Undo action, in-place repulse updates, and dismiss button', async () => {
		const onUndo = vi.fn();
		render(Toaster);

		toastsStore.push({
			variant: 'compact',
			tone: 'success',
			title: 'Saved',
			dedupeKey: 'settings:preferences:appearance',
			action: { label: 'Undo', icon: 'undo', onclick: onUndo },
			durationMs: null,
			notifyInBackground: false
		});

		const toast = await screen.findByTestId('miru-toast');
		expect(toast.dataset.toastVariant).toBe('compact');
		expect(toast.dataset.toastKey).toBe('settings:preferences:appearance');
		expect(toast.dataset.toastUpdates).toBe('1');
		expect(screen.getByTestId('toast-announcer-polite').textContent).toBe('Saved. Actions available.');

		// Second identical save updates in place, increments updateCount, and re-keys live-region span.
		const firstSpan = screen.getByTestId('toast-announcer-polite').querySelector('span');
		toastsStore.push({
			variant: 'compact',
			tone: 'success',
			title: 'Saved',
			dedupeKey: 'settings:preferences:appearance',
			action: { label: 'Undo', icon: 'undo', onclick: onUndo },
			durationMs: null,
			notifyInBackground: false
		});

		await vi.waitFor(() => {
			const updated = screen.getByTestId('miru-toast');
			expect(updated).toBe(toast);
			expect(updated.dataset.toastUpdates).toBe('2');
			expect(screen.getByTestId('toast-announcer-polite').querySelector('span')).not.toBe(firstSpan);
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Undo' }));
		expect(onUndo).toHaveBeenCalledTimes(1);
		expect(toastsStore.items).toHaveLength(0);
	});

	it('restores keyboard focus to the prior trigger when dismissing the last toast via Escape', async () => {
		const trigger = document.createElement('button');
		trigger.type = 'button';
		trigger.textContent = 'Save setting';
		document.body.appendChild(trigger);

		try {
			render(Toaster);
			trigger.focus();

			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: 'Policy saved',
				durationMs: null,
				notifyInBackground: false
			});

			const toast = await screen.findByTestId('miru-toast');
			const dismissBtn = screen.getByRole('button', { name: 'Dismiss notification: Policy saved' });
			await fireEvent.focusIn(toast, { relatedTarget: trigger });
			dismissBtn.focus();

			await fireEvent.keyDown(dismissBtn, { key: 'Escape' });
			await vi.waitFor(() => {
				expect(toastsStore.items).toHaveLength(0);
				expect(document.activeElement).toBe(trigger);
			});
		} finally {
			trigger.remove();
		}
	});
});
