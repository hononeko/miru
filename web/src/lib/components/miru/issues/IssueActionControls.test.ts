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

	it('submits Resolve in 1 click when quickResolve is enabled', async () => {
		const onDecision = vi.fn().mockResolvedValue({ ok: true });
		render(IssueActionControls, {
			props: {
				item: makeIssue(),
				compact: true,
				quickResolve: true,
				onDecision
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve' }));
		expect(onDecision).toHaveBeenCalledWith('resolve');
		expect(screen.queryByPlaceholderText(/Describe what was fixed/i)).toBeNull();
	});

	it('closes the Resolve popover immediately on 409 conflict so parent banner is visible', async () => {
		const onDecision = vi
			.fn()
			.mockResolvedValue({ ok: false, error: 'ETag mismatch', conflict: true });
		const onPopoverOpenChange = vi.fn();
		render(IssueActionControls, {
			props: {
				item: makeIssue(),
				onDecision,
				onPopoverOpenChange
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve' }));
		expect(await screen.findByPlaceholderText(/Describe what was fixed/i)).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: /Confirm resolve/i }));

		await waitFor(() => {
			expect(onPopoverOpenChange).toHaveBeenLastCalledWith(false);
		});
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

	it('renders read-only scoped-key notice when open issue has no allowed decisions', () => {
		render(IssueActionControls, {
			props: {
				item: makeIssue({ sourceAccessMode: 'READ_ONLY', allowedDecisions: [] }),
				onDecision: vi.fn()
			}
		});

		expect(screen.getByTestId('issue-readonly-notice').textContent).toContain(
			'unscoped admin API key'
		);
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
