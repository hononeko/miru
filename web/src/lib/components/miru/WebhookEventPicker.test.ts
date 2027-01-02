import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import type { WebhookEventType } from '$api/types';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import WebhookEventPicker from './WebhookEventPicker.svelte';

describe('WebhookEventPicker feature gating', () => {
	afterEach(() => {
		cleanup();
		capabilitiesStore.reset();
	});

	it('hides Media Requests and Media Issues groups when those feature flags are disabled', () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: false,
			reportedIssues: false
		};
		capabilitiesStore.loaded = true;

		render(WebhookEventPicker, {
			props: {
				selectedEvents: [],
				transcode4kOnly: false,
				transcodeSwOnly: false,
				concurrentThreshold: '3',
				bufferingThreshold: '3',
				bufferingWindowSeconds: '120',
				bandwidthThresholdMbps: '50',
				bandwidthWanOnly: true
			}
		});

		expect(screen.queryByText('Media Requests')).toBeNull();
		expect(screen.queryByText('Media Issues')).toBeNull();
		expect(screen.queryByText('media_request.created')).toBeNull();
		expect(screen.queryByText('media.issue_reported')).toBeNull();
		expect(screen.getByText('playback.started')).toBeTruthy();
	});

	it('preserves already-selected legacy events for disabled features so admins can uncheck them', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: false,
			reportedIssues: false
		};
		capabilitiesStore.loaded = true;
		const selected: WebhookEventType[] = ['media_request.created'];

		render(WebhookEventPicker, {
			props: {
				selectedEvents: selected,
				transcode4kOnly: false,
				transcodeSwOnly: false,
				concurrentThreshold: '3',
				bufferingThreshold: '3',
				bufferingWindowSeconds: '120',
				bandwidthThresholdMbps: '50',
				bandwidthWanOnly: true
			}
		});

		expect(screen.getByText('media_request.created')).toBeTruthy();
		expect(screen.queryByText('media_request.failed')).toBeNull();
		expect(screen.queryByText('media.issue_reported')).toBeNull();

		// Unchecking the legacy event keeps its row mounted before save so focus isn't destroyed
		await fireEvent.click(screen.getByText('media_request.created'));
		expect(screen.getByText('media_request.created')).toBeTruthy();
	});

	it('prunes disabled Create-mode selections when capabilities resolve after mount', async () => {
		capabilitiesStore.reset();
		const selected: WebhookEventType[] = ['media_request.created', 'playback.started'];

		render(WebhookEventPicker, {
			props: {
				selectedEvents: selected,
				legacyPreservedEvents: [],
				transcode4kOnly: false,
				transcodeSwOnly: false,
				concurrentThreshold: '3',
				bufferingThreshold: '3',
				bufferingWindowSeconds: '120',
				bandwidthThresholdMbps: '50',
				bandwidthWanOnly: true
			}
		});

		expect(screen.getByText('media_request.created')).toBeTruthy();
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: false,
			reportedIssues: false
		};
		capabilitiesStore.loaded = true;

		await waitFor(() => {
			expect(screen.queryByText('media_request.created')).toBeNull();
			expect(screen.queryByText('Media Requests')).toBeNull();
		});
		expect(screen.getByText('playback.started')).toBeTruthy();
	});
});
