import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ReportedIssueItemDto } from '$api/types';
import IssueActionControls from './IssueActionControls.svelte';

function makeIssue(overrides: Partial<ReportedIssueItemDto> = {}): ReportedIssueItemDto {
	return {
		id: 'issue-1',
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		sourceDisplayName: 'Home Silo',
		serverId: 'srv-silo-1',
		externalIssueId: 'ext-1',
		revision: 'etag-1',
		status: 'open',
		category: 'audio',
		mediaType: 'movie',
		title: 'Arrival',
		reporterDisplayName: 'Alice',
		reportCount: 1,
		mediaAvailable: true,
		reporterMatched: false,
		mirroredSources: [],
		sourceAccessMode: 'FULL',
		allowedDecisions: ['resolve', 'dismiss', 'reply'],
		trackerManaged: false,
		supportsInternalNotes: false,
		reportedAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_000_000,
		syncedAtMs: 1_700_000_000_000,
		...overrides
	};
}

describe('IssueActionControls', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders Resolve and Dismiss for open Silo issues and submits resolution note', async () => {
		const onDecision = vi.fn().mockResolvedValue({ ok: true });
		render(IssueActionControls, {
			props: {
				item: makeIssue(),
				onDecision
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve' }));
		const noteInput = await screen.findByPlaceholderText(/Describe what was fixed/i);
		await fireEvent.input(noteInput, { target: { value: 'Replaced audio track' } });
		await fireEvent.click(screen.getByRole('button', { name: /Confirm resolve/i }));

		await waitFor(() => {
			expect(onDecision).toHaveBeenCalledWith('resolve', 'Replaced audio track');
		});
	});

	it('submits Resolve in 1 click when quickResolve is enabled and includes item-specific sr-only label in compact mode', async () => {
		const onDecision = vi.fn().mockResolvedValue({ ok: true });
		render(IssueActionControls, {
			props: {
				item: makeIssue(),
				compact: true,
				quickResolve: true,
				onDecision
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve Arrival' }));
		expect(onDecision).toHaveBeenCalledWith('resolve');
		expect(screen.queryByPlaceholderText(/Describe what was fixed/i)).toBeNull();
		expect(screen.getByRole('button', { name: 'Dismiss Arrival' })).toBeTruthy();
	});

	it('locks open popovers while a status action is in flight', async () => {
		const { rerender } = render(IssueActionControls, {
			props: {
				item: makeIssue(),
				busyAction: null,
				onDecision: vi.fn()
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve' }));
		expect(await screen.findByPlaceholderText(/Describe what was fixed/i)).toBeTruthy();

		await rerender({
			item: makeIssue(),
			busyAction: 'resolve',
			onDecision: vi.fn()
		});

		// Cancel is disabled and pressing Escape keeps the popover open while busy
		const cancelBtn = screen.getByRole('button', { name: 'Cancel' });
		expect(cancelBtn).toHaveProperty('disabled', true);
		await fireEvent.keyDown(document.body, { key: 'Escape' });
		expect(screen.getByPlaceholderText(/Describe what was fixed/i)).toBeTruthy();
	});

	it('disables status actions when disabled prop is true', () => {
		render(IssueActionControls, {
			props: {
				item: makeIssue(),
				disabled: true,
				onDecision: vi.fn()
			}
		});

		expect(screen.getByRole('button', { name: 'Resolve' })).toHaveProperty('disabled', true);
		expect(screen.getByRole('button', { name: 'Dismiss' })).toHaveProperty('disabled', true);
	});

	it('keeps the Resolve popover open with inline error on failure', async () => {
		const onDecision = vi
			.fn()
			.mockResolvedValue({ ok: false, error: 'Unable to resolve right now' });
		render(IssueActionControls, {
			props: {
				item: makeIssue(),
				onDecision
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve' }));
		expect(await screen.findByPlaceholderText(/Describe what was fixed/i)).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: /Confirm resolve/i }));

		expect(await screen.findByRole('alert')).toHaveProperty(
			'textContent',
			'Unable to resolve right now'
		);
	});

	it('renders Reopen for resolved issues', async () => {
		const onDecision = vi.fn().mockResolvedValue({ ok: true });
		render(IssueActionControls, {
			props: {
				item: makeIssue({ status: 'resolved', allowedDecisions: ['reopen', 'reply'] }),
				onDecision
			}
		});

		expect(screen.queryByRole('button', { name: 'Resolve' })).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: 'Reopen' }));
		expect(onDecision).toHaveBeenCalledWith('reopen');
	});

	it('renders nothing when an issue has no allowed decisions (non-tracker read-only)', () => {
		const { container } = render(IssueActionControls, {
			props: {
				item: makeIssue({ trackerManaged: false, allowedDecisions: [] }),
				onDecision: vi.fn()
			}
		});

		expect(container.querySelector('[data-testid="issue-action-controls"]')).toBeNull();
	});

	it('renders unavailable notice explaining disabled actions in non-compact mode', () => {
		render(IssueActionControls, {
			props: {
				item: makeIssue({ sourceAccessMode: 'UNAVAILABLE' }),
				onDecision: vi.fn()
			}
		});

		expect(screen.getByTestId('issue-unavailable-notice').textContent).toContain(
			"couldn't be reached"
		);
		expect(screen.getByRole('button', { name: 'Resolve' })).toHaveProperty('disabled', true);
	});
});
