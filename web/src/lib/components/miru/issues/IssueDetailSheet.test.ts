import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ReportedIssueDetailResponse, ReportedIssueItemDto } from '$api/types';

const apiMocks = vi.hoisted(() => ({
	GET: vi.fn(),
	POST: vi.fn()
}));

vi.mock('$api/client', async () => {
	const actual = await vi.importActual<typeof import('$api/client')>('$api/client');
	return {
		...actual,
		api: {
			GET: apiMocks.GET,
			POST: apiMocks.POST
		}
	};
});

import IssueDetailSheet from './IssueDetailSheet.svelte';

function makeIssue(overrides: Partial<ReportedIssueItemDto> = {}): ReportedIssueItemDto {
	return {
		id: 'issue-sheet-1',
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
		trackerManaged: true,
		supportsInternalNotes: true,
		reportedAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_000_000,
		syncedAtMs: 1_700_000_000_000,
		...overrides
	};
}

function makeDetail(overrides: Partial<ReportedIssueDetailResponse> = {}): ReportedIssueDetailResponse {
	return {
		item: makeIssue(),
		reports: [],
		activity: [
			{
				id: 'act-status-1',
				kind: 'status_change',
				audience: 'reporter',
				authorRole: 'admin',
				authorName: 'Admin',
				body: '',
				statusFrom: 'open',
				statusTo: 'resolved',
				createdAtMs: 1_700_000_010_000
			}
		],
		files: [],
		folderPaths: [],
		externalLinks: [],
		recentPlays: [],
		...overrides
	};
}

describe('IssueDetailSheet', () => {
	beforeEach(() => {
		apiMocks.GET.mockReset();
		apiMocks.POST.mockReset();
	});

	afterEach(() => {
		cleanup();
	});

	it('defaults reply composer to Internal note when supportsInternalNotes is true and allows switching to Reporter reply', async () => {
		const initialDetail = makeDetail();
		const updatedAfterInternal = makeDetail({
			activity: [
				...initialDetail.activity,
				{
					id: 'act-note-1',
					kind: 'comment',
					audience: 'internal',
					authorRole: 'admin',
					authorName: 'Admin',
					body: 'Checking Sonarr',
					createdAtMs: 1_700_000_020_000
				}
			]
		});
		apiMocks.GET.mockResolvedValue({ data: initialDetail, error: undefined });
		apiMocks.POST.mockResolvedValue({ data: updatedAfterInternal, error: undefined });

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				fallbackItem: initialDetail.item,
				onClose: vi.fn()
			}
		});

		// Formatted timeline status transition labels (not raw lowercase tokens)
		expect(await screen.findByText('Open → Resolved')).toBeTruthy();

		// Defaults to Internal note mode
		expect(screen.getByRole('button', { name: /Save internal note/i })).toBeTruthy();
		const textarea = screen.getByPlaceholderText(/Write an admin-only note/i);
		await fireEvent.input(textarea, { target: { value: 'Checking Sonarr' } });
		await fireEvent.click(screen.getByRole('button', { name: /Save internal note/i }));

		await waitFor(() => {
			expect(apiMocks.POST).toHaveBeenCalledWith(
				'/api/v1/admin/issues/{id}/replies',
				expect.objectContaining({
					body: expect.objectContaining({
						message: 'Checking Sonarr',
						reporterVisible: false
					})
				})
			);
		});

		// Switch to Reporter reply mode via SegmentedControl
		await fireEvent.click(screen.getByRole('radio', { name: /Reporter reply/i }));
		expect(screen.getByRole('button', { name: /Send reply/i })).toBeTruthy();
	});

	it('surfaces non-409 Reopen failures in an inline alert banner instead of failing silently', async () => {
		const resolvedDetail = makeDetail({
			item: makeIssue({ status: 'resolved', allowedDecisions: ['reopen', 'reply'] })
		});
		apiMocks.GET.mockResolvedValue({ data: resolvedDetail, error: undefined });
		apiMocks.POST.mockResolvedValue({
			data: undefined,
			error: { status: 503, detail: 'Silo server temporarily unreachable' },
			response: new Response(null, { status: 503 })
		});

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				fallbackItem: resolvedDetail.item,
				onClose: vi.fn()
			}
		});

		const reopenBtn = await screen.findByRole('button', { name: 'Reopen' });
		await fireEvent.click(reopenBtn);

		const alert = await screen.findByTestId('issue-status-error-banner');
		expect(alert.textContent).toContain('Silo server temporarily unreachable');
	});
});
