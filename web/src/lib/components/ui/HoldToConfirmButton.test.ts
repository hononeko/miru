import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Confirmation from './Confirmation.svelte';
import ConfirmPopover from './ConfirmPopover.svelte';
import HoldToConfirmButton, {
	HOLD_TO_CONFIRM_DURATION_MS,
	type HoldConfirmStatus
} from './HoldToConfirmButton.svelte';

describe('HoldToConfirmButton', () => {
	afterEach(() => {
		vi.useRealTimers();
		vi.restoreAllMocks();
		delete document.documentElement.dataset.motion;
		cleanup();
	});

	it('arms on first click, confirms on second click, ignores early release, and fires on full hold', async () => {
		vi.useFakeTimers();
		const onconfirm = vi.fn();
		const statuses: HoldConfirmStatus[] = [];

		render(HoldToConfirmButton, {
			props: {
				label: 'Hold to revoke API key',
				busyLabel: 'Revoking…',
				busy: false,
				onstatuschange: (next) => statuses.push(next),
				onconfirm
			}
		});

		const btn = screen.getByRole('button', { name: 'Hold to revoke API key' });
		expect(btn.className).toContain('w-full');
		expect(btn.className).toContain('bg-danger-soft');
		expect(btn.className).toContain('transition-[border-color,background-color,scale]');
		expect(btn.getAttribute('data-hold-progress')).toBe('0.00');

		// Right-click does not start a hold
		await fireEvent.pointerDown(btn, { button: 2, pointerType: 'mouse', pointerId: 1 });
		expect(btn.getAttribute('data-holding')).toBeNull();

		// Early release after partial hold (>= 250ms) cancels cleanly and suppresses trailing click
		await fireEvent.pointerDown(btn, { button: 0, pointerType: 'mouse', pointerId: 2 });
		expect(btn.getAttribute('data-holding')).toBe('true');
		await vi.advanceTimersByTimeAsync(HOLD_TO_CONFIRM_DURATION_MS / 2);
		// Ease-in curve starts slower and finishes fast: halfway through hold duration, fill is ~25% (< 50%)
		const midProgress = Number(btn.getAttribute('data-hold-progress'));
		expect(midProgress).toBeGreaterThan(0.15);
		expect(midProgress).toBeLessThan(0.35);
		await fireEvent.pointerUp(btn, { button: 0, pointerType: 'mouse', pointerId: 2 });
		await fireEvent.click(btn);
		expect(btn.getAttribute('data-holding')).toBeNull();
		expect(btn.getAttribute('data-armed')).toBeNull();
		expect(btn.getAttribute('data-hold-progress')).toBe('0.00');
		expect(statuses.at(-1)).toBe('released');
		await vi.advanceTimersByTimeAsync(HOLD_TO_CONFIRM_DURATION_MS);
		expect(onconfirm).not.toHaveBeenCalled();

		// Accessible click-twice fallback: 1st click arms without confirming; 2nd click confirms
		await fireEvent.click(btn);
		expect(onconfirm).not.toHaveBeenCalled();
		expect(btn.getAttribute('data-armed')).toBe('true');
		expect(btn.textContent?.trim()).toBe('Click again to revoke API key');
		expect(statuses.at(-1)).toBe('armed');

		await fireEvent.click(btn);
		expect(onconfirm).toHaveBeenCalledTimes(1);

		// Full hold also fires once
		await vi.advanceTimersByTimeAsync(0);
		await fireEvent.pointerDown(btn, { button: 0, pointerType: 'mouse', pointerId: 3 });
		await vi.advanceTimersByTimeAsync(HOLD_TO_CONFIRM_DURATION_MS);
		expect(onconfirm).toHaveBeenCalledTimes(2);
	});

	it('supports keyboard hold and double-tap, and preserves focus via aria-disabled while busy', async () => {
		vi.useFakeTimers();
		const onconfirm = vi.fn();

		const { rerender } = render(HoldToConfirmButton, {
			props: {
				label: 'Hold to delete webhook',
				busyLabel: 'Deleting…',
				busy: false,
				durationMs: 600,
				onconfirm
			}
		});

		const btn = screen.getByRole('button', { name: 'Hold to delete webhook' });

		// Partial keyboard hold released early cancels without arming
		await fireEvent.keyDown(btn, { key: ' ' });
		expect(btn.getAttribute('data-holding')).toBe('true');
		await vi.advanceTimersByTimeAsync(350);
		await fireEvent.keyUp(btn, { key: ' ' });
		expect(btn.getAttribute('data-holding')).toBeNull();
		expect(btn.getAttribute('data-armed')).toBeNull();
		await vi.advanceTimersByTimeAsync(500);
		expect(onconfirm).not.toHaveBeenCalled();

		// Quick Space double-tap arms then confirms without requiring a sustained hold
		await fireEvent.keyDown(btn, { key: ' ' });
		await vi.advanceTimersByTimeAsync(50);
		await fireEvent.keyUp(btn, { key: ' ' });
		expect(btn.getAttribute('data-armed')).toBe('true');
		expect(onconfirm).not.toHaveBeenCalled();

		await fireEvent.keyDown(btn, { key: ' ' });
		await vi.advanceTimersByTimeAsync(50);
		await fireEvent.keyUp(btn, { key: ' ' });
		expect(onconfirm).toHaveBeenCalledTimes(1);

		// Full Enter hold triggers confirm
		await vi.advanceTimersByTimeAsync(0);
		await fireEvent.keyDown(btn, { key: 'Enter' });
		await vi.advanceTimersByTimeAsync(600);
		expect(onconfirm).toHaveBeenCalledTimes(2);

		// Busy state locks via aria-disabled (keeping focus on retry) with full-width fill
		await rerender({
			label: 'Hold to delete webhook',
			busyLabel: 'Deleting…',
			busy: true,
			durationMs: 600,
			onconfirm
		});
		expect(btn.hasAttribute('disabled')).toBe(false);
		expect(btn.getAttribute('aria-disabled')).toBe('true');
		expect(btn.textContent).toContain('Deleting…');
		expect(btn.getAttribute('data-hold-progress')).toBe('1.00');

		// Clearing busy after a failure resets progress so the user can retry
		await rerender({
			label: 'Hold to delete webhook',
			busyLabel: 'Deleting…',
			busy: false,
			durationMs: 600,
			onconfirm
		});
		expect(btn.getAttribute('aria-disabled')).toBeNull();
		expect(btn.getAttribute('data-hold-progress')).toBe('0.00');
		expect(btn.textContent?.trim()).toBe('Hold to delete webhook');
	});

	it('falls back to the classic Cancel / Confirm buttons in Confirmation when reduced motion is active', async () => {
		const onconfirm = vi.fn();
		const oncancel = vi.fn();
		document.documentElement.dataset.motion = 'reduced';

		render(Confirmation, {
			props: {
				titleId: 'test-confirm',
				title: 'Delete backup?',
				target: 'miru-backup-2026.db.gz',
				targetMeta: 'Local · 11.3 MB',
				description: 'Permanently delete from disk.',
				confirmLabel: 'Delete backup',
				busyLabel: 'Deleting…',
				busy: false,
				holdToConfirm: true,
				oncancel,
				onconfirm
			}
		});

		expect(screen.getByText('miru-backup-2026.db.gz')).toBeTruthy();
		expect(screen.getByText('Local · 11.3 MB')).toBeTruthy();
		expect(screen.queryByRole('button', { name: /Hold to/i })).toBeNull();
		expect(screen.getByRole('button', { name: 'Cancel' })).toBeTruthy();

		const classicConfirm = screen.getByRole('button', { name: 'Delete backup' });
		await fireEvent.click(classicConfirm);
		expect(onconfirm).toHaveBeenCalledTimes(1);

		// Turning off reduced motion switches live to hold-to-confirm with Cancel + status hint
		document.documentElement.dataset.motion = 'full';
		await waitFor(() => {
			expect(screen.getByRole('button', { name: 'Hold to delete backup' })).toBeTruthy();
			expect(screen.getByRole('button', { name: 'Cancel' })).toBeTruthy();
			expect(screen.getByRole('status').textContent).toContain('Hold 1s or click twice');
		});
	});

	it('renders ConfirmPopover as a dimmed bottom sheet on mobile viewports (< 768px)', async () => {
		const originalMatchMedia = window.matchMedia;
		window.matchMedia = vi.fn().mockImplementation((query: string) => ({
			matches: query === '(max-width: 767px)',
			media: query,
			onchange: null,
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			addListener: vi.fn(),
			removeListener: vi.fn(),
			dispatchEvent: vi.fn()
		}));

		try {
			render(ConfirmPopover, {
				props: {
					open: true,
					onOpenChange: vi.fn(),
					titleId: 'mobile-sheet-test',
					title: 'Delete backup?',
					target: 'miru-backup.db.gz',
					description: 'Permanently delete from disk.',
					confirmLabel: 'Delete backup',
					busyLabel: 'Deleting…',
					busy: false,
					holdToConfirm: true,
					onconfirm: vi.fn()
				}
			});

			const sheet = await screen.findByRole('dialog', { name: 'Delete backup?' });
			expect(sheet.getAttribute('data-confirm-sheet')).toBe('true');
			expect(document.querySelector('.miru-modal-backdrop')).toBeTruthy();
			expect(screen.getByRole('button', { name: 'Cancel' })).toBeTruthy();
			const holdBtn = screen.getByRole('button', { name: 'Hold to delete backup' });
			expect(holdBtn.querySelector('[data-hold-rail="true"]')?.className).toContain('top-0');
		} finally {
			window.matchMedia = originalMatchMedia;
		}
	});
});
