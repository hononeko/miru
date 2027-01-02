import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ReportedIssueDetailResponse, ReportedIssueItemDto } from '$api/types';
import { capabilitiesStore } from '$stores/capabilities.svelte';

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
		capabilitiesStore.reset();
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

	it('renders neutral Dismissal note and Dismissed timestamp label for dismissed issues', async () => {
		const dismissedDetail = makeDetail({
			item: makeIssue({
				status: 'dismissed',
				resolutionNote: 'Not reproducible on latest build',
				resolvedAtMs: 1_700_000_050_000,
				allowedDecisions: ['reopen', 'reply']
			})
		});
		apiMocks.GET.mockResolvedValue({ data: dismissedDetail, error: undefined });

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				fallbackItem: dismissedDetail.item,
				onClose: vi.fn()
			}
		});

		const noteSection = await screen.findByTestId('issue-resolution-note');
		expect(noteSection.textContent).toContain('Dismissal note');
		expect(noteSection.textContent).toContain('Not reproducible on latest build');
		expect(noteSection.className).not.toContain('bg-success-soft');
		expect(screen.getByText('Dismissed', { selector: 'dt' })).toBeTruthy();
	});

	it('disables reply composer when sourceAccessMode is UNAVAILABLE', async () => {
		const unavailableDetail = makeDetail({
			item: makeIssue({ sourceAccessMode: 'UNAVAILABLE' })
		});
		apiMocks.GET.mockResolvedValue({ data: unavailableDetail, error: undefined });

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				fallbackItem: unavailableDetail.item,
				onClose: vi.fn()
			}
		});

		const textarea = await screen.findByPlaceholderText(/Write an admin-only note/i);
		expect(textarea).toHaveProperty('disabled', true);
		expect(screen.getByText(/replies are paused until the next sync/i)).toBeTruthy();
	});

	it('guards closing with an unsaved reply, returns to editing on second Escape, and closes on Discard', async () => {
		const initialDetail = makeDetail();
		apiMocks.GET.mockResolvedValue({ data: initialDetail, error: undefined });
		const onClose = vi.fn();

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				fallbackItem: initialDetail.item,
				onClose
			}
		});

		const textarea = await screen.findByPlaceholderText(/Write an admin-only note/i);
		await fireEvent.input(textarea, { target: { value: 'Draft note' } });

		// First close attempt reveals discard banner instead of closing
		await fireEvent.keyDown(document.body, { key: 'Escape' });
		expect(await screen.findByTestId('issue-discard-reply-banner')).toBeTruthy();
		expect(onClose).not.toHaveBeenCalled();

		// Second Escape dismisses the prompt and returns to editing
		await fireEvent.keyDown(document.body, { key: 'Escape' });
		await waitFor(() => {
			expect(screen.queryByTestId('issue-discard-reply-banner')).toBeNull();
		});
		expect(onClose).not.toHaveBeenCalled();

		// Re-trigger discard prompt and confirm Discard
		await fireEvent.keyDown(document.body, { key: 'Escape' });
		await screen.findByTestId('issue-discard-reply-banner');
		await fireEvent.click(screen.getByRole('button', { name: 'Discard' }));
		expect(onClose).toHaveBeenCalledTimes(1);
	});

	it('keeps the detail sheet open after resolving an issue', async () => {
		const initialDetail = makeDetail();
		const resolvedDetail = makeDetail({
			item: makeIssue({
				status: 'resolved',
				resolutionNote: 'Fixed mux',
				allowedDecisions: ['reopen', 'reply']
			})
		});
		apiMocks.GET.mockResolvedValue({ data: initialDetail, error: undefined });
		apiMocks.POST.mockResolvedValue({ data: resolvedDetail, error: undefined });
		const onClose = vi.fn();
		const onIssueUpdated = vi.fn();

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				fallbackItem: initialDetail.item,
				onClose,
				onIssueUpdated
			}
		});

		await fireEvent.click(await screen.findByRole('button', { name: 'Resolve' }));
		const noteInput = await screen.findByPlaceholderText(/Describe what was fixed/i);
		await fireEvent.input(noteInput, { target: { value: 'Fixed mux' } });
		await fireEvent.click(screen.getByRole('button', { name: /Confirm resolve/i }));

		await waitFor(() => {
			expect(onIssueUpdated).toHaveBeenCalledWith(resolvedDetail);
		});
		expect(onClose).not.toHaveBeenCalled();
		expect(await screen.findByRole('button', { name: 'Reopen' })).toBeTruthy();
	});

	it('does not fetch issue detail when capabilities loaded with reportedIssues disabled', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, reportedIssues: false };
		capabilitiesStore.loaded = true;

		render(IssueDetailSheet, {
			props: {
				issueId: 'issue-sheet-1',
				onClose: vi.fn()
			}
		});

		await Promise.resolve();
		expect(apiMocks.GET).not.toHaveBeenCalled();
		expect(document.querySelector('[role="dialog"]')).toBeNull();
	});
});
