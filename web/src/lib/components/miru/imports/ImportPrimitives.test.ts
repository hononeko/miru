import { createRawSnippet } from 'svelte';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import AdminImportRouterPanel from '$components/miru/admin/AdminImportRouterPanel.svelte';
import ImportCliCommandTip from './ImportCliCommandTip.svelte';
import ImportFileDropzone from './ImportFileDropzone.svelte';
import ImportWarningsSection from './ImportWarningsSection.svelte';

describe('ImportFileDropzone', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('clears selected file, resets input value for re-selection, guards child dragleave flicker, and resets on window blur', async () => {
		const onFileChange = vi.fn();
		const sampleFile = new File(['hello'], 'backup.db');
		const emptyPrompt = createRawSnippet(() => ({
			render: () => '<span>Drop file here</span>'
		}));

		const { rerender } = render(ImportFileDropzone, {
			props: {
				ariaLabel: 'Test dropzone',
				accept: '.db',
				buttonLabel: 'Choose .db File',
				file: null,
				invalid: false,
				onFileChange,
				emptyPrompt
			}
		});

		const dropzone = screen.getByRole('region', { name: 'Test dropzone' });
		const label = screen.getByText('Choose .db File').closest('label')!;
		expect(label.className).toContain('min-h-11');

		// Dragging over activates accent styling; leaving onto a child keeps it active; window blur resets it
		await fireEvent.dragOver(dropzone);
		expect(dropzone.className).toContain('border-accent');
		const childLeave = new Event('dragleave', { bubbles: true, cancelable: true });
		Object.defineProperty(childLeave, 'relatedTarget', { value: label });
		await fireEvent(dropzone, childLeave);
		expect(dropzone.className).toContain('border-accent');
		await fireEvent.blur(window);
		expect(dropzone.className).not.toContain('border-accent');

		// Selecting a file notifies parent and clears input.value so same-name re-selection works
		const input = dropzone.querySelector('input[type="file"]') as HTMLInputElement;
		await fireEvent.change(input, { target: { files: [sampleFile] } });
		expect(onFileChange).toHaveBeenCalledWith(sampleFile);
		expect(input.value).toBe('');

		// Invalid file highlights border-danger and exposes a 44px mobile Clear selected file control
		await rerender({
			ariaLabel: 'Test dropzone',
			accept: '.db',
			buttonLabel: 'Choose .db File',
			file: sampleFile,
			invalid: true,
			onFileChange,
			emptyPrompt
		});
		expect(dropzone.className).toContain('border-danger');
		const clearBtn = screen.getByRole('button', { name: 'Clear selected file' });
		expect(clearBtn.className).toContain('h-11');
		expect(clearBtn.className).toContain('w-11');

		await fireEvent.click(clearBtn);
		expect(onFileChange).toHaveBeenLastCalledWith(null);
	});
});

describe('ImportCliCommandTip', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('renders a keyboard-scrollable region and surfaces visible clipboard errors on copy failure', async () => {
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: vi.fn().mockRejectedValue(new Error('Clipboard unavailable')) },
			configurable: true
		});

		const description = createRawSnippet(() => ({
			render: () => '<span>Run on host:</span>'
		}));

		render(ImportCliCommandTip, {
			props: {
				command: 'miru import tautulli --file /tmp/tautulli.db',
				copyLabel: 'Copy CLI command',
				description
			}
		});

		const preRegion = screen.getByRole('region', { name: 'Copy CLI command' });
		expect(preRegion.getAttribute('tabindex')).toBe('0');

		const copyBtn = screen.getByRole('button', { name: 'Copy CLI command' });
		expect(copyBtn.className).toContain('min-h-11');

		await fireEvent.click(copyBtn);
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Could not copy command automatically');
		});
	});
});

describe('ImportWarningsSection', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders semantic list items with bounded scroll height and break-words wrapping', async () => {
		render(ImportWarningsSection, {
			props: {
				id: 'test-warnings',
				warnings: ['VeryLongPathWithoutSpaces/'.repeat(6)]
			}
		});

		const toggle = screen.getByRole('button', { name: /Warnings/i });
		expect(document.getElementById(toggle.getAttribute('aria-controls')!)).not.toBeNull();
		await fireEvent.click(toggle);

		const list = screen.getByRole('list');
		expect(list.className).toContain('max-h-64');
		expect(list.className).toContain('list-disc');
		const item = list.querySelector('li')!;
		expect(item.textContent).not.toMatch(/^•/);
		expect(item.className).toContain('break-words');
	});
});

describe('AdminImportRouterPanel ARIA resilience', () => {
	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('mounts every tabpanel aria-controls target up front even before sub-tabs are visited', () => {
		render(AdminImportRouterPanel, {
			props: {
				active: true,
				animateTabPanel: false,
				servers: [],
				importDefaultResolved: true,
				importSource: 'tautulli',
				importSourceExplicit: true,
				importServerRef: null,
				onActivityChange: vi.fn(),
				onNavigateToBackups: vi.fn(),
				onImportCompleted: vi.fn().mockResolvedValue(undefined)
			}
		});

		const tabs = screen.getAllByRole('tab');
		expect(tabs).toHaveLength(7);
		for (const tab of tabs) {
			const controlsId = tab.getAttribute('aria-controls');
			expect(controlsId).toBeTruthy();
			const panel = document.getElementById(controlsId!);
			expect(panel).not.toBeNull();
			expect(panel?.getAttribute('role')).toBe('tabpanel');
		}
	});
});
