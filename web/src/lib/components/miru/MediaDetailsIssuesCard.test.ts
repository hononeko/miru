import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { MediaReportedIssuesDto } from '$api/types';
import { authStore } from '$stores/auth.svelte';
import MediaDetailsIssuesCard from './MediaDetailsIssuesCard.svelte';

const sampleIssues: MediaReportedIssuesDto = {
	openCount: 2,
	items: [
		{
			id: 'iss-101',
			category: 'subtitles',
			sourceType: 'silo',
			sourceDisplayName: 'Home Silo',
			reporterDisplayName: 'Bob',
			reportedAtMs: 1_700_000_000_000,
			summaryText: 'English subtitles drift out of sync halfway through.'
		}
	]
};

describe('MediaDetailsIssuesCard', () => {
	afterEach(() => {
		cleanup();
		authStore.principal = null;
	});

	it('renders open issues summary with direct /issues?issue=... link and invokes close callback for ADMIN', async () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};
		const onNavigateToIssue = vi.fn();

		render(MediaDetailsIssuesCard, {
			props: {
				reportedIssues: sampleIssues,
				onNavigateToIssue
			}
		});

		const card = screen.getByTestId('media-details-issues-card');
		expect(card.textContent).toContain('2 open reported issues');
		expect(card.textContent).toContain('Subtitles');
		expect(card.textContent).toContain('Home Silo');
		expect(card.textContent).toContain('English subtitles drift out of sync halfway through.');
		expect(card.textContent).toContain('Bob');

		const viewAllLink = screen.getByRole('link', { name: /View all/i });
		expect(viewAllLink.getAttribute('href')).toBe('/issues');

		const issueLink = screen.getByRole('link', { name: /View issue/i });
		expect(issueLink.getAttribute('href')).toBe('/issues?issue=iss-101');

		await fireEvent.click(issueLink);
		expect(onNavigateToIssue).toHaveBeenCalledTimes(1);
	});

	it('never renders for non-admin USER accounts', () => {
		authStore.principal = {
			accountId: 'acc-user',
			username: 'bob',
			email: 'bob@miru.local',
			role: 'USER',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(MediaDetailsIssuesCard, {
			props: {
				reportedIssues: sampleIssues,
				onNavigateToIssue: vi.fn()
			}
		});

		expect(screen.queryByTestId('media-details-issues-card')).toBeNull();
	});

	it('hides cleanly when openCount is zero', () => {
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: 'admin@miru.local',
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			avatarUrl: null
		};

		render(MediaDetailsIssuesCard, {
			props: {
				reportedIssues: { openCount: 0, items: [] },
				onNavigateToIssue: vi.fn()
			}
		});

		expect(screen.queryByTestId('media-details-issues-card')).toBeNull();
	});
});
