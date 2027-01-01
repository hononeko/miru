import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { ReportedIssueItemDto } from '$api/types';
import IssueRowCard from './IssueRowCard.svelte';

function makeIssue(overrides: Partial<ReportedIssueItemDto> = {}): ReportedIssueItemDto {
	return {
		id: 'issue-row-1',
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		sourceDisplayName: 'Home Silo',
		serverId: 'srv-silo-1',
		externalIssueId: 'ext-1',
		revision: 'etag-1',
		status: 'open',
		category: 'audio',
		mediaType: 'movie',
		title: 'Dune',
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

describe('IssueRowCard', () => {
	afterEach(() => {
		cleanup();
	});

	it('triggers 1-click Resolve without opening the detail sheet', async () => {
		const onSelect = vi.fn();
		const onDecision = vi.fn().mockResolvedValue({ ok: true });
		render(IssueRowCard, {
			props: {
				item: makeIssue(),
				onSelect,
				onDecision
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Resolve Dune' }));
		expect(onDecision).toHaveBeenCalledWith(expect.objectContaining({ id: 'issue-row-1' }), 'resolve', undefined);
		expect(onSelect).not.toHaveBeenCalled();
	});

	it('submits Dismiss popover note without opening the detail sheet', async () => {
		const onSelect = vi.fn();
		const onDecision = vi.fn().mockResolvedValue({ ok: true });
		render(IssueRowCard, {
			props: {
				item: makeIssue(),
				onSelect,
				onDecision
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss Dune' }));
		const noteInput = await screen.findByPlaceholderText(/Explain why this report was dismissed/i);
		await fireEvent.input(noteInput, { target: { value: 'Duplicate' } });
		await fireEvent.click(screen.getByRole('button', { name: /Confirm dismiss/i }));

		expect(onDecision).toHaveBeenCalledWith(expect.objectContaining({ id: 'issue-row-1' }), 'dismiss', 'Duplicate');
		expect(onSelect).not.toHaveBeenCalled();
	});

	it('opens detail sheet when clicking Details', async () => {
		const onSelect = vi.fn();
		render(IssueRowCard, {
			props: {
				item: makeIssue(),
				onSelect
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: /Details/i }));
		expect(onSelect).toHaveBeenCalledWith(expect.objectContaining({ id: 'issue-row-1' }));
	});
});
