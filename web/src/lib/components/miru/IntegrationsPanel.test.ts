import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api, MiruApiError } from '$api/client';
import type { SeerrConfigResponse } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { authStore } from '$stores/auth.svelte';
import { testApiKey } from '$testing/testCredentials';
import IntegrationsPanel from './IntegrationsPanel.svelte';

function makeConfig(overrides: Partial<SeerrConfigResponse> = {}): SeerrConfigResponse {
	return {
		configured: false,
		baseUrl: null,
		externalUrl: null,
		showExternalUrlToViewers: false,
		allowTriage: true,
		enabled: false,
		hasApiKey: false,
		encryptionKeyConfigured: true,
		createdAtMs: null,
		updatedAtMs: null,
		cachedRequestCount: 0,
		...overrides
	};
}

describe('IntegrationsPanel', () => {
	beforeEach(() => {
		clearRouteCache();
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
		authStore.principal = null;
	});

	it('renders unconfigured state, validates field-level inputs, tests connection, and saves settings', async () => {
		const onOpenTasks = vi.fn();
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeConfig(),
			response: new Response(null, { status: 200 })
		} as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
			data: { ok: true, version: '2.5.1', message: 'Connected to Seerr v2.5.1' },
			response: new Response(null, { status: 200 })
		} as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: makeConfig({
				configured: true,
				baseUrl: 'http://seerr.local:5055',
				enabled: true,
				hasApiKey: true,
				createdAtMs: 1_750_000_000_000,
				updatedAtMs: 1_750_000_000_000,
				cachedRequestCount: 0
			}),
			response: new Response(null, { status: 200 })
		} as never);

		render(IntegrationsPanel, { props: { onOpenTasks } });

		expect(await screen.findByText('Not configured')).toBeTruthy();

		// Header shortcut jumps to Tasks tab
		await fireEvent.click(screen.getByRole('button', { name: 'Manage schedule in Tasks' }));
		expect(onOpenTasks).toHaveBeenCalledTimes(1);

		// Empty submit marks fields invalid inline instead of submitting
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		const urlInput = screen.getByLabelText('Base URL') as HTMLInputElement;
		const keyInput = screen.getByLabelText('API Key') as HTMLInputElement;
		expect(urlInput.getAttribute('aria-invalid')).toBe('true');
		expect(keyInput.getAttribute('aria-invalid')).toBe('true');
		expect(screen.getByText(/Enter your Seerr base URL/i)).toBeTruthy();
		expect(screen.getByText(/Enter your Seerr API key/i)).toBeTruthy();
		expect(putSpy).not.toHaveBeenCalled();

		// Invalid URL scheme caught client-side
		const seerrApiKey = testApiKey('seerr');
		await fireEvent.input(urlInput, { target: { value: 'seerr.local:5055' } });
		await fireEvent.input(keyInput, { target: { value: seerrApiKey } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		expect(screen.getByText(/must start with http:\/\/ or https:\/\//i)).toBeTruthy();

		// Reveal/hide toggle appears only for typed key
		const revealBtn = screen.getByRole('button', { name: 'Show API key' });
		await fireEvent.click(revealBtn);
		expect(keyInput.type).toBe('text');
		await fireEvent.click(screen.getByRole('button', { name: 'Hide API key' }));
		expect(keyInput.type).toBe('password');

		// Valid URL + Test connection reminds user to save unpersisted settings
		await fireEvent.input(urlInput, { target: { value: 'http://seerr.local:5055' } });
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

		// Save settings
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(screen.getByTestId('seerr-notice').textContent).toContain('Seerr settings saved');
		});
		for (const btn of [
			screen.getByRole('button', { name: /Test Connection/i }),
			screen.getByRole('button', { name: 'Remove Seerr integration' }),
			screen.getByRole('button', { name: 'Save Settings' })
		]) {
			expect(btn.className).toContain('min-h-11');
			expect(btn.className).toContain('md:min-h-0');
		}
		expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
			body: {
				baseUrl: 'http://seerr.local:5055',
				apiKey: seerrApiKey,
				enabled: true,
				externalUrl: null,
				showExternalUrlToViewers: false,
				allowTriage: true
			}
		});
		expect(keyInput.value).toBe('');
		expect(screen.getByText('Enabled')).toBeTruthy();
		expect(screen.getByText('Saved')).toBeTruthy();
	});

	it('updates existing settings without re-entering API key and removes integration with consequence copy', async () => {
		const getSpy = vi
			.spyOn(api, 'GET')
			.mockResolvedValueOnce({
				data: makeConfig({
					configured: true,
					baseUrl: 'http://seerr.local:5055',
					enabled: true,
					hasApiKey: true,
					updatedAtMs: 1_750_000_000_000,
					cachedRequestCount: 42
				}),
				response: new Response(null, { status: 200 })
			} as never)
			.mockResolvedValueOnce({
				data: makeConfig(),
				response: new Response(null, { status: 200 })
			} as never);
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: makeConfig({
				configured: true,
				baseUrl: 'https://requests.example.com',
				enabled: true,
				hasApiKey: true,
				updatedAtMs: 1_750_000_100_000,
				cachedRequestCount: 42
			}),
			response: new Response(null, { status: 200 })
		} as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValue({
			data: undefined,
			response: new Response(null, { status: 204 })
		} as never);

		render(IntegrationsPanel);

		expect(await screen.findByText('42 cached requests')).toBeTruthy();
		const urlInput = screen.getByLabelText('Base URL') as HTMLInputElement;
		expect(urlInput.value).toBe('http://seerr.local:5055');

		// Change URL without typing a new API key -> shows unsaved tag and sends apiKey: null
		await fireEvent.input(urlInput, { target: { value: 'https://requests.example.com' } });
		expect(screen.getByText('Unsaved changes')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
				body: {
					baseUrl: 'https://requests.example.com',
					apiKey: null,
					enabled: true,
					externalUrl: null,
					showExternalUrlToViewers: false,
					allowTriage: true
				}
			});
		});

		// Remove integration via Tier-1 Cancel / Remove popover (Seerr instance is untouched)
		await fireEvent.click(screen.getByRole('button', { name: 'Remove Seerr integration' }));
		expect(await screen.findByText(/clears 42 cached requests from Miru/i)).toBeTruthy();
		await fireEvent.click(screen.getByRole('button', { name: 'Remove Seerr' }));

		await waitFor(
			() => {
				expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/integrations/seerr', {
					params: { query: { clearCache: true } }
				});
			},
			{ timeout: 2500 }
		);
		await waitFor(() => {
			expect(screen.getByTestId('seerr-notice').textContent).toContain(
				'Seerr integration removed and cached requests cleared.'
			);
		});
		expect(getSpy).toHaveBeenCalledTimes(2);
	});

	it('shows recovery state on initial load failure without rendering an unhydrated form', async () => {
		vi.spyOn(api, 'GET').mockRejectedValue(
			new MiruApiError(500, {
				title: 'Internal Server Error',
				detail: 'Database unavailable'
			})
		);

		render(IntegrationsPanel);

		expect(await screen.findByText("Couldn't load Seerr settings")).toBeTruthy();
		expect(screen.getByText('Database unavailable')).toBeTruthy();
		expect(screen.queryByRole('button', { name: 'Save Settings' })).toBeNull();
	});

	it('shows encryption key warning and surfaces API test errors cleanly', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeConfig({ encryptionKeyConfigured: false }),
			response: new Response(null, { status: 200 })
		} as never);
		vi.spyOn(api, 'POST').mockRejectedValue(
			new MiruApiError(502, {
				type: 'https://miru.hononeko.app/errors/upstream-auth',
				title: 'Bad Gateway',
				status: 502,
				detail: 'Seerr rejected the provided API key (HTTP 401)'
			})
		);

		render(IntegrationsPanel);

		expect(await screen.findByTestId('seerr-encryption-key-warning')).toBeTruthy();
		const saveBtn = screen.getByRole('button', { name: 'Save Settings' }) as HTMLButtonElement;
		expect(saveBtn.disabled).toBe(true);

		await fireEvent.input(screen.getByLabelText('Base URL'), { target: { value: 'http://seerr.local:5055' } });
		await fireEvent.input(screen.getByLabelText('API Key'), { target: { value: testApiKey('seerr') } });
		await fireEvent.click(screen.getByRole('button', { name: /Test Connection/i }));

		await waitFor(() => {
			expect(screen.getByTestId('seerr-form-error').textContent).toContain(
				'Seerr rejected the provided API key (HTTP 401)'
			);
		});
	});

	it('manages optional externalUrl and viewer-visibility switch with validation and reset-on-clear', async () => {
		vi.spyOn(api, 'GET').mockResolvedValue({
			data: makeConfig({
				configured: true,
				baseUrl: 'http://seerr-internal:5055',
				externalUrl: null,
				showExternalUrlToViewers: false,
				enabled: true,
				hasApiKey: true,
				updatedAtMs: 1_750_000_000_000,
				cachedRequestCount: 5
			}),
			response: new Response(null, { status: 200 })
		} as never);
		const putSpy = vi
			.spyOn(api, 'PUT')
			.mockResolvedValueOnce({
				data: makeConfig({
					configured: true,
					baseUrl: 'http://seerr-internal:5055',
					externalUrl: 'https://requests.example.com',
					showExternalUrlToViewers: true,
					enabled: true,
					hasApiKey: true,
					updatedAtMs: 1_750_000_100_000,
					cachedRequestCount: 5
				}),
				response: new Response(null, { status: 200 })
			} as never)
			.mockResolvedValueOnce({
				data: makeConfig({
					configured: true,
					baseUrl: 'http://seerr-internal:5055',
					externalUrl: null,
					showExternalUrlToViewers: false,
					enabled: true,
					hasApiKey: true,
					updatedAtMs: 1_750_000_200_000,
					cachedRequestCount: 5
				}),
				response: new Response(null, { status: 200 })
			} as never);

		render(IntegrationsPanel);

		const extInput = (await screen.findByLabelText(/External URL/i)) as HTMLInputElement;
		const viewerSwitch = screen.getByRole('switch', {
			name: /Show “Open in Seerr” links to non-admin viewers/i
		}) as HTMLButtonElement;

		// Switch starts disabled and unchecked when externalUrl is empty
		expect(viewerSwitch.disabled).toBe(true);
		expect(viewerSwitch.getAttribute('aria-checked')).toBe('false');
		expect(screen.getByText(/Enable only if all Miru viewers have access to Seerr/i)).toBeTruthy();

		// Invalid externalUrl with query string is rejected client-side
		await fireEvent.input(extInput, { target: { value: 'https://requests.example.com?foo=bar' } });
		expect(viewerSwitch.disabled).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		expect(extInput.getAttribute('aria-invalid')).toBe('true');
		expect(screen.getByText(/must not contain a query string or fragment/i)).toBeTruthy();
		expect(putSpy).not.toHaveBeenCalled();

		// Enter valid externalUrl and enable viewer switch -> saves without re-entering API key
		await fireEvent.input(extInput, { target: { value: 'https://requests.example.com' } });
		await fireEvent.click(viewerSwitch);
		expect(viewerSwitch.getAttribute('aria-checked')).toBe('true');
		expect(screen.getByText('Unsaved changes')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenNthCalledWith(1, '/api/v1/admin/integrations/seerr', {
				body: {
					baseUrl: 'http://seerr-internal:5055',
					apiKey: null,
					enabled: true,
					externalUrl: 'https://requests.example.com',
					showExternalUrlToViewers: true,
					allowTriage: true
				}
			});
		});

		// Clearing externalUrl resets & disables viewer switch and persists nulls/false
		await fireEvent.input(extInput, { target: { value: '' } });
		expect(viewerSwitch.disabled).toBe(true);
		expect(viewerSwitch.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));
		await waitFor(() => {
			expect(putSpy).toHaveBeenNthCalledWith(2, '/api/v1/admin/integrations/seerr', {
				body: {
					baseUrl: 'http://seerr-internal:5055',
					apiKey: null,
					enabled: true,
					externalUrl: null,
					showExternalUrlToViewers: false,
					allowTriage: true
				}
			});
		});
	});

	it('renders media server requests card with auto realtime key badge and updates per-source toggles', async () => {
		const onOpenServers = vi.fn();
		vi.spyOn(api, 'GET').mockImplementation(async (path: string) => {
			if (path === '/api/v1/admin/requests/config') {
				return {
					data: {
						sources: [
							{
								sourceType: 'silo',
								sourceInstanceId: 'srv-silo-1',
								displayName: 'Home Silo',
								serverId: 'srv-silo-1',
								syncEnabled: true,
								allowTriage: true,
								showExternalUrlToViewers: false,
								hasExternalUrl: true,
								externalUrl: 'https://silo.example.com/admin/requests',
								requestsEnabled: true,
								accessMode: 'FULL',
								effectiveDecisions: ['approve', 'cancel', 'decline', 'retry'],
								supportedDecisions: ['approve', 'cancel', 'decline', 'retry'],
								cachedRequestCount: 12,
								lastSyncedAtMs: 1_750_000_000_000,
								lastError: null,
								updatedAtMs: null,
								usesManagedRealtimeKey: true
							}
						]
					},
					response: new Response(null, { status: 200 })
				} as never;
			}
			return {
				data: makeConfig(),
				response: new Response(null, { status: 200 })
			} as never;
		});
		const putSpy = vi.spyOn(api, 'PUT').mockResolvedValue({
			data: {
				sourceType: 'silo',
				sourceInstanceId: 'srv-silo-1',
				displayName: 'Home Silo',
				serverId: 'srv-silo-1',
				syncEnabled: true,
				allowTriage: false,
				showExternalUrlToViewers: false,
				hasExternalUrl: true,
				externalUrl: 'https://silo.example.com/admin/requests',
				requestsEnabled: true,
				accessMode: 'READ_ONLY',
				effectiveDecisions: [],
				supportedDecisions: ['approve', 'cancel', 'decline', 'retry'],
				cachedRequestCount: 12,
				lastSyncedAtMs: 1_750_000_000_000,
				lastError: null,
				updatedAtMs: 1_750_000_100_000,
				usesManagedRealtimeKey: true
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: false,
				showMediaServerRequests: true,
				onOpenServers
			}
		});

		expect(await screen.findByText('Home Silo')).toBeTruthy();
		expect(screen.getByText('Auto realtime key')).toBeTruthy();
		expect(screen.getByText('12 cached requests')).toBeTruthy();
		expect(screen.queryByTestId('seerr-integration-panel')).toBeNull();

		const saveBtn = screen.getByRole('button', { name: 'Save Settings' }) as HTMLButtonElement;
		expect(saveBtn.disabled).toBe(true);

		const triageSwitch = screen.getByRole('switch', { name: /Allow inline triage actions/i });
		await fireEvent.click(triageSwitch);
		expect(putSpy).not.toHaveBeenCalled();
		expect(screen.getByText('Unsaved changes')).toBeTruthy();
		expect(saveBtn.disabled).toBe(false);

		await fireEvent.click(saveBtn);

		await waitFor(() => {
			expect(putSpy).toHaveBeenCalledWith(
				'/api/v1/admin/requests/config/{sourceType}/{sourceInstanceId}',
				{
					params: { path: { sourceType: 'silo', sourceInstanceId: 'srv-silo-1' } },
					body: {
						syncEnabled: true,
						allowTriage: false,
						showExternalUrlToViewers: false
					}
				}
			);
		});
		expect(await screen.findByTestId('media-server-requests-notice')).toBeTruthy();
		expect(screen.getByText('Read-only')).toBeTruthy();
		expect(screen.queryByText('Unsaved changes')).toBeNull();
	});

	it('preserves unsaved draft on PUT failure with Discard option and renders error banner when sync fails', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/requests/config') {
				return {
					data: {
						sources: [
							{
								sourceType: 'silo',
								sourceInstanceId: 'srv-silo-1',
								displayName: 'Home Silo',
								serverId: 'srv-silo-1',
								syncEnabled: true,
								allowTriage: true,
								showExternalUrlToViewers: false,
								hasExternalUrl: true,
								externalUrl: 'https://silo.example.com/admin/requests',
								requestsEnabled: true,
								accessMode: 'FULL',
								effectiveDecisions: ['approve', 'cancel', 'decline', 'retry'],
								supportedDecisions: ['approve', 'cancel', 'decline', 'retry'],
								cachedRequestCount: 5,
								lastSyncedAtMs: 1_750_000_000_000,
								lastError: null,
								updatedAtMs: null,
								usesManagedRealtimeKey: false
							}
						]
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: makeConfig(), response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'PUT').mockResolvedValue({
			data: undefined,
			error: { title: 'Service Unavailable', status: 503, detail: 'Leader only' },
			response: new Response(null, { status: 503 })
		} as never);

		vi.spyOn(api, 'POST').mockResolvedValue({
			data: {
				syncedCount: 0,
				matchedMediaCount: 0,
				matchedUserCount: 0,
				prunedCount: 0,
				pagesFetched: 0,
				sourcesAttempted: 1,
				sourcesSucceeded: 0,
				sourcesFailed: 1,
				skippedReason: null,
				summary: 'Silo sync failed',
				sources: []
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(IntegrationsPanel, {
			props: {
				seerrIntegrationEnabled: false,
				showMediaServerRequests: true
			}
		});

		expect(await screen.findByText('Home Silo')).toBeTruthy();
		const syncSwitch = screen.getByRole('switch', { name: /Sync requests/i });
		expect(syncSwitch.getAttribute('aria-checked')).toBe('true');

		await fireEvent.click(syncSwitch);
		expect(syncSwitch.getAttribute('aria-checked')).toBe('false');
		await fireEvent.click(screen.getByRole('button', { name: 'Save Settings' }));

		await waitFor(() => {
			expect(screen.getByTestId('media-server-requests-error').textContent).toContain('Leader only');
			// Draft stays false so user can retry or explicitly discard
			expect(syncSwitch.getAttribute('aria-checked')).toBe('false');
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Discard changes' }));
		expect(syncSwitch.getAttribute('aria-checked')).toBe('true');
		await waitFor(() => {
			expect(screen.queryByTestId('media-server-requests-error')).toBeNull();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Sync now' }));
		await waitFor(() => {
			expect(screen.getByTestId('media-requests-sync-error').textContent).toContain('Silo sync failed');
			expect(screen.queryByTestId('media-requests-sync-notice')).toBeNull();
		});
	});

	it('isolates per-source drafts and saves across multiple media server request sources', async () => {
		const sourceA = {
			sourceType: 'silo',
			sourceInstanceId: 'srv-a',
			displayName: 'Silo A',
			serverId: 'srv-a',
			syncEnabled: true,
			allowTriage: true,
			showExternalUrlToViewers: false,
			hasExternalUrl: false,
			externalUrl: null,
			requestsEnabled: true,
			accessMode: 'FULL' as const,
			effectiveDecisions: ['approve', 'decline', 'retry', 'cancel'] as const,
			supportedDecisions: ['approve', 'decline', 'retry', 'cancel'] as const,
			cachedRequestCount: 2,
			lastSyncedAtMs: 1_750_000_000_000,
			lastError: null,
			updatedAtMs: null,
			usesManagedRealtimeKey: false
		};
		const sourceB = {
			...sourceA,
			sourceInstanceId: 'srv-b',
			displayName: 'Silo B',
			serverId: 'srv-b'
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/requests/config') {
				return {
					data: { sources: [sourceA, sourceB] },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: makeConfig(), response: new Response(null, { status: 200 }) };
		}) as never);

		let rejectB!: (value: unknown) => void;
		vi.spyOn(api, 'PUT').mockImplementation((async (_url: string, opts?: { params?: { path?: { sourceInstanceId?: string } } }) => {
			const id = opts?.params?.path?.sourceInstanceId;
			if (id === 'srv-a') {
				return {
					data: { ...sourceA, syncEnabled: false, accessMode: 'DISABLED', effectiveDecisions: [] },
					response: new Response(null, { status: 200 })
				};
			}
			return new Promise((resolve) => {
				rejectB = resolve;
			});
		}) as never);

		render(IntegrationsPanel, {
			props: { seerrIntegrationEnabled: false, showMediaServerRequests: true }
		});

		expect(await screen.findByText('Silo A')).toBeTruthy();
		const syncSwitches = screen.getAllByRole('switch', { name: /Sync requests/i });
		const saveButtons = screen.getAllByRole('button', { name: 'Save Settings' });
		expect(syncSwitches).toHaveLength(2);
		expect(saveButtons).toHaveLength(2);

		await fireEvent.click(syncSwitches[1]);
		await fireEvent.click(saveButtons[1]);
		await fireEvent.click(syncSwitches[0]);
		await fireEvent.click(saveButtons[0]);

		await waitFor(() => {
			expect(syncSwitches[0].getAttribute('aria-checked')).toBe('false');
			expect((saveButtons[0] as HTMLButtonElement).disabled).toBe(true);
		});

		rejectB({
			data: undefined,
			error: { title: 'Error', status: 500, detail: 'Silo B failed' },
			response: new Response(null, { status: 500 })
		});

		await waitFor(() => {
			expect(screen.getByTestId('media-server-requests-error').textContent).toContain('Silo B failed');
			// Source A stayed cleanly saved; Source B retained its unsaved draft so admin can retry
			expect(syncSwitches[0].getAttribute('aria-checked')).toBe('false');
			expect((saveButtons[0] as HTMLButtonElement).disabled).toBe(true);
			expect((saveButtons[1] as HTMLButtonElement).disabled).toBe(false);
		});
	});
});
