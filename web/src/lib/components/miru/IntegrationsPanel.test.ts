import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type {
	SeerrConfigResponse,
	SeerrInboundWebhookStatusResponse,
	ServerIntegrationConfigDto
} from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { toastsStore } from '$stores/toasts.svelte';
import { testApiKey } from '$testing/testCredentials';
import IntegrationsPanel from './IntegrationsPanel.svelte';

function makeSeerrConfig(overrides: Partial<SeerrConfigResponse> = {}): SeerrConfigResponse {
	return {
		configured: false,
		baseUrl: null,
		externalUrl: null,
		showExternalUrlToViewers: false,
		requestsEnabled: true,
		issuesEnabled: true,
		allowTriage: true,
		enabled: false,
		hasApiKey: false,
		encryptionKeyConfigured: true,
		envManaged: false,
		createdAtMs: null,
		updatedAtMs: null,
		cachedRequestCount: 0,
		cachedIssueCount: 0,
		...overrides
	};
}

function makeSeerrInboundStatus(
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

function makeServerSource(
	overrides: Partial<ServerIntegrationConfigDto> = {}
): ServerIntegrationConfigDto {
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
		requestsEffectiveDecisions: ['approve', 'cancel', 'decline', 'retry'],
		requestsSupportedDecisions: ['approve', 'cancel', 'decline', 'retry'],
		cachedRequestCount: 12,
		requestsLastSyncedAtMs: 1_750_000_000_000,
		requestsLastError: null,
		supportsIssues: true,
		issuesEnabled: true,
		issuesAccessMode: 'FULL',
		cachedIssueCount: 4,
		issuesLastSyncedAtMs: 1_750_000_000_000,
		issuesLastError: null,
		updatedAtMs: null,
		usesManagedRealtimeKey: true,
		supportsInboundWebhookAutoConfig: true,
		supportsCompanionPlugin: false,
		...overrides
	};
}

describe('IntegrationsPanel', () => {
	beforeEach(() => {
		clearRouteCache();
		toastsStore.reset();
		capabilitiesStore.features = {
			seerrIntegration: true,
			tautulliCompatApi: false,
			music: false,
			liveTv: false,
			notifications: true,
			mediaRequests: true,
			reportedIssues: true,
			mediaRequestTriage: true
		};
		capabilitiesStore.loaded = true;
		authStore.principal = {
			accountId: 'acc-admin',
			username: 'admin',
			email: null,
			role: 'ADMIN',
			linkedMediaUserIds: [],
			authSource: 'SESSION_COOKIE',
			authProvider: 'LOCAL',
			avatarUrl: null
		};
	});

	afterEach(() => {
		cleanup();
		vi.restoreAllMocks();
		clearRouteCache();
		toastsStore.reset();
		capabilitiesStore.reset();
		authStore.principal = null;
	});

	it('renders standalone Seerr card without triage toggle or header Sync now, validates inputs, tests, and saves', async () => {
		const onOpenTasks = vi.fn();
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/seerr/inbound-webhook') {
				return {
					data: makeSeerrInboundStatus(),
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeSeerrConfig(),
				response: new Response(null, { status: 200 })
			};
		}) as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: { ok: true, version: '2.5.1', message: 'Connected to Seerr v2.5.1' },
			response: new Response(null, { status: 200 })
		} as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: makeSeerrConfig({
				configured: true,
				baseUrl: 'http://seerr.local:5055',
				enabled: true,
				requestsEnabled: true,
				issuesEnabled: false,
				hasApiKey: true,
				createdAtMs: 1_750_000_000_000,
				updatedAtMs: 1_750_000_000_000
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(IntegrationsPanel, { props: { onOpenTasks } });

		expect(await screen.findByText('Not configured')).toBeTruthy();
		expect(
			screen.getByText(/Connect Seerr, Overseerr, or Jellyseerr for standalone media requests/i)
				.className
		).not.toContain('max-w-2xl');
		expect(screen.queryByTestId('integrations-toggle-all')).toBeNull();

		// Starts collapsed by default until toggled open
		const seerrToggle = screen.getByTestId('seerr-integration-toggle');
		expect(seerrToggle.getAttribute('aria-expanded')).toBe('false');
		expect(screen.queryByRole('button', { name: 'Save Settings' })).toBeNull();
		await fireEvent.click(seerrToggle);
		expect(seerrToggle.getAttribute('aria-expanded')).toBe('true');

		expect(screen.queryByRole('button', { name: /Sync now/i })).toBeNull();
		expect(screen.queryByRole('switch', { name: /Allow inline triage actions/i })).toBeNull();

		// Hub orientation strip jumps to Tasks tab
		await fireEvent.click(screen.getByRole('button', { name: 'Manage schedule in Tasks' }));
		expect(onOpenTasks).toHaveBeenCalledTimes(1);

		// Empty submit marks fields invalid inline and keeps consistent mobile input typography
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		const urlInput = screen.getByLabelText('Base URL') as HTMLInputElement;
		const keyInput = screen.getByLabelText('API Key') as HTMLInputElement;
		const externalUrlInput = screen.getByLabelText(/External URL/i) as HTMLInputElement;
		expect(urlInput.className).toContain('text-base');
		expect(urlInput.className).toContain('sm:text-xs');
		expect(externalUrlInput.className).toContain('text-base');
		expect(externalUrlInput.className).toContain('sm:text-xs');
		expect(urlInput.getAttribute('aria-invalid')).toBe('true');
		expect(keyInput.getAttribute('aria-invalid')).toBe('true');
		expect(putSpy).not.toHaveBeenCalled();

		// Enter valid URL & API key, disable issues, test connection, and save
		const seerrApiKey = testApiKey('seerr');
		await fireEvent.input(urlInput, { target: { value: 'http://seerr.local:5055' } });
		await fireEvent.input(keyInput, { target: { value: seerrApiKey } });

		const revealBtn = screen.getByRole('button', { name: 'Show API key' });
		expect(revealBtn.className).toContain('h-11');
		expect(revealBtn.className).toContain('w-11');
		expect(revealBtn.className).toContain('right-0');
		expect(keyInput.className).toContain('pr-12');
		await fireEvent.click(revealBtn);
		expect(keyInput.type).toBe('text');
		await fireEvent.click(screen.getByRole('button', { name: 'Hide API key' }));
		expect(keyInput.type).toBe('password');

		await fireEvent.click(screen.getByRole('switch', { name: /Enable issues/i }));

		await fireEvent.click(screen.getByRole('button', { name: /Test Connection/i }));
		await waitFor(() => {
			const banner = screen.getByTestId('seerr-test-result');
			expect(banner.textContent).toContain('Connected to Seerr v2.5.1');
			expect(banner.textContent).toContain('save settings to apply');
		});
		expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr/test', {
			body: {
				baseUrl: 'http://seerr.local:5055',
				apiKey: seerrApiKey
			}
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
				body: {
					baseUrl: 'http://seerr.local:5055',
					apiKey: seerrApiKey,
					enabled: true,
					requestsEnabled: true,
					issuesEnabled: false,
					externalUrl: null,
					showExternalUrlToViewers: false,
					allowTriage: true
				}
			});
		});
		expect(toastsStore.items.some((t) => t.title === 'Seerr settings saved')).toBe(true);
		expect(keyInput.value).toBe('');
		expect(screen.getByText('Active')).toBeTruthy();
		expect(screen.getByText('Saved')).toBeTruthy();
	});

	it('renders env-managed Seerr in read-only mode, hides encryption key warning, and tests with empty payload', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/seerr/inbound-webhook') {
				return {
					data: makeSeerrInboundStatus({ issuesEnabled: false }),
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeSeerrConfig({
					configured: true,
					envManaged: true,
					baseUrl: 'http://seerr.svc:5055',
					externalUrl: 'https://requests.example.com',
					showExternalUrlToViewers: true,
					requestsEnabled: true,
					issuesEnabled: false,
					enabled: true,
					hasApiKey: true,
					encryptionKeyConfigured: false,
					cachedRequestCount: 15,
					cachedIssueCount: 0
				}),
				response: new Response(null, { status: 200 })
			};
		}) as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: { ok: true, version: '2.6.0', message: 'Connected to Seerr v2.6.0' },
			response: new Response(null, { status: 200 })
		} as never);

		render(IntegrationsPanel);

		expect(await screen.findByText('Env-managed')).toBeTruthy();
		await fireEvent.click(screen.getByTestId('seerr-integration-toggle'));
		expect(screen.getByTestId('seerr-env-managed-banner')).toBeTruthy();
		expect(screen.queryByTestId('seerr-encryption-key-warning')).toBeNull();
		expect(screen.queryByRole('button', { name: 'Save Settings' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Remove Seerr integration' })).toBeNull();

		expect((screen.getByLabelText('Base URL') as HTMLInputElement).disabled).toBe(true);
		expect((screen.getByLabelText('API Key') as HTMLInputElement).disabled).toBe(true);
		expect(
			(screen.getByRole('switch', { name: /Enable requests/i }) as HTMLButtonElement).disabled
		).toBe(true);
		expect(
			(screen.getByRole('switch', { name: /Enable issues/i }) as HTMLButtonElement).disabled
		).toBe(true);

		await fireEvent.click(screen.getByRole('button', { name: /Test Connection/i }));
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr/test', { body: {} });
			expect(screen.getByTestId('seerr-test-result').textContent).toContain('Connected to Seerr v2.6.0');
		});
	});

	it('updates existing Seerr settings without re-entering API key and removes with consequence copy', async () => {
		let seerrGetCalls = 0;
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/seerr/inbound-webhook') {
				return {
					data: makeSeerrInboundStatus(),
					response: new Response(null, { status: 200 })
				};
			}
			seerrGetCalls += 1;
			return {
				data:
					seerrGetCalls === 1
						? makeSeerrConfig({
								configured: true,
								baseUrl: 'http://seerr.local:5055',
								enabled: true,
								requestsEnabled: true,
								issuesEnabled: true,
								hasApiKey: true,
								updatedAtMs: 1_750_000_000_000,
								cachedRequestCount: 42,
								cachedIssueCount: 3
							})
						: makeSeerrConfig(),
				response: new Response(null, { status: 200 })
			};
		}) as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: makeSeerrConfig({
				configured: true,
				baseUrl: 'https://requests.example.com',
				enabled: true,
				requestsEnabled: true,
				issuesEnabled: true,
				hasApiKey: true,
				updatedAtMs: 1_750_000_100_000,
				cachedRequestCount: 42,
				cachedIssueCount: 3
			}),
			response: new Response(null, { status: 200 })
		} as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue({
			data: undefined,
			response: new Response(null, { status: 204 })
		} as never);

		render(IntegrationsPanel);

		expect(await screen.findByText('42 requests')).toBeTruthy();
		expect(screen.getByText('3 issues')).toBeTruthy();
		await fireEvent.click(screen.getByTestId('seerr-integration-toggle'));
		const urlInput = screen.getByLabelText('Base URL') as HTMLInputElement;
		await fireEvent.input(urlInput, { target: { value: 'https://requests.example.com' } });
		expect(screen.getByText('Unsaved changes')).toBeTruthy();

		// Collapsing keeps the unsaved-changes badge visible in the card header
		await fireEvent.click(screen.getByTestId('seerr-integration-toggle'));
		expect(screen.getByText('Unsaved changes')).toBeTruthy();
		await fireEvent.click(screen.getByTestId('seerr-integration-toggle'));

		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
				body: {
					baseUrl: 'https://requests.example.com',
					apiKey: null,
					enabled: true,
					requestsEnabled: true,
					issuesEnabled: true,
					externalUrl: null,
					showExternalUrlToViewers: false,
					allowTriage: true
				}
			});
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Remove Seerr integration' }));
		expect(
			await screen.findByText(
				/clears 42 cached requests and 3 cached issues from Miru, removes any paired inbound webhook/i
			)
		).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Remove Seerr' }));

		await waitFor(
			() => {
				expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
					params: { query: { clearCache: true } }
				});
				expect(seerrGetCalls).toBe(2);
				expect(getSpy).toHaveBeenCalledWith(
					'/api/v1/admin/integrations/seerr',
					expect.anything()
				);
				expect(toastsStore.items.some((t) => t.title === 'Seerr removed & cache cleared')).toBe(
					true
				);
			},
			{ timeout: 2500 }
		);
	});

	it('renders standalone media server integration cards with instant-save feature toggles and rollback on error', async () => {
		const onOpenServers = vi.fn();
		const silo = makeServerSource();
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/servers') {
				return {
					data: { servers: [silo] },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: makeSeerrConfig(), response: new Response(null, { status: 200 }) };
		}) as never);

		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockResolvedValueOnce({
				data: makeServerSource({
					requestsEnabled: false,
					requestsAccessMode: 'DISABLED',
					requestsEffectiveDecisions: []
				}),
				response: new Response(null, { status: 200 })
			} as never)
			.mockResolvedValueOnce({
				data: undefined,
				error: { title: 'Service Unavailable', status: 503, detail: 'Leader only' },
				response: new Response(null, { status: 503 })
			} as never);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: false,
				showMediaServerIntegrations: true,
				onOpenServers
			}
		});

		expect(await screen.findByText('Home Silo')).toBeTruthy();
		expect(screen.getByText('12 requests')).toBeTruthy();
		expect(screen.getByText('4 issues')).toBeTruthy();
		expect(screen.queryByTestId('seerr-integration-panel')).toBeNull();

		const serverToggle = screen.getByTestId('server-integration-toggle');
		expect(serverToggle.getAttribute('aria-expanded')).toBe('false');
		expect(screen.queryByRole('switch', { name: /Enable requests/i })).toBeNull();
		await fireEvent.click(serverToggle);
		expect(serverToggle.getAttribute('aria-expanded')).toBe('true');

		expect(screen.getByText('Auto realtime key')).toBeTruthy();
		expect(screen.queryByRole('switch', { name: /Allow inline triage actions/i })).toBeNull();

		// Toggling Enable requests saves immediately via PUT /api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}
		const reqSwitch = screen.getByRole('switch', { name: /Enable requests/i });
		expect(reqSwitch.getAttribute('aria-checked')).toBe('true');
		await fireEvent.click(reqSwitch);

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith(
				'/api/v1/admin/integrations/servers/{sourceType}/{sourceInstanceId}',
				{
					params: { path: { sourceType: 'silo', sourceInstanceId: 'srv-silo-1' } },
					body: { requestsEnabled: false }
				}
			);
		});
		expect(reqSwitch.getAttribute('aria-checked')).toBe('false');
		expect(toastsStore.items.some((t) => t.title === 'Home Silo requests paused')).toBe(true);

		// Failing toggle on Enable issues rolls back optimistic state and pushes error toast with Retry
		const issuesSwitch = screen.getByRole('switch', { name: /Enable issues/i });
		expect(issuesSwitch.getAttribute('aria-checked')).toBe('true');
		await fireEvent.click(issuesSwitch);

		await waitFor(() => {
			expect(issuesSwitch.getAttribute('aria-checked')).toBe('true');
			expect(
				toastsStore.items.some(
					(t) =>
						t.tone === 'error' &&
						t.detail === 'Leader only' &&
						t.action?.label === 'Retry'
				)
			).toBe(true);
		});
	});

	it('preserves a switch error toast when another switch on the same server card succeeds', async () => {
		const silo = makeServerSource();
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/servers') {
				return {
					data: { servers: [silo] },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: makeSeerrConfig(), response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'PUT')
			.mockResolvedValueOnce({
				data: undefined,
				error: { title: 'Service Unavailable', status: 503, detail: 'Requests write failed' },
				response: new Response(null, { status: 503 })
			} as never)
			.mockResolvedValueOnce({
				data: makeServerSource({
					issuesEnabled: false,
					issuesAccessMode: 'DISABLED'
				}),
				response: new Response(null, { status: 200 })
			} as never);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: false,
				showMediaServerIntegrations: true
			}
		});

		await fireEvent.click(await screen.findByTestId('server-integration-toggle'));
		const reqSwitch = await screen.findByRole('switch', { name: /Enable requests/i });
		const issuesSwitch = screen.getByRole('switch', { name: /Enable issues/i });

		await fireEvent.click(reqSwitch);
		await fireEvent.click(issuesSwitch);

		await waitFor(() => {
			expect(toastsStore.items.some((t) => t.tone === 'error' && t.detail === 'Requests write failed')).toBe(
				true
			);
			expect(toastsStore.items.some((t) => t.tone === 'success' && t.title === 'Home Silo issues paused')).toBe(
				true
			);
		});
	});

	it('preserves hidden env-disabled Seerr feature flag while pausing the only visible feature', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: true,
			mediaRequests: true,
			reportedIssues: false
		};
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/seerr/inbound-webhook') {
				return {
					data: makeSeerrInboundStatus(),
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeSeerrConfig({
					configured: true,
					baseUrl: 'http://seerr.local:5055',
					externalUrl: 'https://requests.example.com',
					showExternalUrlToViewers: true,
					enabled: true,
					requestsEnabled: true,
					issuesEnabled: true,
					hasApiKey: true
				}),
				response: new Response(null, { status: 200 })
			};
		}) as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: makeSeerrConfig({
				configured: true,
				baseUrl: 'http://seerr.local:5055',
				externalUrl: 'https://requests.example.com',
				showExternalUrlToViewers: true,
				enabled: true,
				requestsEnabled: false,
				issuesEnabled: true,
				hasApiKey: true
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(IntegrationsPanel);

		expect(await screen.findByText('Active')).toBeTruthy();
		await fireEvent.click(screen.getByTestId('seerr-integration-toggle'));
		const reqSwitch = await screen.findByRole('switch', { name: /Enable requests/i });
		expect(screen.queryByRole('switch', { name: /Enable issues/i })).toBeNull();

		await fireEvent.click(reqSwitch);

		const viewerSwitch = screen.getByRole('switch', {
			name: /Show.*Open in Seerr.*links to non-admin viewers/i
		}) as HTMLButtonElement;
		expect(viewerSwitch.disabled).toBe(true);
		expect(viewerSwitch.getAttribute('aria-checked')).toBe('false');

		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
				body: {
					baseUrl: 'http://seerr.local:5055',
					apiKey: null,
					enabled: true,
					requestsEnabled: false,
					issuesEnabled: true,
					externalUrl: 'https://requests.example.com',
					showExternalUrlToViewers: true,
					allowTriage: true
				}
			});
			expect(toastsStore.items.some((t) => t.title === 'Seerr paused')).toBe(true);
		});
	});

	it('renders the Seerr inbound webhook setup guide popover with deep link when externalUrl is configured', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/seerr/inbound-webhook') {
				return {
					data: makeSeerrInboundStatus(),
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeSeerrConfig({
					configured: true,
					enabled: true,
					requestsEnabled: true,
					issuesEnabled: true,
					baseUrl: 'http://seerr.local:5055',
					externalUrl: 'https://requests.example.com',
					hasApiKey: true
				}),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: true,
				showMediaServerIntegrations: false,
				onOpenInboundWebhooks: vi.fn()
			}
		});

		expect(await screen.findByText('Active')).toBeTruthy();
		await fireEvent.click(screen.getByTestId('seerr-integration-toggle'));
		const trigger = await screen.findByTestId('seerr-webhook-setup-guide-trigger');
		await fireEvent.click(trigger);

		const popover = await screen.findByTestId('seerr-webhook-setup-guide-popover');
		expect(popover.textContent).toContain('Seerr Instant Sync Webhook');
		const link = within(popover).getByRole('link', {
			name: /Settings → Notifications → Webhook/i
		});
		expect(link.getAttribute('href')).toBe(
			'https://requests.example.com/settings/notifications/webhook'
		);
	});

	it('collapses Silo and Seerr by default, supports Expand all / Collapse all, and auto-expands on beforematch', async () => {
		const silo = makeServerSource();
		vi.spyOn(api, 'GET').mockImplementation((async (path: string) => {
			if (path === '/api/v1/admin/integrations/servers') {
				return {
					data: { servers: [silo] },
					response: new Response(null, { status: 200 })
				};
			}
			if (path === '/api/v1/admin/integrations/seerr/inbound-webhook') {
				return {
					data: makeSeerrInboundStatus(),
					response: new Response(null, { status: 200 })
				};
			}
			return {
				data: makeSeerrConfig({
					configured: true,
					enabled: true,
					requestsEnabled: true,
					issuesEnabled: true,
					baseUrl: 'http://seerr.local:5055',
					hasApiKey: true,
					updatedAtMs: 1_750_000_000_000
				}),
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: true,
				showMediaServerIntegrations: true
			}
		});

		const serverToggle = await screen.findByTestId('server-integration-toggle');
		const seerrToggle = screen.getByTestId('seerr-integration-toggle');
		const toggleAll = screen.getByTestId('integrations-toggle-all');

		expect(serverToggle.getAttribute('aria-expanded')).toBe('false');
		expect(seerrToggle.getAttribute('aria-expanded')).toBe('false');
		expect(toggleAll.getAttribute('aria-expanded')).toBe('false');
		expect(toggleAll.textContent).toContain('Expand all');

		// Expand all opens both Silo and Seerr
		await fireEvent.click(toggleAll);
		expect(serverToggle.getAttribute('aria-expanded')).toBe('true');
		expect(seerrToggle.getAttribute('aria-expanded')).toBe('true');
		expect(toggleAll.getAttribute('aria-expanded')).toBe('true');
		expect(toggleAll.textContent).toContain('Collapse all');

		// Collapsing one card returns the toggle-all control to Expand all
		await fireEvent.click(serverToggle);
		expect(serverToggle.getAttribute('aria-expanded')).toBe('false');
		expect(toggleAll.getAttribute('aria-expanded')).toBe('false');
		expect(toggleAll.textContent).toContain('Expand all');

		// Collapse all via Expand all -> Collapse all
		await fireEvent.click(toggleAll);
		expect(toggleAll.getAttribute('aria-expanded')).toBe('true');
		await fireEvent.click(toggleAll);
		expect(serverToggle.getAttribute('aria-expanded')).toBe('false');
		expect(seerrToggle.getAttribute('aria-expanded')).toBe('false');

		// Browser Find-in-Page `beforematch` on hidden="until-found" expands the matched section
		const seerrPanel = screen.getByTestId('seerr-integration-panel');
		let untilFoundHost: Element | null = null;
		await waitFor(() => {
			untilFoundHost = seerrPanel.querySelector('[hidden="until-found"]');
			expect(untilFoundHost).toBeTruthy();
		});
		untilFoundHost!.dispatchEvent(new Event('beforematch', { bubbles: true }));
		await waitFor(() => {
			expect(seerrToggle.getAttribute('aria-expanded')).toBe('true');
			expect(seerrPanel.querySelector('[hidden="until-found"]')).toBeNull();
		});
	});

	it('surfaces initial Seerr load errors visibly without requiring expansion', async () => {
		vi.spyOn(api, 'GET').mockRejectedValue(
			new MiruApiError(502, { title: 'Bad Gateway', detail: 'Seerr backend unreachable' })
		);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: true,
				showMediaServerIntegrations: false
			}
		});

		const errBanner = await screen.findByTestId('seerr-load-error');
		expect(errBanner.textContent).toContain('Seerr backend unreachable');
		expect(screen.getByTestId('seerr-integration-toggle').getAttribute('aria-expanded')).toBe(
			'false'
		);
		expect(within(errBanner).getByRole('button', { name: 'Retry' })).toBeTruthy();
	});
});
