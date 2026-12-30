import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import { testWebhookSecret } from '$testing/testCredentials';
import type { WebhookDeliveryDto, WebhookTargetDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import WebhooksPanel from './WebhooksPanel.svelte';

function makeServers() {
	return [
		{ id: 'srv-plex', name: 'Homelab Plex', serverType: 'plex', configured: true },
		{ id: 'srv-jf', name: 'Studio Jellyfin', serverType: 'jellyfin', configured: true }
	];
}

function makeTargets(): WebhookTargetDto[] {
	return [
		{
			id: 'wh-1',
			name: 'Media Notifier',
			url: 'http://media-webhook-notifier.media.svc.cluster.local:8080/events?***',
			enabled: true,
			subscribedEvents: ['transcode.started', 'stream.terminated'],
			hasSigningSecret: true,
			authHeaderName: 'Authorization',
			hasAuthHeader: true,
			cooldownSeconds: 60,
			concurrentStreamThreshold: 3,
			bufferingSpikeThreshold: 3,
			bufferingWindowSeconds: 120,
			transcode4kOnly: true,
			transcodeSwOnly: false,
			bandwidthThresholdMbps: 50,
			bandwidthWanOnly: true,
			staleMediaUnwatchedDays: 180,
			serverScope: 'ALL',
			serverIds: [],
			createdAtMs: 1_700_000_000_000,
			updatedAtMs: 1_700_000_000_000
		}
	];
}

function makeDeliveries(): WebhookDeliveryDto[] {
	return [
		{
			id: 'del-1',
			targetId: 'wh-1',
			targetName: 'Media Notifier',
			eventId: 'evt-1',
			eventType: 'transcode.started',
			status: 'DELIVERED',
			attemptCount: 1,
			httpStatus: 200,
			durationMs: 28,
			errorMessage: null,
			createdAtMs: 1_700_000_100_000,
			completedAtMs: 1_700_000_100_028
		},
		{
			id: 'del-2',
			targetId: 'wh-1',
			targetName: 'Media Notifier',
			eventId: 'evt-2',
			eventType: 'server.unreachable',
			status: 'FAILED',
			attemptCount: 3,
			httpStatus: 502,
			durationMs: 140,
			errorMessage: 'HTTP 502: bad gateway from upstream receiver',
			createdAtMs: 1_700_000_050_000,
			completedAtMs: 1_700_000_058_000
		}
	];
}

describe('WebhooksPanel', () => {
	beforeEach(() => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: makeTargets(), encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: makeDeliveries(), totalCount: 2, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/servers') {
				return {
					data: { servers: makeServers() },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);
	});

	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('renders configured targets with badges, redacted URLs, single primary row action, and expandable failed delivery errors', async () => {
		render(WebhooksPanel);

		await waitFor(() => {
			expect(screen.getAllByText('Media Notifier').length).toBeGreaterThanOrEqual(1);
		});

		expect(
			screen.getByText('http://media-webhook-notifier.media.svc.cluster.local:8080/events?***')
		).toBeTruthy();
		expect(screen.getByText('Enabled')).toBeTruthy();
		expect(screen.getByText('Signed')).toBeTruthy();
		expect(screen.getByText('Auth header: Authorization')).toBeTruthy();
		expect(screen.getByText('4K only')).toBeTruthy();
		// Unsubscribed thresholds are hidden on the webhook card
		expect(screen.queryByText(/Concurrent > 3/i)).toBeNull();
		expect(screen.queryByText(/Buffering >/i)).toBeNull();
		expect(screen.getAllByText('Delivered').length).toBeGreaterThanOrEqual(2);
		expect(screen.getAllByText('Failed').length).toBeGreaterThanOrEqual(2);
		expect(screen.getByText('HTTP 200')).toBeTruthy();
		expect(screen.getByText('28ms')).toBeTruthy();

		// Only Edit + overflow menu are visible on the target row
		expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy();
		expect(screen.getByRole('button', { name: 'More actions for Media Notifier' })).toBeTruthy();
		expect(screen.queryByRole('button', { name: /Send Test/i })).toBeNull();
		expect(screen.queryByRole('button', { name: /^Disable$/i })).toBeNull();
		expect(screen.queryByRole('button', { name: /^Delete$/i })).toBeNull();

		// Error details are hidden until expanded
		expect(screen.queryByText('HTTP 502: bad gateway from upstream receiver')).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: /Error details/i }));
		expect(screen.getByText('HTTP 502: bad gateway from upstream receiver')).toBeTruthy();
	});

	it('creates a new webhook target through the 3-step composer', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				id: 'wh-2',
				name: 'Alert Receiver',
				url: 'http://192.168.1.50:9000/hook',
				enabled: true,
				subscribedEvents: [
					'transcode.started',
					'stream.concurrent_limit',
					'stream.buffering_spike',
					'bandwidth.threshold',
					'stream.terminated',
					'guardrail.warned'
				],
				hasSigningSecret: true,
				authHeaderName: null,
				hasAuthHeader: false,
				cooldownSeconds: 60,
				concurrentStreamThreshold: 3,
				bufferingSpikeThreshold: 3,
				bufferingWindowSeconds: 120,
				transcode4kOnly: false,
				transcodeSwOnly: false,
				bandwidthThresholdMbps: 50,
				bandwidthWanOnly: true,
				staleMediaUnwatchedDays: 180,
				serverScope: 'ALL',
				serverIds: [],
				createdAtMs: Date.now(),
				updatedAtMs: Date.now()
			},
			response: new Response(null, { status: 201 })
		} as never);

		render(WebhooksPanel);
		await waitFor(() => expect(screen.getByRole('button', { name: /Add Outbound Webhook/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy()
		);

		// Step 1: Destination (Enabled uses role="switch")
		const enabledSwitch = screen.getByRole('switch', { name: /Enabled/i });
		expect(enabledSwitch.getAttribute('aria-checked')).toBe('true');
		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Alert Receiver' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/hook' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		// Step 2: Events (starts from scratch; Quick pick toggles composable bundles)
		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());
		const streamAlertsPick = screen.getByRole('button', { name: /Stream Alerts/i });
		expect(streamAlertsPick.getAttribute('aria-pressed')).toBe('false');
		await fireEvent.click(streamAlertsPick);
		expect(streamAlertsPick.getAttribute('aria-pressed')).toBe('true');
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		// Step 3: Delivery & Auth
		await waitFor(() =>
			expect(screen.getByRole('button', { name: /Authentication & Signing/i })).toBeTruthy()
		);
		await fireEvent.click(screen.getByRole('button', { name: /Authentication & Signing/i }));
		const signingSecret = testWebhookSecret();
		await fireEvent.input(screen.getByLabelText(/HMAC Signing Secret/i), {
			target: { value: signingSecret }
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks', {
				body: expect.objectContaining({
					name: 'Alert Receiver',
					url: 'http://192.168.1.50:9000/hook',
					signingSecret,
					enabled: true
				})
			});
			expect(screen.getByRole('heading', { name: 'Alert Receiver' })).toBeTruthy();
			expect(screen.getByRole('status').textContent).toContain('Created webhook “Alert Receiver”.');
		});
	});

	it('sends a test delivery and displays inline outcome feedback', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				id: 'del-test',
				targetId: 'wh-1',
				targetName: 'Media Notifier',
				eventId: 'evt-test',
				eventType: 'webhook.test',
				status: 'DELIVERED',
				attemptCount: 1,
				httpStatus: 204,
				durationMs: 19,
				errorMessage: null,
				createdAtMs: Date.now(),
				completedAtMs: Date.now()
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(WebhooksPanel);
		await waitFor(() =>
			expect(screen.getByRole('button', { name: 'More actions for Media Notifier' })).toBeTruthy()
		);

		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: /Send Test/i }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/{id}/test', {
				params: { path: { id: 'wh-1' } }
			});
			expect(screen.getByText('Test Delivered')).toBeTruthy();
			expect(screen.getByText('HTTP 204')).toBeTruthy();
		});

		const feedback = screen.getByText('Test Delivered').closest('[role="status"]')!;
		expect(feedback.className).toContain('text-success');
		expect(feedback.className).not.toContain('text-danger');
	});

	it('marks a failed test delivery as a failure', async () => {
		vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				id: 'del-test',
				targetId: 'wh-1',
				targetName: 'Media Notifier',
				eventId: 'evt-test',
				eventType: 'webhook.test',
				status: 'FAILED',
				attemptCount: 1,
				httpStatus: 503,
				durationMs: 19,
				errorMessage: 'Receiver is down',
				createdAtMs: Date.now(),
				completedAtMs: Date.now()
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(WebhooksPanel);
		await waitFor(() =>
			expect(screen.getByRole('button', { name: 'More actions for Media Notifier' })).toBeTruthy()
		);
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: /Send Test/i }));
		await waitFor(() => expect(screen.getByText('Test Failed')).toBeTruthy());

		const feedback = screen.getByText('Test Failed').closest('[role="status"]')!;
		expect(feedback.className).toContain('text-danger');
		expect(feedback.className).not.toContain('text-success');
		expect(feedback.textContent).toContain('HTTP 503');
		expect(feedback.textContent).toContain('Receiver is down');
	});

	it('edits an existing target without clobbering redacted URL and deletes with confirmation', async () => {
		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValueOnce({
			data: {
				...makeTargets()[0],
				name: 'Media Notifier Updated',
				hasSigningSecret: false
			},
			response: new Response(null, { status: 200 })
		} as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(WebhooksPanel);
		await waitFor(() => expect(screen.getByRole('button', { name: /Edit/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /Edit/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook/i })).toBeTruthy()
		);

		// Compact 3-tab Edit: switch to Destination to edit Target Name, then Delivery & Auth to clear secret
		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Destination' }));
		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Media Notifier Updated' }
		});
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Delivery & Auth' }));
		await fireEvent.click(screen.getByLabelText('Clear existing signing secret'));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/{id}', {
				params: { path: { id: 'wh-1' } },
				body: expect.objectContaining({
					name: 'Media Notifier Updated',
					url: null,
					clearSigningSecret: true
				})
			});
			expect(screen.getByRole('heading', { name: 'Media Notifier Updated' })).toBeTruthy();
			expect(screen.getByRole('status').textContent).toContain('Saved changes to “Media Notifier Updated”.');
		});

		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier Updated' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Delete' }));
		const confirmation = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Delete webhook “Media Notifier Updated”?' })
		);
		expect(confirmation.className).toContain('miru-popover');
		expect(confirmation.textContent).toContain('its delivery log is deleted with it');
		expect(within(confirmation).getByRole('button', { name: 'Cancel' })).toBeTruthy();
		expect(deleteSpy).not.toHaveBeenCalled();
		await fireEvent.pointerDown(within(confirmation).getByRole('button', { name: 'Hold to delete webhook' }), {
			button: 0,
			pointerType: 'mouse',
			pointerId: 1
		});

		await waitFor(
			() => {
				expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/{id}', {
					params: { path: { id: 'wh-1' } }
				});
				expect(screen.getByText('No webhooks yet')).toBeTruthy();
			},
			{ timeout: 2500 }
		);
	});

	it('allows subscribing to playback.watched and displays it in the delivery log', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: makeTargets(), encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: {
						items: [
							...makeDeliveries(),
							{
								id: 'del-3',
								targetId: 'wh-1',
								targetName: 'Media Notifier',
								eventId: 'evt-3',
								eventType: 'playback.watched',
								status: 'DELIVERED',
								attemptCount: 1,
								httpStatus: 200,
								durationMs: 14,
								errorMessage: null,
								createdAtMs: 1_700_000_200_000,
								completedAtMs: 1_700_000_200_014
							}
						],
						totalCount: 3,
						limit: 20,
						offset: 0
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				...makeTargets()[0],
				id: 'wh-watched',
				name: 'Watched Receiver',
				subscribedEvents: ['transcode.started', 'stream.terminated', 'playback.watched']
			},
			response: new Response(null, { status: 201 })
		} as never);

		render(WebhooksPanel);

		await waitFor(() => {
			expect(screen.getByText('playback.watched')).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Watched Receiver' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/watched' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		// Filter to Playback Lifecycle in the event picker; pressing Enter in search does NOT submit or advance
		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());
		const searchInput = screen.getByLabelText('Search webhook events');
		await fireEvent.input(searchInput, {
			target: { value: 'playback.watched' }
		});
		const enterEvent = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true });
		searchInput.dispatchEvent(enterEvent);
		expect(enterEvent.defaultPrevented).toBe(true);
		expect(screen.getByLabelText('Search webhook events')).toBeTruthy();
		expect(postSpy).not.toHaveBeenCalled();

		await fireEvent.click(screen.getByLabelText(/Playback Watched/i));
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks', {
				body: expect.objectContaining({
					name: 'Watched Receiver',
					subscribedEvents: expect.arrayContaining(['playback.watched'])
				})
			});
		});
	});

	it('displays server scope chips including removed-server warning and supports creating/editing server-scoped targets', async () => {
		const scopedTargets: WebhookTargetDto[] = [
			makeTargets()[0],
			{
				...makeTargets()[0],
				id: 'wh-jf',
				name: 'Jellyfin Alerts',
				serverScope: 'SELECTED',
				serverIds: ['srv-jf']
			},
			{
				...makeTargets()[0],
				id: 'wh-removed',
				name: 'Orphaned Target',
				serverScope: 'SELECTED',
				serverIds: []
			}
		];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: scopedTargets, encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				...makeTargets()[0],
				id: 'wh-new-scoped',
				name: 'Plex Only Alerts',
				url: 'http://192.168.1.50:9000/plex',
				serverScope: 'SELECTED',
				serverIds: ['srv-plex']
			},
			response: new Response(null, { status: 201 })
		} as never);

		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValueOnce({
			data: {
				...scopedTargets[1],
				serverScope: 'ALL',
				serverIds: []
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(WebhooksPanel, { props: { servers: makeServers() } });

		await waitFor(() => {
			expect(screen.getByText('All servers')).toBeTruthy();
			expect(screen.getByText('Studio Jellyfin')).toBeTruthy();
			expect(screen.getByText('No servers (removed)')).toBeTruthy();
		});

		// Create a SELECTED target: validates non-empty selection first
		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Plex Only Alerts' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/plex' }
		});

		const scopeGroup = screen.getByRole('radiogroup', { name: 'Webhook server scope' });
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'Selected servers' }));
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Select at least one media server');
		});
		expect(postSpy).not.toHaveBeenCalled();

		const serverGroup = screen.getByRole('group', { name: 'Media servers' });
		expect(within(serverGroup).queryAllByRole('checkbox')).toHaveLength(0);
		const plexCard = within(serverGroup).getByRole('button', { name: /Homelab Plex/i });
		expect(plexCard.getAttribute('aria-pressed')).toBe('false');
		await fireEvent.click(plexCard);
		expect(plexCard.getAttribute('aria-pressed')).toBe('true');
		await fireEvent.click(plexCard);
		expect(plexCard.getAttribute('aria-pressed')).toBe('false');
		await fireEvent.click(plexCard);
		expect(plexCard.getAttribute('aria-pressed')).toBe('true');
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: /Stream Alerts/i }));
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks', {
				body: expect.objectContaining({
					name: 'Plex Only Alerts',
					serverScope: 'SELECTED',
					serverIds: ['srv-plex']
				})
			});
		});

		// Edit Jellyfin Alerts back to All servers via Destination tab
		const editButtons = screen.getAllByRole('button', { name: /^Edit$/i });
		await fireEvent.click(editButtons[1]);
		await waitFor(() => expect(screen.getByRole('heading', { name: /Edit Webhook · Jellyfin Alerts/i })).toBeTruthy());

		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Destination' }));
		const editScopeGroup = screen.getByRole('radiogroup', { name: 'Webhook server scope' });
		await fireEvent.click(within(editScopeGroup).getByRole('radio', { name: 'All servers' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/{id}', {
				params: { path: { id: 'wh-jf' } },
				body: expect.objectContaining({
					serverScope: 'ALL',
					serverIds: []
				})
			});
		});
	});

	it('renders grouped webhook events and submits software-transcode and bandwidth filter settings', async () => {
		const bwTarget: WebhookTargetDto = {
			...makeTargets()[0],
			id: 'wh-bw',
			name: 'Ops Monitor',
			subscribedEvents: ['transcode.started', 'bandwidth.threshold', 'library.item_added'],
			transcodeSwOnly: true,
			bandwidthThresholdMbps: 80,
			bandwidthWanOnly: false
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: [bwTarget], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				...bwTarget,
				id: 'wh-new-ops',
				name: 'HA Automations',
				subscribedEvents: [
					'transcode.started',
					'stream.terminated',
					'playback.started',
					'playback.stopped',
					'playback.paused',
					'playback.resumed',
					'playback.watched',
					'bandwidth.threshold'
				],
				transcodeSwOnly: true,
				bandwidthThresholdMbps: 120,
				bandwidthWanOnly: true
			},
			response: new Response(null, { status: 201 })
		} as never);

		render(WebhooksPanel, { props: { servers: makeServers() } });

		await waitFor(() => {
			expect(screen.getByText('SW only')).toBeTruthy();
			expect(screen.getByText('Total > 80 Mbps')).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'HA Automations' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/ha' }
		});
		// Step 2 starts from scratch automatically, so inline threshold controls start hidden
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());

		// Inline thresholds are hidden while their events are unchecked
		expect(screen.queryByLabelText(/Software Transcodes Only/i)).toBeNull();
		expect(screen.queryByLabelText(/Bandwidth Limit \(Mbps\)/i)).toBeNull();

		// Select all events in Playback Lifecycle via the desktop category nav
		const categoryNav = screen.getAllByRole('navigation', { name: 'Webhook event categories' })[1];
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Playback Lifecycle/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Select all' }));

		// Switch to Streams & Bandwidth, check Transcode Started and Bandwidth Threshold to reveal inline rules
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Streams & Bandwidth/i }));
		await fireEvent.click(screen.getByLabelText(/Transcode Started/i));
		await fireEvent.click(screen.getByLabelText(/Software Transcodes Only/i));
		await fireEvent.click(screen.getByLabelText(/Bandwidth Threshold/i));
		await fireEvent.input(screen.getByLabelText(/Bandwidth Limit \(Mbps\)/i), {
			target: { value: '120' }
		});

		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks', {
				body: expect.objectContaining({
					name: 'HA Automations',
					transcodeSwOnly: true,
					bandwidthThresholdMbps: 120,
					bandwidthWanOnly: true,
					subscribedEvents: expect.arrayContaining([
						'playback.started',
						'playback.stopped',
						'playback.paused',
						'playback.resumed',
						'playback.watched',
						'bandwidth.threshold'
					])
				})
			});
		});
	});

	it('animates newly arrived and in-place updated deliveries on Refresh and Send Test without false positives', async () => {
		const retryingDelivery: WebhookDeliveryDto = {
			...makeDeliveries()[0],
			id: 'del-retry',
			eventType: 'stream.buffering_spike',
			status: 'RETRYING',
			attemptCount: 1,
			httpStatus: 503,
			durationMs: 90,
			errorMessage: 'Transient upstream error'
		};
		const existingPage1 = [retryingDelivery, makeDeliveries()[1]];
		const page2Delivery: WebhookDeliveryDto = {
			...makeDeliveries()[0],
			id: 'del-21',
			eventType: 'playback.started'
		};

		let page1Deliveries = [...existingPage1];
		let totalCount = 25;

		vi.spyOn(api, 'GET').mockImplementation((async (
			url: string,
			opts?: { params?: { query?: { status?: string; targetId?: string; offset?: number } } }
		) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: makeTargets(), encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				const offset = opts?.params?.query?.offset ?? 0;
				const status = opts?.params?.query?.status;
				const items =
					offset >= 20
						? [page2Delivery]
						: status
							? page1Deliveries.filter((d) => d.status === status)
							: page1Deliveries;
				return {
					data: { items, totalCount, limit: 20, offset },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/servers') {
				return { data: { servers: makeServers() }, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const testDeliveryFromPage1: WebhookDeliveryDto = {
			...makeDeliveries()[0],
			id: 'del-test-p1',
			eventType: 'webhook.test',
			status: 'DELIVERED',
			attemptCount: 1,
			httpStatus: 204,
			durationMs: 11
		};
		const testDeliveryFromPage2: WebhookDeliveryDto = {
			...makeDeliveries()[0],
			id: 'del-test-p2',
			eventType: 'webhook.test',
			status: 'DELIVERED',
			attemptCount: 1,
			httpStatus: 204,
			durationMs: 12
		};
		let testCallCount = 0;

		vi.spyOn(api, 'POST').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks/{id}/test') {
				testCallCount += 1;
				const created = testCallCount === 1 ? testDeliveryFromPage1 : testDeliveryFromPage2;
				page1Deliveries = [created, ...page1Deliveries];
				totalCount += 1;
				return { data: created, response: new Response(null, { status: 200 }) };
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(WebhooksPanel, { props: { servers: makeServers() } });

		const deliveriesSection = () =>
			screen.getByRole('heading', { name: 'Recent Deliveries' }).closest('section') as HTMLElement;

		await waitFor(() => {
			expect(within(deliveriesSection()).getByText('stream.buffering_spike')).toBeTruthy();
		});

		// Initial load has zero arrival or update highlights
		expect(deliveriesSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);
		expect(deliveriesSection().querySelectorAll('[data-updated="true"]')).toHaveLength(0);

		// Refresh with a brand-new delivery AND an in-place status transition (RETRYING -> DELIVERED)
		const freshDelivery: WebhookDeliveryDto = {
			...makeDeliveries()[0],
			id: 'del-new',
			eventType: 'playback.watched',
			status: 'DELIVERED',
			attemptCount: 1
		};
		page1Deliveries = [
			freshDelivery,
			{ ...retryingDelivery, status: 'DELIVERED', attemptCount: 2, httpStatus: 200, errorMessage: null },
			makeDeliveries()[1]
		];

		await fireEvent.click(within(deliveriesSection()).getByRole('button', { name: /Refresh/i }));

		await waitFor(() => {
			expect(within(deliveriesSection()).getByText('playback.watched')).toBeTruthy();
		});
		const arrivedRows = deliveriesSection().querySelectorAll('[data-arrived="true"]');
		const updatedRows = deliveriesSection().querySelectorAll('[data-updated="true"]');
		expect(arrivedRows).toHaveLength(1);
		expect(arrivedRows[0].textContent).toContain('playback.watched');
		expect(arrivedRows[0].className).toContain('miru-log-arrived');
		expect(arrivedRows[0].getAttribute('data-updated')).toBeNull();

		expect(updatedRows).toHaveLength(1);
		expect(updatedRows[0].textContent).toContain('stream.buffering_spike');
		expect(updatedRows[0].className).toContain('miru-log-updated');
		expect(updatedRows[0].getAttribute('data-arrived')).toBeNull();

		// Send Test on page 1 marks ONLY the newly created test delivery as arrived
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier' }));
		const page1Menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(page1Menu).getByRole('menuitem', { name: /Send Test/i }));

		await waitFor(() => {
			expect(within(deliveriesSection()).getByText('webhook.test')).toBeTruthy();
		});
		const page1TestArrived = deliveriesSection().querySelectorAll('[data-arrived="true"]');
		expect(page1TestArrived).toHaveLength(1);
		expect(page1TestArrived[0].textContent).toContain('11ms');

		// Status filter change suppresses highlights
		const statusGroup = within(deliveriesSection()).getByRole('radiogroup', { name: 'Delivery status' });
		await fireEvent.click(within(statusGroup).getByRole('radio', { name: 'Failed' }));
		await waitFor(() => {
			expect(within(deliveriesSection()).queryByText('playback.watched')).toBeNull();
		});
		expect(deliveriesSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);
		expect(deliveriesSection().querySelectorAll('[data-updated="true"]')).toHaveLength(0);

		// Back to All, paginate to page 2 -> no highlights
		await fireEvent.click(within(statusGroup).getByRole('radio', { name: 'All' }));
		await waitFor(() => {
			expect(within(deliveriesSection()).getByText('playback.watched')).toBeTruthy();
		});
		await fireEvent.click(within(deliveriesSection()).getByRole('button', { name: 'Next' }));
		await waitFor(() => {
			expect(within(deliveriesSection()).getByText('playback.started')).toBeTruthy();
		});
		expect(deliveriesSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);

		// Send Test from page 2 jumps back to page 1 and marks ONLY the test delivery arrived
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: /Send Test/i }));

		await waitFor(() => {
			expect(within(deliveriesSection()).getByText('12ms')).toBeTruthy();
		});
		const testArrivedRows = deliveriesSection().querySelectorAll('[data-arrived="true"]');
		expect(testArrivedRows).toHaveLength(1);
		expect(testArrivedRows[0].textContent).toContain('12ms');

		// Deleting a target reloads deliveries silently without marking arrived
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier' }));
		const deleteMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(deleteMenu).getByRole('menuitem', { name: 'Delete' }));
		const dialog = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Delete webhook “Media Notifier”?' })
		);
		await fireEvent.pointerDown(within(dialog).getByRole('button', { name: 'Hold to delete webhook' }), {
			button: 0,
			pointerType: 'mouse',
			pointerId: 1
		});

		await waitFor(
			() => {
				expect(screen.getByText('No webhooks yet')).toBeTruthy();
			},
			{ timeout: 2500 }
		);
		expect(deliveriesSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);
		expect(deliveriesSection().querySelectorAll('[data-updated="true"]')).toHaveLength(0);
	});

	it('pre-fills events from a recipe, filters via Selected rail, and sends a draft test on Step 3 without creating', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				id: 'del-draft',
				targetId: 'draft',
				targetName: 'Outage Monitor',
				eventId: 'evt-draft',
				eventType: 'webhook.test',
				status: 'DELIVERED',
				attemptCount: 1,
				httpStatus: 200,
				durationMs: 22,
				errorMessage: null,
				createdAtMs: Date.now(),
				completedAtMs: Date.now() + 22
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /Add Outbound Webhook/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Outage Monitor' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/health' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		// Step 2: Quick pick Server Health, then inspect via Selected filter
		await waitFor(() =>
			expect(screen.getAllByRole('button', { name: /Server Health/i }).length).toBeGreaterThanOrEqual(1)
		);
		await fireEvent.click(screen.getAllByRole('button', { name: /Server Health/i })[0]);
		const categoryNav = screen.getAllByRole('navigation', { name: 'Webhook event categories' })[1];
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Selected/i }));
		expect(screen.getByText('Server Unreachable')).toBeTruthy();
		expect(screen.queryByText('Playback Started')).toBeNull();

		// Unchecking inside Selected keeps the row anchored in place until category switch
		const unreachableCheckbox = screen.getByLabelText(/Server Unreachable/i) as HTMLInputElement;
		expect(unreachableCheckbox.checked).toBe(true);
		await fireEvent.click(unreachableCheckbox);
		expect(screen.getByText('Server Unreachable')).toBeTruthy();
		expect((screen.getByLabelText(/Server Unreachable/i) as HTMLInputElement).checked).toBe(false);

		// User can immediately undo in place without hunting for it
		await fireEvent.click(screen.getByLabelText(/Server Unreachable/i));
		expect((screen.getByLabelText(/Server Unreachable/i) as HTMLInputElement).checked).toBe(true);

		// Unchecking again, then switching away and back refreshes the Selected list
		await fireEvent.click(screen.getByLabelText(/Server Unreachable/i));
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /All Events/i }));
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Selected/i }));
		expect(screen.queryByText('Server Unreachable')).toBeNull();

		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		// Step 3: Send Test tests the draft endpoint without calling POST /api/v1/admin/webhooks
		await waitFor(() => expect(screen.getByRole('button', { name: /Send Test/i })).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: /Send Test/i }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledTimes(1);
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/test', {
				body: expect.objectContaining({
					name: 'Outage Monitor',
					url: 'http://192.168.1.50:9000/health',
					serverScope: 'ALL'
				})
			});
			const status = screen.getByRole('status');
			expect(status.textContent).toContain('Test Delivered');
			expect(status.textContent).toContain('HTTP 200');
			expect(status.textContent).toContain('22ms');
		});

		// Dialog stays open so user can review and decide to create
		expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy();
	});

	it('opens Edit on Events tab by default with inline thresholds and supports in-editor Send Test', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				id: 'del-edit-test',
				targetId: 'wh-1',
				targetName: 'Media Notifier',
				eventId: 'evt-edit-test',
				eventType: 'webhook.test',
				status: 'DELIVERED',
				attemptCount: 1,
				httpStatus: 204,
				durationMs: 17,
				errorMessage: null,
				createdAtMs: Date.now(),
				completedAtMs: Date.now() + 17
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy()
		);

		// Opens on Events tab with inline transcode.started rules immediately visible
		const fourKCheckbox = screen.getByLabelText(/4K Video Transcodes Only/i) as HTMLInputElement;
		expect(fourKCheckbox.checked).toBe(true);

		// Send Test inside the Edit composer
		await fireEvent.click(screen.getByRole('button', { name: /Send Test/i }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/{id}/test', {
				params: { path: { id: 'wh-1' } }
			});
			const statuses = screen.getAllByRole('status');
			expect(statuses.some((el) => el.textContent?.includes('HTTP 204') && el.textContent?.includes('17ms'))).toBe(
				true
			);
		});

		// Edit composer remains open after Send Test
		expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy();

		// Editing the Destination URL (unlocked via Replace URL) switches button to "Test Unsaved Draft" and posts to /test
		postSpy.mockResolvedValueOnce({
			data: {
				id: 'del-edit-draft',
				targetId: 'draft',
				targetName: 'Media Notifier',
				eventId: 'evt-edit-draft',
				eventType: 'webhook.test',
				status: 'DELIVERED',
				attemptCount: 1,
				httpStatus: 202,
				durationMs: 11,
				errorMessage: null,
				createdAtMs: Date.now(),
				completedAtMs: Date.now() + 11
			},
			response: new Response(null, { status: 200 })
		} as never);

		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Destination' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Replace URL' }));
		await fireEvent.input(screen.getByLabelText(/Destination URL/i), {
			target: { value: 'http://192.168.1.99:9099/updated-hook' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Test Unsaved Draft/i }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/test', {
				body: expect.objectContaining({
					targetId: 'wh-1',
					url: 'http://192.168.1.99:9099/updated-hook'
				})
			});
			const statuses = screen.getAllByRole('status');
			expect(statuses.some((el) => el.textContent?.includes('HTTP 202') && el.textContent?.includes('11ms'))).toBe(
				true
			);
		});
	});

	it('blocks non-digit keys like "-" and "e" in Cooldown and rejects empty or out-of-range values instead of defaulting to 0', async () => {
		const patchSpy = vi.spyOn(api, 'PATCH');

		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy()
		);

		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Delivery & Auth' }));

		const cooldownInput = screen.getByLabelText(/Cooldown \(sec\)/i) as HTMLInputElement;

		// '-' and 'e' keydowns are prevented
		const minusEvent = new KeyboardEvent('keydown', { key: '-', bubbles: true, cancelable: true });
		cooldownInput.dispatchEvent(minusEvent);
		expect(minusEvent.defaultPrevented).toBe(true);

		const expEvent = new KeyboardEvent('keydown', { key: 'e', bubbles: true, cancelable: true });
		cooldownInput.dispatchEvent(expEvent);
		expect(expEvent.defaultPrevented).toBe(true);

		// Clearing Cooldown shows an inline validation error and never submits 0
		await fireEvent.input(cooldownInput, { target: { value: '' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Cooldown (sec) must be a whole number between 0 and 86400');
		});
		expect(patchSpy).not.toHaveBeenCalled();

		// Out-of-range value is also rejected client-side
		await fireEvent.input(cooldownInput, { target: { value: '99999' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Cooldown (sec) must be a whole number between 0 and 86400');
		});
		expect(patchSpy).not.toHaveBeenCalled();
	});

	it('locks redacted ?*** URLs behind Replace URL toggle, supports Keep existing URL, and rejects literal ?***', async () => {
		const patchSpy = vi.spyOn(api, 'PATCH');

		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy()
		);

		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Destination' }));

		// Redacted URL starts locked read-only
		expect(screen.queryByLabelText('Destination URL')).toBeNull();
		expect(screen.getByRole('button', { name: 'Replace URL' })).toBeTruthy();

		// Unlock and submit literal ?*** -> rejected client-side
		await fireEvent.click(screen.getByRole('button', { name: 'Replace URL' }));
		const urlInput = screen.getByLabelText('Destination URL') as HTMLInputElement;
		expect(urlInput.value).toBe('');
		await fireEvent.input(urlInput, { target: { value: 'http://192.168.1.99:9099/events?***' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain("without redacted '?***' placeholders");
		});
		expect(patchSpy).not.toHaveBeenCalled();

		// Keep existing URL re-locks the URL
		await fireEvent.click(screen.getByRole('button', { name: 'Keep existing URL' }));
		expect(screen.queryByLabelText('Destination URL')).toBeNull();
		expect(screen.getByRole('button', { name: 'Replace URL' })).toBeTruthy();
	});

	it('restores Header Name when unchecking Clear existing auth header and validates partial custom auth headers', async () => {
		const postSpy = vi.spyOn(api, 'POST');

		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy());

		// Edit mode: unchecking Clear existing auth header restores Header Name
		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy()
		);
		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Delivery & Auth' }));

		const headerNameInput = screen.getByLabelText(/Header Name/i) as HTMLInputElement;
		expect(headerNameInput.value).toBe('Authorization');

		const clearAuthCheckbox = screen.getByLabelText('Clear existing auth header');
		await fireEvent.click(clearAuthCheckbox);
		expect(headerNameInput.value).toBe('');
		expect(headerNameInput.disabled).toBe(true);

		await fireEvent.click(clearAuthCheckbox);
		expect(headerNameInput.value).toBe('Authorization');
		expect(headerNameInput.disabled).toBe(false);

		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: /Edit Webhook/i })).toBeNull());

		// Create mode: partial custom auth header (name without value) is rejected
		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());
		await fireEvent.input(screen.getByLabelText('Target Name'), { target: { value: 'Partial Header Test' } });
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/hook' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await fireEvent.click(screen.getByRole('button', { name: /Stream Alerts/i }));
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));

		await fireEvent.click(screen.getByRole('button', { name: /Authentication & Signing/i }));
		await fireEvent.input(screen.getByLabelText(/Header Name/i), { target: { value: 'X-Api-Key' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Enter a header value for the custom auth header');
		});
		expect(postSpy).not.toHaveBeenCalled();
	});

	it('prompts before discarding unsaved edits when closing the Edit modal', async () => {
		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy()
		);

		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Destination' }));
		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Dirty Name' }
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.getByText('Discard unsaved changes to this webhook?')).toBeTruthy());

		// Keep editing dismisses the guard without closing
		await fireEvent.click(screen.getByRole('button', { name: 'Keep editing' }));
		await waitFor(() => expect(screen.queryByText('Discard unsaved changes to this webhook?')).toBeNull());
		expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy();

		// Discard closes the modal
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.getByText('Discard unsaved changes to this webhook?')).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Discard' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: /Edit Webhook/i })).toBeNull());
	});

	it('does not silently discard unsaved edits on 2nd Escape or outside click while discard confirmation is open', async () => {
		render(WebhooksPanel, { props: { servers: makeServers() } });
		await waitFor(() => expect(screen.getByRole('button', { name: /^Edit$/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /^Edit$/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy()
		);

		const editTabs = screen.getByRole('radiogroup', { name: 'Edit webhook sections' });
		await fireEvent.click(within(editTabs).getByRole('radio', { name: 'Destination' }));
		const nameInput = screen.getByLabelText('Target Name') as HTMLInputElement;
		await fireEvent.input(nameInput, { target: { value: 'Unsaved Webhook Name' } });

		const dialog = screen.getByRole('dialog');

		// 1st Escape opens the inline discard confirmation banner
		await fireEvent.keyDown(dialog, { key: 'Escape' });
		await waitFor(() => expect(screen.getByText('Discard unsaved changes to this webhook?')).toBeTruthy());
		expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy();

		// 2nd Escape dismisses the discard banner WITHOUT closing or losing unsaved edits
		await fireEvent.keyDown(dialog, { key: 'Escape' });
		await waitFor(() => expect(screen.queryByText('Discard unsaved changes to this webhook?')).toBeNull());
		expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy();
		expect((screen.getByLabelText('Target Name') as HTMLInputElement).value).toBe('Unsaved Webhook Name');

		// Re-open discard banner via Escape, then click outside -> stays open with banner and edits intact
		await fireEvent.keyDown(dialog, { key: 'Escape' });
		await waitFor(() => expect(screen.getByText('Discard unsaved changes to this webhook?')).toBeTruthy());
		await fireEvent.pointerDown(document.body);
		await fireEvent.click(document.body);
		expect(screen.getByText('Discard unsaved changes to this webhook?')).toBeTruthy();
		expect(screen.getByRole('heading', { name: /Edit Webhook · Media Notifier/i })).toBeTruthy();

		// Explicit Discard button closes the sheet
		await fireEvent.click(screen.getByRole('button', { name: 'Discard' }));
		await waitFor(() => expect(screen.queryByRole('heading', { name: /Edit Webhook/i })).toBeNull());
	});

	it('auto-dismisses inline Test Delivered after 6s, keeps Test Failed until 10s, and resets the timer on re-test', async () => {
		vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'], shouldAdvanceTime: true });
		try {
			const deliveredPayload: WebhookDeliveryDto = {
				id: 'del-auto-1',
				targetId: 'wh-1',
				targetName: 'Media Notifier',
				eventId: 'evt-auto-1',
				eventType: 'webhook.test',
				status: 'DELIVERED',
				attemptCount: 1,
				httpStatus: 204,
				durationMs: 15,
				errorMessage: null,
				createdAtMs: Date.now(),
				completedAtMs: Date.now()
			};
			const failedPayload: WebhookDeliveryDto = {
				...deliveredPayload,
				id: 'del-auto-2',
				eventId: 'evt-auto-2',
				status: 'FAILED',
				httpStatus: 503,
				errorMessage: 'Upstream unavailable'
			};

			vi.spyOn(api, 'POST')
				.mockResolvedValueOnce({ data: deliveredPayload, response: new Response(null, { status: 200 }) } as never)
				.mockResolvedValueOnce({ data: deliveredPayload, response: new Response(null, { status: 200 }) } as never)
				.mockResolvedValueOnce({ data: failedPayload, response: new Response(null, { status: 200 }) } as never);

			render(WebhooksPanel);
			await waitFor(() =>
				expect(screen.getByRole('button', { name: 'More actions for Media Notifier' })).toBeTruthy()
			);

			const triggerSendTest = async () => {
				await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier' }));
				const menu = await waitFor(() => screen.getByRole('menu'));
				await fireEvent.click(within(menu).getByRole('menuitem', { name: /Send Test/i }));
			};

			// First Test Delivered appears
			await triggerSendTest();
			await waitFor(() => expect(screen.getByText('Test Delivered')).toBeTruthy());

			// Advance 4s, re-test -> timer resets so it is still visible after another 4s (8s total)
			await vi.advanceTimersByTimeAsync(4_000);
			expect(screen.getByText('Test Delivered')).toBeTruthy();

			await triggerSendTest();
			await vi.advanceTimersByTimeAsync(4_000);
			expect(screen.getByText('Test Delivered')).toBeTruthy();

			// Advance remaining 2.5s -> folds/fades away
			await vi.advanceTimersByTimeAsync(2_500);
			await waitFor(() => expect(screen.queryByText('Test Delivered')).toBeNull());

			// Test Failed stays visible at 6.5s, then dismisses after 10s
			await triggerSendTest();
			await waitFor(() => expect(screen.getByText('Test Failed')).toBeTruthy());

			await vi.advanceTimersByTimeAsync(6_500);
			expect(screen.getByText('Test Failed')).toBeTruthy();

			await vi.advanceTimersByTimeAsync(4_000);
			await waitFor(() => expect(screen.queryByText('Test Failed')).toBeNull());
		} finally {
			vi.useRealTimers();
		}
	});

	it('configures library.stale_media_detected with inline staleMediaUnwatchedDays validation and summary', async () => {
		const staleTarget: WebhookTargetDto = {
			...makeTargets()[0],
			id: 'wh-hygiene',
			name: 'Hygiene Digest',
			subscribedEvents: ['library.stale_media_detected'],
			staleMediaUnwatchedDays: 90
		};

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: [staleTarget], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				...staleTarget,
				id: 'wh-hygiene-new',
				name: 'Cleanup Automation',
				staleMediaUnwatchedDays: 120
			},
			response: new Response(null, { status: 201 })
		} as never);

		render(WebhooksPanel, { props: { servers: makeServers() } });

		await waitFor(() => {
			expect(screen.getByText('Hygiene Digest')).toBeTruthy();
			expect(screen.getByText('Unwatched ≥ 90d')).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: /Add Outbound Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Cleanup Automation' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/cleanup' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());

		const categoryNav = screen.getAllByRole('navigation', { name: 'Webhook event categories' })[1];
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Library & Imports/i }));
		await fireEvent.click(screen.getByLabelText(/Stale Media Digest/i));

		const daysInput = screen.getByLabelText(/Unwatched Threshold \(days\)/i) as HTMLInputElement;
		expect(daysInput.value).toBe('180');

		// Invalid threshold (0) triggers inline validation error
		await fireEvent.input(daysInput, { target: { value: '0' } });
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('between 1 and 3650');
		});

		// Valid threshold submits staleMediaUnwatchedDays
		await fireEvent.input(daysInput, { target: { value: '120' } });
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks', {
				body: expect.objectContaining({
					name: 'Cleanup Automation',
					subscribedEvents: ['library.stale_media_detected'],
					staleMediaUnwatchedDays: 120
				})
			});
		});
	});

	it('renders human-readable event labels capped at 3 with a +N more overflow indicator on target rows', async () => {
		const target = {
			...makeTargets()[0],
			subscribedEvents: [
				'transcode.started',
				'stream.buffering_spike',
				'stream.terminated',
				'server.unreachable',
				'backup.failed'
			]
		};
		vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/webhooks') {
				return Promise.resolve({
					data: { targets: [target], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { items: [], totalCount: 0 },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(WebhooksPanel);

		await waitFor(() => expect(screen.getByText('Media Notifier')).toBeTruthy());
		expect(screen.getByText('Transcode Started')).toBeTruthy();
		expect(screen.getByText('Buffering Spike')).toBeTruthy();
		expect(screen.getByText('Stream Terminated')).toBeTruthy();
		expect(screen.queryByText('Server Unreachable')).toBeNull();
		const overflow = screen.getByTestId('webhook-events-overflow');
		expect(overflow.textContent).toContain('+2 more');
		expect(overflow.getAttribute('title')).toContain('Server Unreachable');
		expect(overflow.getAttribute('title')).toContain('Backup Failed');
	});

	it('displays Media Request Created label and exposes media_request.created in the composer', async () => {
		const target = {
			...makeTargets()[0],
			subscribedEvents: ['media_request.created'] as WebhookTargetDto['subscribedEvents']
		};
		vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/webhooks') {
				return Promise.resolve({
					data: { targets: [target], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { items: [], totalCount: 0 },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(WebhooksPanel);

		await waitFor(() => expect(screen.getByText('Media Request Created')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Add Outbound Webhook' }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());
		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Request Alerts' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/requests' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());

		const categoryNav = screen.getAllByRole('navigation', { name: 'Webhook event categories' })[1];
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Media Requests/i }));
		expect(screen.getByText('media_request.created')).toBeTruthy();
		expect(screen.getByText('media_request.failed')).toBeTruthy();
		expect(screen.getByText('media_request.available')).toBeTruthy();
	});

	it('displays Media Request Failed and Media Request Available labels for subscribed targets', async () => {
		const target = {
			...makeTargets()[0],
			subscribedEvents: [
				'media_request.failed',
				'media_request.available'
			] as WebhookTargetDto['subscribedEvents']
		};
		vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/webhooks') {
				return Promise.resolve({
					data: { targets: [target], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { items: [], totalCount: 0 },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(WebhooksPanel);

		await waitFor(() => {
			expect(screen.getByText('Media Request Failed')).toBeTruthy();
			expect(screen.getByText('Media Request Available')).toBeTruthy();
		});
	});

	it('displays Media Issue Reported label and exposes media.issue_reported in the composer', async () => {
		const target = {
			...makeTargets()[0],
			subscribedEvents: ['media.issue_reported'] as WebhookTargetDto['subscribedEvents']
		};
		vi.spyOn(api, 'GET').mockImplementation(((path: string) => {
			if (path === '/api/v1/admin/webhooks') {
				return Promise.resolve({
					data: { targets: [target], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				});
			}
			return Promise.resolve({
				data: { items: [], totalCount: 0 },
				response: new Response(null, { status: 200 })
			});
		}) as never);

		render(WebhooksPanel);

		await waitFor(() => expect(screen.getByText('Media Issue Reported')).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Add Outbound Webhook' }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());
		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Issue Alerts' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/issues' }
		});
		await fireEvent.click(screen.getByRole('button', { name: /Continue/i }));
		await waitFor(() => expect(screen.getByLabelText('Search webhook events')).toBeTruthy());

		const categoryNav = screen.getAllByRole('navigation', { name: 'Webhook event categories' })[1];
		await fireEvent.click(within(categoryNav).getByRole('button', { name: /Media Issues/i }));
		expect(screen.getByText('media.issue_reported')).toBeTruthy();
	});
});
