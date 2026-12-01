import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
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

	it('creates a new webhook target through the sheet', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				id: 'wh-2',
				name: 'Alert Receiver',
				url: 'http://192.168.1.50:9000/hook',
				enabled: true,
				subscribedEvents: ['transcode.started', 'stream.terminated'],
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
				serverScope: 'ALL',
				serverIds: [],
				createdAtMs: Date.now(),
				updatedAtMs: Date.now()
			},
			response: new Response(null, { status: 201 })
		} as never);

		render(WebhooksPanel);
		await waitFor(() => expect(screen.getByRole('button', { name: /Add Webhook/i })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /Add Webhook/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy()
		);

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Alert Receiver' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/hook' }
		});
		await fireEvent.input(screen.getByLabelText(/HMAC Signing Secret/i), {
			target: { value: 'my-hmac-secret' }
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks', {
				body: expect.objectContaining({
					name: 'Alert Receiver',
					url: 'http://192.168.1.50:9000/hook',
					signingSecret: 'my-hmac-secret',
					enabled: true
				})
			});
			expect(screen.getByRole('heading', { name: 'Alert Receiver' })).toBeTruthy();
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

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Media Notifier Updated' }
		});
		await fireEvent.click(screen.getByLabelText('Clear existing signing secret'));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Webhook Changes' }));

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
		});

		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Media Notifier Updated' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Delete' }));
		const confirmation = await waitFor(() =>
			screen.getByRole('dialog', { name: "Delete webhook 'Media Notifier Updated'?" })
		);
		expect(confirmation.textContent).toContain('its delivery log is deleted with it');
		expect(deleteSpy).not.toHaveBeenCalled();
		await fireEvent.click(within(confirmation).getByRole('button', { name: 'Delete' }));

		await waitFor(() => {
			expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/{id}', {
				params: { path: { id: 'wh-1' } }
			});
			expect(screen.getByText('No webhooks yet')).toBeTruthy();
		});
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

		await fireEvent.click(screen.getByRole('button', { name: /Add Webhook/i }));
		await waitFor(() => expect(screen.getByRole('button', { name: /Playback Lifecycle/i })).toBeTruthy());
		// Playback Lifecycle starts collapsed because no playback events are selected by default
		expect(screen.queryByText('Playback Watched')).toBeNull();
		await fireEvent.click(screen.getByRole('button', { name: /Playback Lifecycle/i }));
		await waitFor(() => expect(screen.getByText('Playback Watched')).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Watched Receiver' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/watched' }
		});
		await fireEvent.click(screen.getByLabelText(/Playback Watched/i));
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
		await fireEvent.click(screen.getByRole('button', { name: /Add Webhook/i }));
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Add Outbound Webhook' })).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'Plex Only Alerts' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/plex' }
		});

		const scopeGroup = screen.getByRole('radiogroup', { name: 'Webhook server scope' });
		await fireEvent.click(within(scopeGroup).getByRole('radio', { name: 'Selected servers' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Select at least one media server');
		});
		expect(postSpy).not.toHaveBeenCalled();

		await fireEvent.click(screen.getByLabelText(/Homelab Plex/i));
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

		// Edit Jellyfin Alerts back to All servers
		const editButtons = screen.getAllByRole('button', { name: /^Edit$/i });
		await fireEvent.click(editButtons[1]);
		await waitFor(() => expect(screen.getByRole('heading', { name: /Edit Webhook · Jellyfin Alerts/i })).toBeTruthy());

		const editScopeGroup = screen.getByRole('radiogroup', { name: 'Webhook server scope' });
		await fireEvent.click(within(editScopeGroup).getByRole('radio', { name: 'All servers' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Save Webhook Changes' }));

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

		await fireEvent.click(screen.getByRole('button', { name: /Add Webhook/i }));
		await waitFor(() => expect(screen.getByText('Playback Lifecycle')).toBeTruthy());

		await fireEvent.input(screen.getByLabelText('Target Name'), {
			target: { value: 'HA Automations' }
		});
		await fireEvent.input(screen.getByLabelText('Destination URL'), {
			target: { value: 'http://192.168.1.50:9000/ha' }
		});

		// Select all events in the first group (Playback Lifecycle)
		const selectAllButtons = screen.getAllByRole('button', { name: 'Select all' });
		await fireEvent.click(selectAllButtons[0]);
		await fireEvent.click(screen.getByLabelText(/Bandwidth Threshold/i));
		await fireEvent.click(screen.getByLabelText(/Software Transcodes Only/i));
		await fireEvent.input(screen.getByLabelText('Bandwidth Limit (Mbps)'), {
			target: { value: '120' }
		});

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
			screen.getByRole('dialog', { name: "Delete webhook 'Media Notifier'?" })
		);
		await fireEvent.click(within(dialog).getByRole('button', { name: 'Delete' }));

		await waitFor(() => {
			expect(screen.getByText('No webhooks yet')).toBeTruthy();
		});
		expect(deliveriesSection().querySelectorAll('[data-arrived="true"]')).toHaveLength(0);
		expect(deliveriesSection().querySelectorAll('[data-updated="true"]')).toHaveLength(0);
	});
});
