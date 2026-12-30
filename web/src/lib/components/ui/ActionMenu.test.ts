import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import ActionMenu, { type ActionMenuItem } from './ActionMenu.svelte';
import ConfirmDialog from './ConfirmDialog.svelte';

describe('ActionMenu', () => {
	afterEach(() => {
		cleanup();
	});

	it('opens via click, runs onselect for enabled items, and ignores disabled items', async () => {
		const onEdit = vi.fn();
		const onDisable = vi.fn();
		const onDelete = vi.fn();
		const items: ActionMenuItem[] = [
			{ id: 'link', label: 'Link Users', onselect: onEdit },
			{
				id: 'disable',
				label: 'Disable',
				disabled: true,
				title: 'Cannot disable your own account',
				onselect: onDisable
			},
			{
				id: 'delete',
				label: 'Delete',
				tone: 'danger',
				separatorBefore: true,
				opensDialog: true,
				onselect: onDelete
			}
		];

		render(ActionMenu, { props: { label: 'More actions for bob', items } });

		const trigger = screen.getByRole('button', { name: 'More actions for bob' });
		expect(trigger.getAttribute('aria-haspopup')).toBe('menu');
		expect(trigger.getAttribute('aria-expanded')).toBe('false');

		await fireEvent.click(trigger);

		const menu = await waitFor(() => screen.getByRole('menu'));
		expect(trigger.getAttribute('aria-expanded')).toBe('true');

		const disabledItem = within(menu).getByRole('menuitem', { name: 'Disable' });
		expect(disabledItem.getAttribute('aria-disabled')).toBe('true');
		expect(disabledItem.getAttribute('title')).toBe('Cannot disable your own account');
		await fireEvent.click(disabledItem);
		expect(onDisable).not.toHaveBeenCalled();

		expect(within(menu).getByRole('separator')).toBeTruthy();

		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Link Users' }));
		expect(onEdit).toHaveBeenCalledTimes(1);
		await waitFor(() => expect(screen.queryByRole('menu')).toBeNull());
	});

	it('opens with keyboard Enter and selects danger item', async () => {
		const onDelete = vi.fn();
		const items: ActionMenuItem[] = [
			{ id: 'delete', label: 'Delete', tone: 'danger', opensDialog: true, onselect: onDelete }
		];

		render(ActionMenu, { props: { label: 'More actions for target', items } });

		const trigger = screen.getByRole('button', { name: 'More actions for target' });
		await fireEvent.keyDown(trigger, { key: 'Enter' });

		const menu = await waitFor(() => screen.getByRole('menu'));
		const deleteItem = within(menu).getByRole('menuitem', { name: 'Delete' });
		expect(deleteItem.className).toContain('text-danger');
		expect(deleteItem.className).toContain('min-h-11');
		expect(deleteItem.className).toContain('sm:min-h-0');

		await fireEvent.click(deleteItem);
		expect(onDelete).toHaveBeenCalledTimes(1);
	});
});

describe('ConfirmDialog', () => {
	afterEach(() => {
		cleanup();
	});

	it('focuses Cancel on open, restores focus on cancel, blocks dismiss while busy, and surfaces errors', async () => {
		const trigger = document.createElement('button');
		trigger.textContent = 'Overflow';
		document.body.appendChild(trigger);

		let resolveConfirm!: (value: string | null) => void;
		const onconfirm = vi.fn(() => new Promise<string | null>((resolve) => (resolveConfirm = resolve)));
		const onOpenChange = vi.fn();

		const { rerender } = render(ConfirmDialog, {
			props: {
				open: true,
				onOpenChange,
				id: 'test-item',
				title: "Delete 'bob'?",
				description: 'Cannot be undone.',
				confirmLabel: 'Delete',
				busyLabel: 'Deleting…',
				onconfirm,
				returnFocusTo: trigger
			}
		});

		const dialog = await waitFor(() => screen.getByRole('dialog', { name: "Delete 'bob'?" }));
		const dragHandle = dialog.querySelector('[data-sheet-drag-handle]');
		expect(dragHandle).not.toBeNull();
		expect(dragHandle?.className).toContain('md:hidden');
		const cancelBtn = within(dialog).getByRole('button', { name: 'Cancel' });
		await waitFor(() => expect(document.activeElement).toBe(cancelBtn));

		// Confirm enters busy state and ignores Escape & duplicate clicks
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Delete' }));
		const busyBtn = await waitFor(
			() => within(dialog).getByRole('button', { name: 'Deleting…' }) as HTMLButtonElement
		);
		expect(busyBtn.disabled).toBe(true);
		await fireEvent.keyDown(dialog, { key: 'Escape' });
		expect(onOpenChange).not.toHaveBeenCalled();

		// Error keeps dialog open and displays alert
		resolveConfirm('Still referenced');
		await waitFor(() => expect(within(dialog).getByRole('alert').textContent).toBe('Still referenced'));
		expect(onOpenChange).not.toHaveBeenCalled();

		// Cancelling closes and clears error on reopen
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Cancel' }));
		expect(onOpenChange).toHaveBeenCalledWith(false);

		await rerender({
			open: false,
			onOpenChange,
			id: 'test-item',
			title: "Delete 'bob'?",
			description: 'Cannot be undone.',
			confirmLabel: 'Delete',
			busyLabel: 'Deleting…',
			onconfirm,
			returnFocusTo: trigger
		});
		await waitFor(() => expect(document.activeElement).toBe(trigger));

		await rerender({
			open: true,
			onOpenChange,
			id: 'test-item',
			title: "Delete 'bob'?",
			description: 'Cannot be undone.',
			confirmLabel: 'Delete',
			busyLabel: 'Deleting…',
			onconfirm,
			returnFocusTo: trigger
		});
		const reopened = await waitFor(() => screen.getByRole('dialog', { name: "Delete 'bob'?" }));
		expect(within(reopened).queryByRole('alert')).toBeNull();

		trigger.remove();
	});
});
