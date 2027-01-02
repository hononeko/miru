import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	AutoConfigureServerInboundWebhookResponse,
	InboundWebhookEndpointDto,
	ServerInboundWebhookStatusResponse,
	ServerIntegrationConfigDto,
	TestServerInboundWebhookResponse
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import ServerInboundWebhookSection from './ServerInboundWebhookSection.svelte';

function makeSource(overrides: Partial<ServerIntegrationConfigDto> = {}): ServerIntegrationConfigDto {
	return {
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		displayName: 'Home Silo',
		serverId: 'srv-silo-1',
		hasExternalUrl: true,
		externalUrl: 'https://silo.example.com',
		showExternalUrlToViewers: false,
		supportsRequests: true,
		requestsEnabled: true,
		requestsAccessMode: 'FULL',
		requestsEffectiveDecisions: ['approve', 'decline', 'retry', 'cancel'],
		requestsSupportedDecisions: ['approve', 'decline', 'retry', 'cancel'],
		cachedRequestCount: 4,
		requestsLastSyncedAtMs: 1_700_000_000_000,
		requestsLastError: null,
		supportsIssues: true,
		issuesEnabled: true,
		issuesAccessMode: 'FULL',
		cachedIssueCount: 1,
		issuesLastSyncedAtMs: 1_700_000_000_000,
		issuesLastError: null,
		updatedAtMs: 1_700_000_000_000,
		usesManagedRealtimeKey: true,
		supportsInboundWebhookAutoConfig: true,
		supportsCompanionPlugin: false,
		...overrides
	};
}

function makeEndpoint(
	overrides: Partial<InboundWebhookEndpointDto> = {}
): InboundWebhookEndpointDto {
	return {
		id: '11111111-2222-3333-4444-555555555555',
		name: 'Home Silo (Auto)',
		classifierKey: 'silo',
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		allowedTopics: ['media_requests', 'reported_issues'],
		authMode: 'hmac_sha256',
		hmacScheme: 'silo_v1',
		authHeaderName: null,
		secretPrefix: 'silo_wh_1234',
		hasSecret: true,
		externalWebhookId: '01JSILOCHANNEL',
		receiverBaseUrl: 'https://miru.example.com',
		enabled: true,
		receiverPath: '/api/v1/webhooks/inbound/11111111-2222-3333-4444-555555555555',
		lastReceivedAtMs: 1_700_000_500_000,
		lastEventLabel: 'content.added.test',
		createdAtMs: 1_700_000_100_000,
		updatedAtMs: 1_700_000_100_000,
		...overrides
	};
}

function makeStatus(
	overrides: Partial<ServerInboundWebhookStatusResponse> = {}
): ServerInboundWebhookStatusResponse {
	return {
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		supportsAutoConfig: true,
		requiresHttpsUrl: true,
		encryptionKeyConfigured: true,
		scopedReadOnlyKey: false,
		classifierKey: 'silo',
		endpoint: undefined,
		managedRemotely: false,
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

describe('ServerInboundWebhookSection', () => {
	beforeEach(() => {
		clearRouteCache();
		vi.restoreAllMocks();
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('does not pre-fill http:// origin, validates HTTPS URL, and displays registered receiverBaseUrl', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(okResponse(makeStatus()) as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
			okResponse<AutoConfigureServerInboundWebhookResponse>({
				endpoint: makeEndpoint({ receiverBaseUrl: 'https://miru.example.com' }),
				testResult: { ok: true, httpStatus: 200, durationMs: 31, message: null },
				testError: null
			}) as never
		);

		render(ServerInboundWebhookSection, { props: { source: makeSource() } });

		const urlInput = (await screen.findByLabelText(/Miru Webhook Base URL/i)) as HTMLInputElement;
		// happy-dom runs at http://localhost:3000 — must NOT pre-fill invalid http://
		expect(urlInput.value).toBe('');

		const notificationsLink = screen.getByRole('link', { name: /Settings → Notifications/i });
		expect(notificationsLink.getAttribute('href')).toBe(
			'https://silo.example.com/admin/settings/notifications'
		);
		expect(document.body.textContent).toContain('Allow webhooks to private addresses');
		expect(document.body.textContent).not.toContain(
			'notifications.webhooks.allow_private_destinations'
		);

		// Rejects plain http:// client-side before hitting API
		await fireEvent.input(urlInput, { target: { value: 'http://miru.local:8080' } });
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Home Silo/i }));
		expect((await screen.findByRole('alert')).textContent).toMatch(/requires an https:\/\//i);
		expect(postSpy).not.toHaveBeenCalled();

		// Valid https:// succeeds and displays registered HTTPS URL (not http://localhost)
		await fireEvent.input(urlInput, { target: { value: 'https://miru.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Home Silo/i }));

		await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
		expect((await screen.findByTestId('server-webhook-test-result')).textContent).toMatch(
			/succeeded.*HTTP 200.*31 ms/i
		);
		expect(screen.getByTestId('server-webhook-receiver-url').textContent?.trim()).toBe(
			'https://miru.example.com/api/v1/webhooks/inbound/11111111-2222-3333-4444-555555555555'
		);
		expect(screen.getByText('Enabled')).toBeTruthy();
		expect(screen.getByText('Auto-configured')).toBeTruthy();
		expect(screen.getByText('HMAC (Silo)')).toBeTruthy();
	});

	it('shows encryption key warning when MIRU_ENCRYPTION_KEY is unconfigured', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(makeStatus({ encryptionKeyConfigured: false })) as never
		);

		render(ServerInboundWebhookSection, { props: { source: makeSource() } });
		expect((await screen.findByTestId('server-webhook-encryption-warning')).textContent).toMatch(
			/MIRU_ENCRYPTION_KEY/
		);
	});

	it('honors backend scopedReadOnlyKey even when parent sync toggles are paused', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(makeStatus({ scopedReadOnlyKey: true })) as never
		);

		render(ServerInboundWebhookSection, {
			props: { source: makeSource(), isScopedReadOnlyKey: false, syncPaused: true }
		});
		expect((await screen.findByTestId('server-webhook-scoped-key-notice')).textContent).toMatch(
			/unscoped Home Silo admin API key/i
		);
		expect(screen.getByTestId('server-webhook-sync-paused-note')).toBeTruthy();
		expect(screen.queryByTestId('server-webhook-autoconfig-form')).toBeNull();
	});

	it('requires confirmation to rotate secret and supports in-place reconfigure via PUT', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(makeStatus({ endpoint: makeEndpoint(), managedRemotely: true })) as never
		);
		const postSpy = vi
			.spyOn(api, 'POST')
			.mockResolvedValueOnce(
				okResponse<TestServerInboundWebhookResponse>({
					endpoint: makeEndpoint({ lastEventLabel: 'content.added.test' }),
					testResult: { ok: true, httpStatus: 200, durationMs: 18, message: null }
				}) as never
			)
			.mockResolvedValueOnce(
				okResponse<InboundWebhookEndpointDto>(
					makeEndpoint({ secretPrefix: 'rotated_9999' })
				) as never
			);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue(
			okResponse<AutoConfigureServerInboundWebhookResponse>({
				endpoint: makeEndpoint({
					receiverBaseUrl: 'https://miru-v2.example.com',
					allowedTopics: ['library_catalog', 'media_requests']
				}),
				testResult: { ok: true, httpStatus: 200, durationMs: 12, message: null },
				testError: null
			}) as never
		);

		render(ServerInboundWebhookSection, { props: { source: makeSource() } });
		const testBtn = await screen.findByRole('button', { name: /Send test/i });
		await fireEvent.click(testBtn);
		expect((await screen.findByTestId('server-webhook-test-result')).textContent).toMatch(
			/HTTP 200.*18 ms/i
		);

		// First click on Rotate secret opens confirmation popover without mutating yet
		const rotateTrigger = screen.getByRole('button', { name: /Rotate secret/i });
		await fireEvent.click(rotateTrigger);
		expect(postSpy).toHaveBeenCalledTimes(1);

		const confirmButtons = await screen.findAllByRole('button', { name: /Rotate secret/i });
		await fireEvent.click(confirmButtons[confirmButtons.length - 1]);
		await waitFor(() => expect(screen.getByText(/rotated_9999/)).toBeTruthy());
		expect(postSpy).toHaveBeenCalledTimes(2);

		// Edit / reconfigure in place
		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		const editUrl = (await screen.findByLabelText(/Miru Webhook Base URL/i)) as HTMLInputElement;
		expect(editUrl.value).toBe('https://miru.example.com');
		await fireEvent.input(editUrl, { target: { value: 'https://miru-v2.example.com' } });
		await fireEvent.click(screen.getByRole('button', { name: /Save & Update Webhook/i }));
		await waitFor(() => expect(putSpy).toHaveBeenCalledTimes(1));
		expect(screen.getByTestId('server-webhook-receiver-url').textContent?.trim()).toBe(
			'https://miru-v2.example.com/api/v1/webhooks/inbound/11111111-2222-3333-4444-555555555555'
		);
	});

	it('renders the section subtitle and Setup guide popover with Miru overlay scrollbar and Silo private-network guidance', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(okResponse(makeStatus()) as never);

		render(ServerInboundWebhookSection, { props: { source: makeSource() } });
		await screen.findByLabelText(/Miru Webhook Base URL/i);

		const subtitle = screen.getByTestId('server-webhook-subtitle');
		expect(subtitle.textContent).toContain('Instant media request updates');
		expect(subtitle.textContent).toContain('Server Notification Channel');

		await fireEvent.click(screen.getByTestId('server-webhook-setup-guide-trigger'));
		const popover = await screen.findByTestId('server-webhook-setup-guide-popover');
		expect(popover.className).toContain('w-[min(32rem,calc(100vw-1.5rem))]');
		expect(screen.getByTestId('server-webhook-setup-guide-scroll').className).toContain(
			'miru-overlay-scroll'
		);
		expect(popover.textContent).toContain('Instant Sync Webhook setup');
		expect(popover.textContent).toContain('Allow webhooks to private addresses');
		expect(popover.textContent).toContain('Personal webhooks');
		expect(popover.textContent).toContain('Miru Companion Plugin');
	});

	it('requires library catalog sync and updates copy when mediaRequests is disabled', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: false,
			reportedIssues: true
		};
		capabilitiesStore.loaded = true;
		try {
			vi.spyOn(api, 'GET').mockResolvedValue(okResponse(makeStatus()) as never);
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
				okResponse<AutoConfigureServerInboundWebhookResponse>({
					endpoint: makeEndpoint({ allowedTopics: ['library_catalog'] }),
					testResult: { ok: true, httpStatus: 200, durationMs: 11, message: null },
					testError: null
				}) as never
			);

			render(ServerInboundWebhookSection, { props: { source: makeSource() } });
			const urlInput = (await screen.findByLabelText(/Miru Webhook Base URL/i)) as HTMLInputElement;
			expect(screen.getByTestId('server-webhook-subtitle').textContent).toContain(
				'Instant library catalog sync'
			);

			await fireEvent.input(urlInput, { target: { value: 'https://miru.example.com' } });
			await fireEvent.click(screen.getByRole('button', { name: /Auto-configure in Home Silo/i }));

			await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/inbound-webhook/auto-configure',
				expect.objectContaining({
					body: expect.objectContaining({
						includeLibraryCatalog: true
					})
				})
			);
		} finally {
			capabilitiesStore.reset();
		}
	});
});
