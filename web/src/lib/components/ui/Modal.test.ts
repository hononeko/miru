import { createRawSnippet } from 'svelte';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import Modal from './Modal.svelte';
import Sheet, { type SheetCloseReason } from './Sheet.svelte';

describe('Modal & Sheet close button visibility', () => {
	afterEach(() => {
		cleanup();
	});

	it('shows header close X on Modal when no footer is present and hides it when footer provides Close/Cancel', () => {
		const view = render(Modal, {
			open: true,
			onOpenChange: vi.fn(),
			title: 'Read-only notice'
		});
		expect(screen.getByRole('button', { name: 'Close panel' })).toBeTruthy();

		view.unmount();

		const footer = createRawSnippet(() => ({
			render: () => '<button type="button">Cancel</button>'
		}));
		render(Modal, {
			open: true,
			onOpenChange: vi.fn(),
			title: 'Form modal',
			footer
		});
		expect(screen.queryByRole('button', { name: 'Close panel' })).toBeNull();
		expect(screen.getByRole('button', { name: 'Cancel' })).toBeTruthy();
	});

	it('shows header close X on Sheet by default and hides it when showCloseButton is false', () => {
		const view = render(Sheet, {
			open: true,
			onOpenChange: vi.fn(),
			title: 'Play Details'
		});
		expect(screen.getByRole('button', { name: 'Close panel' })).toBeTruthy();
		const sheetBody = screen.getByRole('dialog').querySelector('[data-sheet-body]');
		expect(sheetBody?.className).toContain('miru-overlay-scroll');

		view.unmount();

		render(Sheet, {
			open: true,
			onOpenChange: vi.fn(),
			showCloseButton: false,
			title: 'Terminate Active Stream'
		});
		expect(screen.queryByRole('button', { name: 'Close panel' })).toBeNull();
	});
});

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

describe('Sheet upgraded slots, dirty-guard, and centered desktop layout', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders banner and footer snippets, hides default close X when footer is present, and supports desktopLayout="center"', () => {
		const banner = createRawSnippet(() => ({
			render: () => '<div role="alert">Unsaved warning</div>'
		}));
		const footer = createRawSnippet(() => ({
			render: () => '<button type="button">Save changes</button>'
		}));
		const children = createRawSnippet(() => ({
			render: () => '<p>Sheet body</p>'
		}));

		render(Sheet, {
			open: true,
			onOpenChange: vi.fn(),
			desktopLayout: 'center',
			title: 'Edit Webhook',
			banner,
			footer,
			children
		});

		const dialog = screen.getByRole('dialog');
		expect(dialog.className).toContain('md:top-1/2');
		expect(dialog.querySelector('[data-sheet-drag-handle]')).not.toBeNull();
		expect(screen.getByRole('alert').textContent).toBe('Unsaved warning');
		expect(screen.getByText('Sheet body')).toBeTruthy();
		expect(screen.getByRole('button', { name: 'Save changes' })).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Close panel' })).toBeNull();
	});

	it('blocks close-button and Escape dismissal when onBeforeClose returns false and passes the close reason', async () => {
		const onOpenChange = vi.fn();
		const reasons: SheetCloseReason[] = [];
		let allowClose = false;

		render(Sheet, {
			open: true,
			onOpenChange,
			onBeforeClose: (reason) => {
				reasons.push(reason);
				return allowClose;
			},
			title: 'Manage Account'
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Close panel' }));
		expect(reasons).toEqual(['close-button']);
		expect(onOpenChange).not.toHaveBeenCalled();

		await fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' });
		expect(reasons).toEqual(['close-button', 'escape']);
		expect(onOpenChange).not.toHaveBeenCalled();

		allowClose = true;
		await fireEvent.click(screen.getByRole('button', { name: 'Close panel' }));
		expect(onOpenChange).toHaveBeenCalledWith(false);
	});

	it('prevents Escape and outside dismissal without invoking onBeforeClose when ignoreOutsideAndEscape is true', async () => {
		const onOpenChange = vi.fn();
		const onBeforeClose = vi.fn(() => true);

		const view = render(Sheet, {
			open: true,
			onOpenChange,
			onBeforeClose,
			ignoreOutsideAndEscape: true,
			title: 'Manage Account'
		});

		const dialog = screen.getByRole('dialog');
		await fireEvent.keyDown(dialog, { key: 'Escape' });
		await fireEvent.keyDown(document, { key: 'Escape' });
		await fireEvent.pointerDown(document.body);
		await fireEvent.click(document.body);

		expect(onOpenChange).not.toHaveBeenCalled();
		expect(onBeforeClose).not.toHaveBeenCalled();

		// Once ignoreOutsideAndEscape clears, Escape flows through onBeforeClose and closes normally
		await view.rerender({
			open: true,
			onOpenChange,
			onBeforeClose,
			ignoreOutsideAndEscape: false,
			title: 'Manage Account'
		});

		await fireEvent.keyDown(dialog, { key: 'Escape' });
		expect(onBeforeClose).toHaveBeenCalledWith('escape');
		expect(onOpenChange).toHaveBeenCalledWith(false);
	});

	it('applies size classes on Sheet desktopLayout="center" and Modal wrapper and exposes data-modal-body', () => {
		const smView = render(Modal, {
			open: true,
			onOpenChange: vi.fn(),
			title: 'Small modal',
			size: 'sm'
		});
		const smDialog = screen.getByRole('dialog');
		expect(smDialog.className).toContain('md:w-[min(480px,calc(100vw-2rem))]');
		expect(smDialog.querySelector('[data-modal-body]')).not.toBeNull();
		expect(smDialog.querySelector('[data-sheet-body]')).not.toBeNull();
		smView.unmount();

		const lgView = render(Sheet, {
			open: true,
			onOpenChange: vi.fn(),
			desktopLayout: 'center',
			size: 'lg',
			title: 'Large centered sheet'
		});
		const lgDialog = screen.getByRole('dialog');
		expect(lgDialog.className).toContain('md:w-[min(620px,calc(100vw-2rem))]');
		expect(lgDialog.querySelector('[data-modal-body]')).not.toBeNull();
		lgView.unmount();
	});

	it('renders custom content directly without sheet header chrome when bare is true', () => {
		const children = createRawSnippet(() => ({
			render: () => '<div><h2 id="bare-title">Custom Hero</h2><p>Custom body</p></div>'
		}));

		const view = render(Sheet, {
			open: true,
			bare: true,
			ariaLabelledby: 'bare-title',
			onOpenChange: vi.fn(),
			contentClass: 'custom-bare-dialog',
			children
		});

		const dialog = screen.getByRole('dialog');
		expect(dialog.className).toContain('custom-bare-dialog');
		expect(dialog.getAttribute('aria-labelledby')).toBe('bare-title');
		expect(dialog.querySelector('[data-sheet-body]')).toBeNull();
		expect(screen.getByText('Custom Hero')).toBeTruthy();
		expect(screen.getByText('Custom body')).toBeTruthy();
		view.unmount();
	});

	it('submits the wrapped form on Cmd+Enter and Ctrl+Enter unless busy', async () => {
		const onsubmit = vi.fn((e: SubmitEvent) => e.preventDefault());
		const children = createRawSnippet(() => ({
			render: () => '<input id="shortcut-input" type="text" />'
		}));

		const view = render(Modal, {
			open: true,
			onOpenChange: vi.fn(),
			title: 'Shortcut modal',
			onsubmit,
			children
		});

		const dialog = screen.getByRole('dialog');
		await fireEvent.keyDown(dialog, { key: 'Enter', metaKey: true });
		await fireEvent.keyDown(dialog, { key: 'Enter', ctrlKey: true });
		expect(onsubmit).toHaveBeenCalledTimes(2);

		await view.rerender({
			open: true,
			onOpenChange: vi.fn(),
			title: 'Shortcut modal',
			busy: true,
			onsubmit,
			children
		});

		await fireEvent.keyDown(dialog, { key: 'Enter', metaKey: true });
		expect(onsubmit).toHaveBeenCalledTimes(2);
	});

	it('auto-focuses autoFocusSelector on desktop fine-pointer devices', async () => {
		const originalMatchMedia = window.matchMedia;
		window.matchMedia = vi.fn().mockImplementation((query: string) => ({
			matches: query.includes('pointer: fine'),
			media: query,
			onchange: null,
			addListener: vi.fn(),
			removeListener: vi.fn(),
			addEventListener: vi.fn(),
			removeEventListener: vi.fn(),
			dispatchEvent: vi.fn()
		}));

		try {
			const children = createRawSnippet(() => ({
				render: () =>
					'<div><input id="first-field" type="text" /><input id="target-field" type="text" /></div>'
			}));

			render(Modal, {
				open: true,
				onOpenChange: vi.fn(),
				title: 'Autofocus modal',
				autoFocusSelector: '#target-field',
				children
			});

			await waitFor(() => {
				expect(document.activeElement?.id).toBe('target-field');
			});
		} finally {
			window.matchMedia = originalMatchMedia;
		}
	});
});
