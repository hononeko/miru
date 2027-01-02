import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type {
	AutoConfigureSeerrInboundWebhookResponse,
	InboundWebhookEndpointDto,
	RemoveSeerrInboundWebhookResponse,
	SeerrInboundWebhookStatusResponse,
	TestSeerrInboundWebhookResponse
} from '$api/types';
import { formatInboundSourceLabel } from '$components/miru/inboundWebhookCatalog';
import { clearRouteCache } from '$lib/routeCache';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import SeerrInboundWebhookSection from './SeerrInboundWebhookSection.svelte';

function makeEndpoint(
	overrides: Partial<InboundWebhookEndpointDto> = {}
): InboundWebhookEndpointDto {
	return {
		id: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
		name: 'Seerr (Auto)',
		classifierKey: 'seerr',
		sourceType: 'seerr',
		sourceInstanceId: 'seerr-1',
		allowedTopics: ['media_requests', 'reported_issues'],
		authMode: 'bearer_token',
		hmacScheme: 'miru_v1',
		authHeaderName: null,
		secretPrefix: 'miru_wh_1234',
		hasSecret: true,
		externalWebhookId: 'seerr:webhook',
		receiverBaseUrl: 'http://miru:8080',
		enabled: true,
		receiverPath: '/api/v1/webhooks/inbound/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
		lastReceivedAtMs: 1_750_000_500_000,
		lastEventLabel: 'test_notification',
		createdAtMs: 1_750_000_100_000,
		updatedAtMs: 1_750_000_100_000,
		...overrides
	};
}

function makeStatus(
	overrides: Partial<SeerrInboundWebhookStatusResponse> = {}
): SeerrInboundWebhookStatusResponse {
	return {
		configured: true,
		seerrInstanceId: 'seerr-1',
		requestsEnabled: true,
		issuesEnabled: true,
		endpoint: undefined,
		managedRemotely: false,
		remoteEnabled: false,
		remoteConfigured: false,
		remoteMatchesMiru: false,
		remoteUrlHost: null,
		remoteProbeError: null,
		topicsOutOfSync: false,
		...overrides
	};
}

function okResponse<T>(data: T) {
	return {
		data,
		error: undefined,
		response: new Response(JSON.stringify(data), {
			status: 200,
			headers: { 'content-type': 'application/json' }
		})
	};
}

describe('SeerrInboundWebhookSection', () => {
	beforeEach(() => {
		clearRouteCache();
		vi.restoreAllMocks();
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true,
			reportedIssues: true
		};
		capabilitiesStore.loaded = true;
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
		capabilitiesStore.reset();
	});

	it('allows HTTP base URLs, validates input, auto-configures, restores focus, and renders semantic h3 & mobile URL parts', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(okResponse(makeStatus()) as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
			okResponse<AutoConfigureSeerrInboundWebhookResponse>({
				endpoint: makeEndpoint({ receiverBaseUrl: 'http://miru.media:8080' }),
				testResult: { ok: true, message: 'Test notification delivered from Seerr' },
				testError: null
			}) as never
		);

		render(SeerrInboundWebhookSection, {
			props: { externalUrl: 'https://requests.example.com' }
		});

		expect(screen.getByRole('heading', { level: 3, name: 'Instant Sync Webhook' })).toBeTruthy();

		const urlInput = (await screen.findByLabelText(/Miru Webhook Base URL/i)) as HTMLInputElement;
		expect(urlInput.value).toMatch(/^http:\/\//);
		expect(urlInput.required).toBe(true);
		expect(urlInput.maxLength).toBe(512);

		// Rejects non-HTTP(S) schemes client-side
		await fireEvent.input(urlInput, { target: { value: 'ftp://miru.local' } });
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Seerr/i }));
		expect((await screen.findByRole('alert')).textContent).toMatch(/http:\/\/ or https:\/\//i);
		expect(postSpy).not.toHaveBeenCalled();

		// Accepts internal HTTP URL and displays configured state
		await fireEvent.input(urlInput, { target: { value: 'http://miru.media:8080' } });
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Seerr/i }));

		await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure',
			{
				body: {
					miruBaseUrl: 'http://miru.media:8080',
					overwriteExisting: false,
					sendTest: true
				}
			}
		);
		expect((await screen.findByTestId('seerr-webhook-test-result')).textContent).toContain(
			'Test notification delivered from Seerr'
		);
		expect(screen.getByTestId('seerr-webhook-receiver-url').textContent).toContain(
			'http://miru.media:8080/api/v1/webhooks/inbound/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
		);
		expect(screen.getByText('Enabled')).toBeTruthy();
		expect(screen.getByText('Auto-configured')).toBeTruthy();
		expect(screen.getByText('Bearer')).toBeTruthy();
		// Focus restored to Edit button after save
		expect(document.activeElement).toBe(
			screen.getByRole('button', { name: 'Edit Seerr inbound webhook' })
		);
	});

	it('requires explicit overwrite confirmation when Seerr already has an active non-Miru webhook and handles 409 focus cleanly', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					remoteEnabled: true,
					remoteConfigured: true,
					remoteMatchesMiru: false,
					remoteUrlHost: 'discord.com'
				})
			) as never
		);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
			okResponse<AutoConfigureSeerrInboundWebhookResponse>({
				endpoint: makeEndpoint({ receiverBaseUrl: 'https://miru.example.com' }),
				testResult: { ok: true, message: 'Delivered' },
				testError: null
			}) as never
		);

		render(SeerrInboundWebhookSection);

		const warning = await screen.findByTestId('seerr-webhook-overwrite-warning');
		expect(warning.textContent).toContain('discord.com');

		const urlInput = screen.getByLabelText(/Miru Webhook Base URL/i) as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'https://miru.example.com' } });

		// Submitting without checking the overwrite box blocks client-side & focuses checkbox
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Seerr/i }));
		expect((await screen.findByRole('alert')).textContent).toMatch(/use scheduled syncs/i);
		const checkbox = screen.getByRole('checkbox', { name: /Overwrite Seerr’s existing webhook/i });
		expect(document.activeElement).toBe(checkbox);
		expect(postSpy).not.toHaveBeenCalled();

		// Checking the box submits overwriteExisting: true
		await fireEvent.click(checkbox);
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Seerr/i }));

		await waitFor(() =>
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/admin/integrations/seerr/inbound-webhook/auto-configure',
				{
					body: {
						miruBaseUrl: 'https://miru.example.com',
						overwriteExisting: true,
						sendTest: true
					}
				}
			)
		);
	});

	it('does not show bogus overwrite warning on duplicate-endpoint 409, and routes overwrite 409 without duplicate banners', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(okResponse(makeStatus()) as never);
		const postSpy = vi
			.spyOn(api, 'POST')
			.mockRejectedValueOnce(
				new MiruApiError(409, {
					title: 'Conflict',
					detail: 'An inbound webhook is already configured for Seerr.'
				})
			)
			.mockRejectedValueOnce(
				new MiruApiError(409, {
					title: 'Conflict',
					detail: 'Seerr already has an active webhook configured for hooks.slack.com.'
				})
			);

		render(SeerrInboundWebhookSection);
		await screen.findByTestId('seerr-webhook-autoconfig-form');

		// Duplicate-endpoint 409 -> shows actionError, NOT overwrite warning box
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Seerr/i }));
		expect((await screen.findByTestId('seerr-webhook-action-error')).textContent).toContain(
			'already configured for Seerr'
		);
		expect(screen.queryByTestId('seerr-webhook-overwrite-warning')).toBeNull();

		// Overwrite 409 -> routes into overwriteError without duplicate red actionError banner and focuses checkbox
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Seerr/i }));
		expect(await screen.findByTestId('seerr-webhook-overwrite-warning')).toBeTruthy();
		await waitFor(() => expect(screen.queryByTestId('seerr-webhook-action-error')).toBeNull());
		expect(document.activeElement).toBe(
			screen.getByRole('checkbox', { name: /Overwrite Seerr’s existing webhook/i })
		);
		expect(postSpy).toHaveBeenCalledTimes(2);
	});

	it('supports Send test (clearing stale probe error), 1-click Sync topics, Edit/Cancel focus, Rotate secret, and Remove focus', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					endpoint: makeEndpoint({ allowedTopics: ['media_requests'] }),
					managedRemotely: true,
					remoteEnabled: true,
					remoteConfigured: true,
					remoteMatchesMiru: true,
					remoteProbeError: 'Stale transient error',
					topicsOutOfSync: true
				})
			) as never
		);
		const postSpy = vi
			.spyOn(api, 'POST')
			.mockResolvedValueOnce(
				okResponse<TestSeerrInboundWebhookResponse>({
					endpoint: makeEndpoint({ lastEventLabel: 'test_notification' }),
					testResult: { ok: true, message: 'Test notification delivered from Seerr' }
				}) as never
			)
			.mockResolvedValueOnce(
				okResponse<InboundWebhookEndpointDto>(
					makeEndpoint({ secretPrefix: 'rotated_7777' })
				) as never
			);
		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockResolvedValueOnce(
				okResponse<AutoConfigureSeerrInboundWebhookResponse>({
					endpoint: makeEndpoint({ allowedTopics: ['media_requests', 'reported_issues'] }),
					testResult: undefined,
					testError: null
				}) as never
			)
			.mockResolvedValueOnce(
				okResponse<AutoConfigureSeerrInboundWebhookResponse>({
					endpoint: makeEndpoint({ receiverBaseUrl: 'https://miru-v2.example.com' }),
					testResult: { ok: true, message: 'Delivered' },
					testError: null
				}) as never
			);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue(
			okResponse<RemoveSeerrInboundWebhookResponse>({
				removed: true,
				remoteCleanupWarning: null
			}) as never
		);

		render(SeerrInboundWebhookSection);

		// Send test clears stale remoteProbeError
		expect(await screen.findByTestId('seerr-webhook-probe-error')).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Send test to Seerr webhook' }));
		expect((await screen.findByTestId('seerr-webhook-test-result')).textContent).toContain(
			'Test notification delivered from Seerr'
		);
		expect(screen.queryByTestId('seerr-webhook-probe-error')).toBeNull();

		// 1-click Sync topics calls PUT directly with existing receiverBaseUrl and sendTest: false
		await fireEvent.click(screen.getByRole('button', { name: 'Sync topics' }));
		await waitFor(() =>
			expect(putSpy).toHaveBeenNthCalledWith(1, '/api/v1/admin/integrations/seerr/inbound-webhook', {
				body: {
					miruBaseUrl: 'http://miru:8080',
					overwriteExisting: false,
					sendTest: false
				}
			})
		);
		expect(screen.queryByTestId('seerr-webhook-topics-drift')).toBeNull();

		// Rotate secret requires confirmation
		await fireEvent.click(screen.getByRole('button', { name: 'Rotate secret for Seerr webhook' }));
		expect(postSpy).toHaveBeenCalledTimes(1);
		await fireEvent.click(await screen.findByRole('button', { name: 'Rotate secret' }));
		await waitFor(() => expect(screen.getByText(/rotated_7777/)).toBeTruthy());
		expect(postSpy).toHaveBeenCalledTimes(2);

		// Edit -> Cancel restores focus to Edit button
		await fireEvent.click(screen.getByRole('button', { name: 'Edit Seerr inbound webhook' }));
		const editUrl = (await screen.findByLabelText(/Miru Webhook Base URL/i)) as HTMLInputElement;
		expect(editUrl.value).toBe('http://miru:8080');
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		expect(document.activeElement).toBe(
			screen.getByRole('button', { name: 'Edit Seerr inbound webhook' })
		);

		// Edit -> Save updates via PUT
		await fireEvent.click(screen.getByRole('button', { name: 'Edit Seerr inbound webhook' }));
		const editUrl2 = (await screen.findByLabelText(/Miru Webhook Base URL/i)) as HTMLInputElement;
		await fireEvent.input(editUrl2, { target: { value: 'https://miru-v2.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: /Save & update webhook/i }));
		await waitFor(() => expect(putSpy).toHaveBeenCalledTimes(2));
		expect(screen.getByTestId('seerr-webhook-receiver-url').textContent).toContain(
			'https://miru-v2.example.com/api/v1/webhooks/inbound/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee'
		);

		// Remove restores unconfigured form and focuses baseUrlInputEl
		await fireEvent.click(screen.getByRole('button', { name: 'Remove Seerr inbound webhook' }));
		await fireEvent.click(await screen.findByRole('button', { name: 'Remove webhook' }));
		await waitFor(() => expect(deleteSpy).toHaveBeenCalledTimes(1));
		expect(await screen.findByTestId('seerr-webhook-autoconfig-form')).toBeTruthy();
		expect(document.activeElement).toBe(screen.getByLabelText(/Miru Webhook Base URL/i));
	});

	it('gates actions when parent Seerr settings have unsaved changes and guards disabled/drifted endpoints', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					endpoint: makeEndpoint({ enabled: false }),
					managedRemotely: true,
					remoteEnabled: true,
					remoteConfigured: true,
					remoteMatchesMiru: true
				})
			) as never
		);

		render(SeerrInboundWebhookSection, {
			props: { hasUnsavedParentChanges: true }
		});

		expect(await screen.findByTestId('seerr-webhook-unsaved-parent-note')).toBeTruthy();
		expect(screen.getByTestId('seerr-webhook-disabled-note')).toBeTruthy();
		expect(
			(screen.getByRole('button', { name: 'Send test to Seerr webhook' }) as HTMLButtonElement)
				.disabled
		).toBe(true);
		expect(
			(screen.getByRole('button', { name: 'Edit Seerr inbound webhook' }) as HTMLButtonElement)
				.disabled
		).toBe(true);
	});

	it('hides remote actions on drift, resets Manual setup on popover reopen, and formats Seerr source without UUID', async () => {
		const onOpenInboundWebhooks = vi.fn();
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					endpoint: makeEndpoint(),
					managedRemotely: false,
					remoteEnabled: true,
					remoteConfigured: true,
					remoteMatchesMiru: false,
					remoteUrlHost: 'hooks.slack.com'
				})
			) as never
		);

		render(SeerrInboundWebhookSection, {
			props: {
				externalUrl: 'https://requests.example.com',
				syncPaused: true,
				onOpenInboundWebhooks
			}
		});

		expect((await screen.findByTestId('seerr-webhook-drift-notice')).textContent).toContain(
			'hooks.slack.com'
		);
		expect(screen.getByTestId('seerr-webhook-sync-paused-note')).toBeTruthy();
		// Remote actions hidden when drifted (no hover-only tooltips on disabled buttons)
		expect(screen.queryByRole('button', { name: /Send test/i })).toBeNull();
		expect(screen.queryByRole('button', { name: /Rotate secret/i })).toBeNull();

		// Setup guide popover with OverlayScrollbar and collapsible Manual setup that resets on reopen
		const trigger = screen.getByTestId('seerr-webhook-setup-guide-trigger');
		await fireEvent.click(trigger);
		const popover = await screen.findByTestId('seerr-webhook-setup-guide-popover');
		expect(screen.getByTestId('seerr-webhook-setup-guide-scroll').className).toContain(
			'miru-overlay-scroll'
		);
		const link = within(popover).getByRole('link', {
			name: /Settings → Notifications → Webhook/i
		});
		expect(link.getAttribute('href')).toBe(
			'https://requests.example.com/settings/notifications/webhook'
		);

		const manualToggle = within(popover).getByTestId('seerr-webhook-manual-guide-toggle');
		expect(manualToggle.getAttribute('aria-expanded')).toBe('false');
		await fireEvent.click(manualToggle);
		expect(manualToggle.getAttribute('aria-expanded')).toBe('true');
		expect(popover.textContent).toContain('{{notification_type}}');

		// Close and reopen -> Manual setup resets to collapsed
		await fireEvent.click(trigger);
		await fireEvent.click(trigger);
		const reopenedToggle = within(
			await screen.findByTestId('seerr-webhook-setup-guide-popover')
		).getByTestId('seerr-webhook-manual-guide-toggle');
		expect(reopenedToggle.getAttribute('aria-expanded')).toBe('false');

		// Singleton Seerr source label omits internal DB UUID
		expect(formatInboundSourceLabel('seerr', 'f47ac10b-58cc-4372-a567-0e02b2c3d479')).toBe(
			'Source: Seerr'
		);
		expect(formatInboundSourceLabel('seerr', 'env:seerr')).toBe('Source: Seerr');
	});

	it('passes seerr classifier preset when clicking Manual setup in Webhooks while unconfigured', async () => {
		const onOpenInboundWebhooks = vi.fn();
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(makeStatus({ requestsEnabled: true, issuesEnabled: false })) as never
		);

		render(SeerrInboundWebhookSection, {
			props: { onOpenInboundWebhooks }
		});

		await screen.findByTestId('seerr-webhook-autoconfig-form');
		await fireEvent.click(screen.getByRole('button', { name: /Manual setup in Webhooks/i }));
		expect(onOpenInboundWebhooks).toHaveBeenCalledWith({
			presetClassifier: 'seerr',
			presetTopics: ['media_requests']
		});
	});

	it('intersects desiredTopics and subtitle with deployment mediaRequests and reportedIssues flags', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true,
			reportedIssues: false
		};
		const onOpenInboundWebhooks = vi.fn();
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(makeStatus({ requestsEnabled: true, issuesEnabled: true })) as never
		);

		render(SeerrInboundWebhookSection, {
			props: { onOpenInboundWebhooks }
		});

		await screen.findByTestId('seerr-webhook-autoconfig-form');
		expect(screen.getByTestId('seerr-webhook-subtitle').textContent).toContain(
			'Instant media request updates'
		);
		expect(screen.getByTestId('seerr-webhook-subtitle').textContent).not.toContain(
			'reported issue'
		);

		await fireEvent.click(screen.getByRole('button', { name: /Manual setup in Webhooks/i }));
		expect(onOpenInboundWebhooks).toHaveBeenCalledWith({
			presetClassifier: 'seerr',
			presetTopics: ['media_requests']
		});
	});

	it('hides auto-configure form when both env sync flags are disabled and still allows removing an existing webhook', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: false,
			reportedIssues: false
		};
		const onOpenInboundWebhooks = vi.fn();
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(makeStatus({ requestsEnabled: false, issuesEnabled: false })) as never
		);

		render(SeerrInboundWebhookSection, {
			props: { syncPaused: true, onOpenInboundWebhooks }
		});

		expect(await screen.findByTestId('seerr-webhook-env-disabled-note')).toBeTruthy();
		expect(screen.queryByTestId('seerr-webhook-sync-paused-note')).toBeNull();
		expect(screen.queryByTestId('seerr-webhook-autoconfig-form')).toBeNull();
		expect(screen.queryByRole('button', { name: /Manual setup in Webhooks/i })).toBeNull();

		cleanup();
		clearRouteCache();

		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					requestsEnabled: false,
					issuesEnabled: false,
					endpoint: makeEndpoint(),
					managedRemotely: true,
					remoteEnabled: true,
					remoteConfigured: true,
					remoteMatchesMiru: true
				})
			) as never
		);

		render(SeerrInboundWebhookSection, {
			props: { syncPaused: true, onOpenInboundWebhooks }
		});

		expect(await screen.findByTestId('seerr-webhook-env-disabled-note')).toBeTruthy();
		expect(
			(screen.getByRole('button', { name: 'Edit Seerr inbound webhook' }) as HTMLButtonElement)
				.disabled
		).toBe(true);
		expect(
			(screen.getByRole('button', { name: 'Remove Seerr inbound webhook' }) as HTMLButtonElement)
				.disabled
		).toBe(false);
	});
});
