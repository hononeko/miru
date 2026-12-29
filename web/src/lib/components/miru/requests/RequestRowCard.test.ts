import { cleanup, render } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { MediaRequestItemDto } from '$api/types';
import RequestRowCard from './RequestRowCard.svelte';

function makeUnaddedSeerrItem(overrides: Partial<MediaRequestItemDto> = {}): MediaRequestItemDto {
	return {
		id: 'seerr-req-4',
		sourceType: 'seerr',
		sourceInstanceId: 'int-seerr',
		sourceDisplayName: 'Seerr',
		serverId: null,
		externalRequestId: '4',
		requestStatus: 'approved',
		queueView: 'in_progress',
		mediaStatus: 'processing',
		is4k: false,
		mediaType: 'movie',
		title: 'The Odyssey',
		year: 2026,
		seasons: [],
		seasonProgress: [],
		tmdbId: 1170608,
		tvdbId: null,
		mediaEntityId: null,
		liveServerId: null,
		liveRatingKey: null,
		thumbUrl: '/api/v1/admin/requests/seerr-req-4/poster?v=abc123def456',
		mediaAvailable: false,
		requesterDisplayName: 'Alice',
		miruUserId: null,
		miruAccountId: null,
		requesterMatched: false,
		sourceOrigin: 'direct',
		outcomeReason: null,
		targets: [],
		download: null,
		externalUrl: 'https://seerr.example.com/movie/1170608',
		mirroredSources: [],
		availableDecisions: ['cancel'],
		sourceAccessMode: 'FULL',
		supportsDeclineReason: false,
		supportsCancelReason: false,
		requestedAtMs: 1_700_000_000_000,
		approvedAtMs: null,
		availableAtMs: null,
		updatedAtMs: 1_700_000_100_000,
		syncedAtMs: 1_700_000_200_000,
		...overrides
	};
}

describe('RequestRowCard posters', () => {
	afterEach(() => {
		cleanup();
	});

	it('renders CSP-safe proxied request poster even when liveServerId is null', () => {
		const { container } = render(RequestRowCard, {
			props: {
				item: makeUnaddedSeerrItem(),
				onSelect: vi.fn(),
				onDecision: vi.fn()
			}
		});

		const img = container.querySelector('img');
		expect(img).not.toBeNull();
		expect(img?.getAttribute('src')).toBe('/api/v1/admin/requests/seerr-req-4/poster?v=abc123def456&w=160');
	});

	it('falls back to media icon placeholder when thumbUrl is absent', () => {
		const { container } = render(RequestRowCard, {
			props: {
				item: makeUnaddedSeerrItem({ thumbUrl: null }),
				onSelect: vi.fn(),
				onDecision: vi.fn()
			}
		});

		expect(container.querySelector('img')).toBeNull();
	});
});
