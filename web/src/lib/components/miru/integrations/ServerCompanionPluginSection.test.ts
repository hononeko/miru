import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type {
	InboundWebhookEndpointDto,
	PairServerCompanionPluginResponse,
	ServerCompanionPluginStatusResponse,
	ServerIntegrationConfigDto,
	TestServerCompanionPluginResponse,
	UnpairServerCompanionPluginResponse
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import ServerCompanionPluginSection from './ServerCompanionPluginSection.svelte';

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
		supportsCompanionPlugin: true,
		...overrides
	};
}

function makeEndpoint(
	overrides: Partial<InboundWebhookEndpointDto> = {}
): InboundWebhookEndpointDto {
	return {
		id: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
		name: 'Home Silo (Companion Plugin)',
		classifierKey: 'silo',
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		allowedTopics: ['reported_issues', 'library_catalog', 'live_sessions'],
		authMode: 'hmac_sha256',
		hmacScheme: 'miru_v1',
		authHeaderName: null,
		secretPrefix: 'miru_wh_abcd',
		hasSecret: true,
		externalWebhookId: 'companion:hononeko.miru',
		receiverBaseUrl: 'http://miru:8080',
		enabled: true,
		receiverPath: '/api/v1/webhooks/inbound/aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
		lastReceivedAtMs: null,
		lastEventLabel: null,
		createdAtMs: 1_700_000_100_000,
		updatedAtMs: 1_700_000_100_000,
		...overrides
	};
}

function makeStatus(
	overrides: Partial<ServerCompanionPluginStatusResponse> = {}
): ServerCompanionPluginStatusResponse {
	return {
		sourceType: 'silo',
		sourceInstanceId: 'srv-silo-1',
		supportsCompanionPlugin: true,
		pluginId: 'hononeko.miru',
		pluginApiSupported: true,
		scopedReadOnlyKey: false,
		encryptionKeyConfigured: true,
		recommendedAuthMode: 'hmac_sha256',
		pluginInstalled: true,
		pluginEnabled: true,
		pluginVersion: '0.1.0',
		installationId: '4',
		trackerCapabilityAvailable: true,
		connectionCheckSupported: true,
		reportingEnabledOnServer: true,
		paired: false,
		issueTrackerPaired: false,
		eventPushPaired: false,
		endpoint: undefined,
		issueTracker: undefined,
		eventPush: undefined,
		conflictingActiveTracker: undefined,
		probeError: null,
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

describe('ServerCompanionPluginSection', () => {
	beforeEach(() => {
		clearRouteCache();
		vi.restoreAllMocks();
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
	});

	it('shows install prompt with copyable custom catalog URL, Silo plugins link, and setup guide popover', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					pluginInstalled: false,
					pluginEnabled: false,
					pluginVersion: null,
					installationId: null,
					trackerCapabilityAvailable: false
				})
			) as never
		);
		const onOpenInboundWebhooks = vi.fn();

		render(ServerCompanionPluginSection, {
			props: { source: makeSource(), onOpenInboundWebhooks }
		});

		const prompt = await screen.findByTestId('companion-plugin-install-prompt');
		expect(prompt.textContent).toContain('hononeko.miru');
		expect(screen.getByTestId('companion-catalog-url').textContent).toContain(
			'https://raw.githubusercontent.com/hononeko/silo-plugin-miru/catalog/manifest.json'
		);
		expect(
			screen.getByRole('link', { name: /Settings → Plugins/i }).getAttribute('href')
		).toBe('https://silo.example.com/admin/settings/plugins');

		// Section subtitle explains purpose clearly
		const subtitle = screen.getByTestId('companion-plugin-subtitle');
		expect(subtitle.textContent).toContain('Instant reported issues');
		expect(subtitle.textContent).toContain('two-way triage and replies');

		// Manual setup opens Inbound Webhooks pre-configured with miru_v1 (not silo_v1)
		await fireEvent.click(screen.getByRole('button', { name: /Manual setup/i }));
		expect(onOpenInboundWebhooks).toHaveBeenCalledWith({
			presetClassifier: 'silo',
			presetHmacScheme: 'miru_v1',
			presetTopics: ['reported_issues', 'library_catalog', 'live_sessions']
		});

		// Opening the Setup guide popover uses Miru's overlay scrollbar and keeps Manual setup collapsed by default
		await fireEvent.click(screen.getByTestId('companion-plugin-setup-guide-trigger'));
		const popover = await screen.findByTestId('companion-plugin-setup-guide-popover');
		expect(popover.className).toContain('w-[min(32rem,calc(100vw-1.5rem))]');
		expect(screen.getByTestId('companion-plugin-setup-guide-scroll').className).toContain(
			'miru-overlay-scroll'
		);
		expect(popover.textContent).toContain('Miru Companion Plugin setup');
		expect(popover.textContent).toContain('Pre-existing issues');

		const manualToggle = screen.getByTestId('companion-plugin-manual-guide-toggle');
		expect(manualToggle.getAttribute('aria-expanded')).toBe('false');
		expect(screen.queryByTestId('companion-plugin-manual-guide-panel')).toBeNull();

		// Expanding Manual setup reveals scoped-key steps and Silo issue tracker instructions
		await fireEvent.click(manualToggle);
		expect(manualToggle.getAttribute('aria-expanded')).toBe('true');
		const manualPanel = await screen.findByTestId('companion-plugin-manual-guide-panel');
		expect(manualPanel.textContent).toContain('API key');
		expect(manualPanel.textContent).toContain('Send issues to');

		// Closing and reopening resets Manual setup back to collapsed
		await fireEvent.click(screen.getByTestId('companion-plugin-setup-guide-trigger'));
		await waitFor(() =>
			expect(screen.queryByTestId('companion-plugin-setup-guide-popover')).toBeNull()
		);
		await fireEvent.click(screen.getByTestId('companion-plugin-setup-guide-trigger'));
		const reopenedToggle = await screen.findByTestId('companion-plugin-manual-guide-toggle');
		expect(reopenedToggle.getAttribute('aria-expanded')).toBe('false');
		expect(screen.queryByTestId('companion-plugin-manual-guide-panel')).toBeNull();
	});

	it('shows manual setup instructions when connected with a scoped read-only key', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					scopedReadOnlyKey: true,
					pluginInstalled: false,
					pluginEnabled: false
				})
			) as never
		);

		render(ServerCompanionPluginSection, { props: { source: makeSource() } });

		const notice = await screen.findByTestId('companion-plugin-scoped-notice');
		expect(notice.textContent).toContain('Manual setup instructions');
		const toggle = screen.getByRole('button', { name: /Manual setup instructions/i });
		expect(toggle.getAttribute('aria-expanded')).toBe('false');
		await fireEvent.click(toggle);
		expect(toggle.getAttribute('aria-expanded')).toBe('true');
		expect(notice.textContent).toContain('live_sessions');
	});

	it('warns on conflicting active tracker and pairs over http:// LAN URL once confirmed', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue(
			okResponse(
				makeStatus({
					conflictingActiveTracker: {
						id: 'trk-seerr',
						name: 'Seerr',
						pluginId: 'silo.seerr',
						capabilityId: 'seerr'
					}
				})
			) as never
		);

		const pairedStatus = makeStatus({
			paired: true,
			issueTrackerPaired: true,
			eventPushPaired: true,
			endpoint: makeEndpoint(),
			issueTracker: {
				connectionId: 'trk-miru',
				name: 'Miru',
				enabled: true,
				isActiveTracker: true,
				baseUrl: 'http://miru:8080',
				endpointId: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
				endpointMatches: true,
				matchByEmail: true,
				relayComments: true,
				showTrackerMessages: true,
				lastCheckOk: true,
				lastCheckMessage: 'Connected',
				lastCheckAtMs: 1_700_000_200_000
			},
			eventPush: {
				configured: true,
				enabled: true,
				miruBaseUrl: 'http://miru:8080',
				endpointId: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
				endpointMatches: true,
				pushCatalogEvents: true,
				pushSessionEvents: true,
				allowPrivateUrls: true,
				secretConfigured: true,
				envManaged: false,
				envManagedFields: []
			}
		});

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
			okResponse<PairServerCompanionPluginResponse>({
				status: pairedStatus,
				trackerTestResult: { ok: true, message: 'Connected to Miru' },
				trackerTestError: null,
				eventPushTestResult: { ok: true, message: 'Event push verified' },
				eventPushTestError: null
			}) as never
		);

		render(ServerCompanionPluginSection, { props: { source: makeSource() } });

		const warning = await screen.findByTestId('companion-conflicting-tracker-warning');
		expect(warning.textContent).toContain('Seerr');

		const urlInput = screen.getByLabelText(/Miru Base URL/i) as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'http://miru:8080' } });

		// Submitting without checking replaceExistingTracker blocks locally
		await fireEvent.submit(screen.getByTestId('companion-plugin-pair-form'));
		expect(postSpy).not.toHaveBeenCalled();
		expect(screen.getByTestId('companion-plugin-action-error').textContent).toContain('Seerr');

		// Confirm replacing Seerr and submit
		const checkbox = screen.getByRole('checkbox', {
			name: /Replace Seerr as active issue tracker/i
		});
		await fireEvent.click(checkbox);
		await fireEvent.submit(screen.getByTestId('companion-plugin-pair-form'));

		await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
		expect(postSpy).toHaveBeenCalledWith(
			'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin/pair',
			expect.objectContaining({
				body: expect.objectContaining({
					miruBaseUrl: 'http://miru:8080',
					configureIssueTracker: true,
					configureEventPush: true,
					replaceExistingTracker: true
				})
			})
		);

		expect(await screen.findByTestId('companion-plugin-paired-card')).toBeTruthy();
		expect(screen.getByTestId('companion-plugin-test-result').textContent).toContain(
			'Issue tracker check passed'
		);
	});

	it('tests and unpairs an active companion plugin cleanly', async () => {
		const pairedStatus = makeStatus({
			paired: true,
			issueTrackerPaired: true,
			eventPushPaired: false,
			endpoint: makeEndpoint(),
			issueTracker: {
				connectionId: 'trk-miru',
				name: 'Miru',
				enabled: true,
				isActiveTracker: true,
				baseUrl: 'http://miru:8080',
				endpointId: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
				endpointMatches: true,
				matchByEmail: true,
				relayComments: true,
				showTrackerMessages: true,
				lastCheckOk: true,
				lastCheckMessage: 'OK',
				lastCheckAtMs: 1_700_000_200_000
			}
		});
		vi.spyOn(api, 'GET')
			.mockResolvedValueOnce(okResponse(pairedStatus) as never)
			.mockResolvedValueOnce(okResponse(makeStatus()) as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
			okResponse<TestServerCompanionPluginResponse>({
				status: pairedStatus,
				trackerTestResult: { ok: true, message: 'Receiver reachable' },
				trackerTestError: null,
				eventPushTestResult: undefined,
				eventPushTestError: null
			}) as never
		);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue(
			okResponse<UnpairServerCompanionPluginResponse>({
				unpaired: true,
				remoteCleanupWarning: null
			}) as never
		);

		render(ServerCompanionPluginSection, { props: { source: makeSource() } });
		await screen.findByTestId('companion-plugin-paired-card');

		await fireEvent.click(screen.getByRole('button', { name: /^Test$/i }));
		await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
		expect(screen.getByTestId('companion-plugin-test-result').textContent).toContain(
			'Receiver reachable'
		);

		// Open confirm popover & confirm Unpair
		await fireEvent.click(screen.getByRole('button', { name: /^Unpair$/i }));
		const confirmButtons = screen.getAllByRole('button', { name: /^Unpair$/i });
		await fireEvent.click(confirmButtons[confirmButtons.length - 1]);
		await waitFor(() => expect(deleteSpy).toHaveBeenCalledTimes(1));
	});

	it('hides issue tracker toggle, sends configureIssueTracker=false, and omits reported_issues preset when reportedIssues is disabled', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, reportedIssues: false };
		capabilitiesStore.loaded = true;
		try {
			const pairedStatus = makeStatus({
				paired: true,
				issueTrackerPaired: false,
				eventPushPaired: true,
				trackerCapabilityAvailable: false,
				endpoint: makeEndpoint({ allowedTopics: ['library_catalog', 'live_sessions'] })
			});
			vi.spyOn(api, 'GET').mockResolvedValue(okResponse(makeStatus()) as never);
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue(
				okResponse<PairServerCompanionPluginResponse>({
					status: pairedStatus,
					trackerTestResult: undefined,
					trackerTestError: null,
					eventPushTestResult: { ok: true, message: 'Event push OK' },
					eventPushTestError: null
				}) as never
			);
			const onOpenInboundWebhooks = vi.fn();

			render(ServerCompanionPluginSection, {
				props: { source: makeSource(), onOpenInboundWebhooks }
			});
			await screen.findByTestId('companion-plugin-pair-form');

			expect(screen.queryByText('Bidirectional issue tracker')).toBeNull();

			await fireEvent.click(screen.getByRole('button', { name: /Manual setup in Webhooks/i }));
			expect(onOpenInboundWebhooks).toHaveBeenCalledWith(
				expect.objectContaining({
					presetTopics: ['library_catalog', 'live_sessions']
				})
			);

			const urlInput = screen.getByLabelText(/Miru Base URL/i) as HTMLInputElement;
			await fireEvent.input(urlInput, { target: { value: 'https://miru.example.com' } });
			await fireEvent.click(screen.getByRole('button', { name: /Pair companion plugin/i }));

			await waitFor(() => expect(postSpy).toHaveBeenCalledTimes(1));
			expect(postSpy).toHaveBeenCalledWith(
				'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}/companion-plugin/pair',
				expect.objectContaining({
					body: expect.objectContaining({
						configureIssueTracker: false,
						configureEventPush: true
					})
				})
			);
		} finally {
			capabilitiesStore.reset();
		}
	});

	it('warns before removing legacy tracker on edit and disables dead-end test/edit when reportedIssues is disabled', async () => {
		capabilitiesStore.features = { ...capabilitiesStore.features, reportedIssues: false };
		capabilitiesStore.loaded = true;
		try {
			const trackerAndEventPush = makeStatus({
				paired: true,
				issueTrackerPaired: true,
				eventPushPaired: true,
				trackerCapabilityAvailable: false,
				endpoint: makeEndpoint({ allowedTopics: ['reported_issues', 'library_catalog', 'live_sessions'] }),
				eventPush: {
					configured: true,
					enabled: true,
					miruBaseUrl: 'https://miru.example.com',
					endpointId: 'aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee',
					endpointMatches: true,
					pushCatalogEvents: true,
					pushSessionEvents: true,
					allowPrivateUrls: true,
					secretConfigured: true,
					envManaged: false,
					envManagedFields: []
				}
			});
			vi.spyOn(api, 'GET').mockResolvedValue(okResponse(trackerAndEventPush) as never);

			render(ServerCompanionPluginSection, { props: { source: makeSource() } });
			await screen.findByTestId('companion-plugin-paired-card');

			// Edit opens honest warning instead of promising existing linked issues stay connected
			await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
			const form = await screen.findByTestId('companion-plugin-pair-form');
			expect(form.textContent).toContain('removes Home Silo’s Miru issue tracker connection');
			expect(form.textContent).not.toContain('Existing linked issues stay connected');
		} finally {
			capabilitiesStore.reset();
		}
	});
});
