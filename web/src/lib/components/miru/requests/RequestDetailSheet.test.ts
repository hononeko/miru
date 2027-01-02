import { cleanup, render, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { MediaRequestItemDto } from '$api/types';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import RequestDetailSheet from './RequestDetailSheet.svelte';

vi.mock('$api/client', () => ({
	api: {
		GET: vi.fn(() => new Promise(() => {}))
	},
	unwrap: vi.fn()
}));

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

describe('RequestDetailSheet posters', () => {
	afterEach(() => {
		cleanup();
		capabilitiesStore.reset();
		vi.mocked(api.GET).mockClear();
	});

	it('renders CSP-safe proxied request poster even when liveServerId is null', async () => {
		render(RequestDetailSheet, {
			props: {
				requestId: 'seerr-req-4',
				fallbackItem: makeUnaddedSeerrItem(),
				onClose: vi.fn(),
				onDecision: vi.fn()
			}
		});

		await waitFor(() => {
			const img = document.querySelector('[data-testid="request-detail-sheet-body"] img');
			expect(img).not.toBeNull();
			expect(img?.getAttribute('src')).toBe('/api/v1/admin/requests/seerr-req-4/poster?v=abc123def456&w=160');
		});
	});

	it('does not fetch detail endpoint when capabilities loaded with mediaRequests disabled', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, mediaRequests: false };
		capabilitiesStore.loaded = true;

		render(RequestDetailSheet, {
			props: {
				requestId: 'seerr-req-4',
				onClose: vi.fn(),
				onDecision: vi.fn()
			}
		});

		await Promise.resolve();
		expect(api.GET).not.toHaveBeenCalled();
		expect(document.querySelector('[data-testid="request-detail-sheet-body"]')).toBeNull();
	});
});
