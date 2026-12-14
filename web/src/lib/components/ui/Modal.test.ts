import { cleanup, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Modal from './Modal.svelte';
import Sheet from './Sheet.svelte';

describe('Modal & Sheet exit transition state preservation', () => {
	afterEach(() => {
		cleanup();
	});

	it('Modal preserves its open title and description while closing and notifies onOpenChangeComplete after exit', async () => {
		const onOpenChangeComplete = vi.fn();
		const view = render(Modal, {
			open: true,
			onOpenChange: vi.fn(),
			onOpenChangeComplete,
			title: 'Edit bundle · Movies',
			description: 'Editing bundle members'
		});

		const dialog = screen.getByRole('dialog');
		expect(screen.getByRole('heading', { name: 'Edit bundle · Movies' })).toBeTruthy();

		let finishExit!: () => void;
		const exitFinished = new Promise<void>((resolve) => {
			finishExit = resolve;
		});
		dialog.getAnimations = () => [{ finished: exitFinished } as unknown as Animation];

		await view.rerender({
			open: false,
			onOpenChange: vi.fn(),
			onOpenChangeComplete,
			title: 'New library bundle',
			description: 'Fallback description'
		});

		expect(dialog.getAttribute('data-state')).toBe('closed');
		expect(screen.getByRole('heading', { name: 'Edit bundle · Movies' })).toBeTruthy();
		expect(screen.getByText('Editing bundle members')).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'New library bundle' })).toBeNull();

		finishExit();
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
			expect(onOpenChangeComplete).toHaveBeenCalledWith(false);
		});
	});

	it('Sheet preserves its open title while closing and notifies onOpenChangeComplete after exit', async () => {
		const onOpenChangeComplete = vi.fn();
		const view = render(Sheet, {
			open: true,
			onOpenChange: vi.fn(),
			onOpenChangeComplete,
			title: 'Schedule · Library Sync',
			description: 'Cron schedule'
		});

		const dialog = screen.getByRole('dialog');
		expect(screen.getByRole('heading', { name: 'Schedule · Library Sync' })).toBeTruthy();

		let finishExit!: () => void;
		const exitFinished = new Promise<void>((resolve) => {
			finishExit = resolve;
		});
		dialog.getAnimations = () => [{ finished: exitFinished } as unknown as Animation];

		await view.rerender({
			open: false,
			onOpenChange: vi.fn(),
			onOpenChangeComplete,
			title: 'Edit Schedule',
			description: 'Fallback'
		});

		expect(dialog.getAttribute('data-state')).toBe('closed');
		expect(screen.getByRole('heading', { name: 'Schedule · Library Sync' })).toBeTruthy();
		expect(screen.queryByRole('heading', { name: 'Edit Schedule' })).toBeNull();

		finishExit();
		await waitFor(() => {
			expect(screen.queryByRole('dialog')).toBeNull();
			expect(onOpenChangeComplete).toHaveBeenCalledWith(false);
		});
	});
});
