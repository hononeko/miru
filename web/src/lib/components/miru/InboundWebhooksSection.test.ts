import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { InboundWebhookEndpointDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { testToken } from '$testing/testCredentials';
import InboundWebhooksSection from './InboundWebhooksSection.svelte';
import WebhooksPanel from './WebhooksPanel.svelte';
import {
	buildInboundAuthUsageHint,
	composeInboundReceiverUrl,
	formatInboundAuthBadge,
	validateInboundAuthHeaderName
} from './inboundWebhookCatalog';

function makeEndpoint(overrides: Partial<InboundWebhookEndpointDto> = {}): InboundWebhookEndpointDto {
	return {
		id: 'inb-1',
		name: 'Seerr Nudge',
		classifierKey: 'generic',
		sourceType: null,
		sourceInstanceId: null,
		allowedTopics: ['media_requests', 'reported_issues'],
		authMode: 'bearer_token',
		authHeaderName: null,
		secretPrefix: 'miru_wh_ab12',
		hasSecret: true,
		enabled: true,
		receiverPath: '/api/v1/webhooks/inbound/inb-1',
		lastReceivedAtMs: 1_700_000_250_000,
		lastEventLabel: 'test_ping',
		createdAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_100_000,
		...overrides
	};
}

describe('inboundWebhookCatalog', () => {
	it('validates custom header names and rejects reserved headers', () => {
		expect(validateInboundAuthHeaderName('X-Webhook-Token')).toBeNull();
		expect(validateInboundAuthHeaderName('   ')).toMatch(/Enter a custom header name/i);
		expect(validateInboundAuthHeaderName('X1')).toMatch(/3–64 characters/i);
		expect(validateInboundAuthHeaderName('Bad Header!')).toMatch(/ASCII letters, digits, and hyphens/i);
		expect(validateInboundAuthHeaderName('Authorization')).toMatch(/reserved/i);
		expect(validateInboundAuthHeaderName('x-api-key')).toMatch(/reserved/i);
		expect(validateInboundAuthHeaderName('X-Miru-Signature-256')).toMatch(/reserved/i);
		expect(validateInboundAuthHeaderName('X-Miru-Custom')).toMatch(/reserved/i);
		expect(validateInboundAuthHeaderName('X-Forwarded-Custom')).toMatch(/reserved/i);
		expect(validateInboundAuthHeaderName('Origin')).toMatch(/reserved/i);
	});

	it('composes absolute receiver URLs from relative paths', () => {
		expect(
			composeInboundReceiverUrl('/api/v1/webhooks/inbound/ep-42', 'https://miru.example.com')
		).toBe('https://miru.example.com/api/v1/webhooks/inbound/ep-42');
	});

	it('formats auth badges and curl test hints for all auth modes', () => {
		const secret = testToken('miru_wh', { seed: 'hint-secret' });
		const url = 'https://miru.example.com/api/v1/webhooks/inbound/ep-1';

		expect(formatInboundAuthBadge({ authMode: 'bearer_token', authHeaderName: null })).toBe(
			'Bearer'
		);
		expect(
			formatInboundAuthBadge({ authMode: 'header_token', authHeaderName: 'X-Custom-Hook' })
		).toBe('Header: X-Custom-Hook');
		expect(formatInboundAuthBadge({ authMode: 'hmac_sha256', authHeaderName: null })).toBe(
			'HMAC-SHA256'
		);

		expect(
			buildInboundAuthUsageHint({ authMode: 'bearer_token', authHeaderName: null }, secret, url)
				.testCommand
		).toContain(`Authorization: Bearer ${secret}`);
		expect(
			buildInboundAuthUsageHint(
				{ authMode: 'header_token', authHeaderName: 'X-Hook-Secret' },
				secret,
				url
			).testCommand
		).toContain(`X-Hook-Secret: ${secret}`);
		expect(
			buildInboundAuthUsageHint({ authMode: 'hmac_sha256', authHeaderName: null }, secret, url)
				.testCommand
		).toContain('X-Miru-Signature-256');
	});
});

describe('InboundWebhooksSection', () => {
	beforeEach(() => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks/inbound') {
				return {
					data: {
						endpoints: [
							makeEndpoint(),
							makeEndpoint({
								id: 'inb-2',
								name: 'Issues Bot',
								allowedTopics: ['reported_issues'],
								authMode: 'header_token',
								authHeaderName: 'X-Webhook-Token',
								secretPrefix: 'miru_wh_cd34',
								enabled: false,
								receiverPath: '/api/v1/webhooks/inbound/inb-2',
								lastReceivedAtMs: null,
								lastEventLabel: null
							})
						],
						encryptionKeyConfigured: true,
						availableClassifiers: ['generic']
					},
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

	it('renders configured endpoints with composed receiver URLs, receipt metadata, and accessible copy feedback', async () => {
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

		render(InboundWebhooksSection);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy();
		});

		expect(screen.getByRole('heading', { name: 'Issues Bot' })).toBeTruthy();
		expect(screen.getByText('Enabled')).toBeTruthy();
		expect(screen.getByText('Disabled')).toBeTruthy();
		expect(screen.getByText('Bearer')).toBeTruthy();
		expect(screen.getByText('Header: X-Webhook-Token')).toBeTruthy();
		expect(screen.getByText('miru_wh_ab12…')).toBeTruthy();
		expect(screen.getByText('test_ping')).toBeTruthy();
		expect(screen.getByText('Never received')).toBeTruthy();

		const expectedUrl = `${window.location.origin}/api/v1/webhooks/inbound/inb-1`;
		expect(screen.getByText(expectedUrl)).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Copy receiver URL for Seerr Nudge' }));
		await waitFor(() => {
			expect(writeText).toHaveBeenCalledWith(expectedUrl);
			expect(screen.getByText('Copied')).toBeTruthy();
		});
	});

	it('surfaces clipboard errors visibly when copying fails', async () => {
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: vi.fn().mockRejectedValue(new Error('Permission denied')) },
			configurable: true
		});

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Copy receiver URL for Seerr Nudge' }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Could not copy the receiver URL');
		});
	});

	it('guards HMAC-SHA256 when MIRU_ENCRYPTION_KEY is unconfigured and flags existing HMAC endpoints', async () => {
		vi.spyOn(api, 'GET').mockResolvedValueOnce({
			data: {
				endpoints: [
					makeEndpoint({
						id: 'inb-hmac',
						name: 'Signed Hook',
						authMode: 'hmac_sha256',
						authHeaderName: null
					})
				],
				encryptionKeyConfigured: false,
				availableClassifiers: ['generic']
			},
			response: new Response(null, { status: 200 })
		} as never);

		render(InboundWebhooksSection);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Signed Hook' })).toBeTruthy();
		});
		expect(screen.getByText('MIRU_ENCRYPTION_KEY is not configured')).toBeTruthy();
		expect(screen.getByText('Key missing')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Endpoint/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Inbound Webhook' })).toBeTruthy()
		);

		const authGroup = screen.getByRole('radiogroup', { name: 'Authentication mode' });
		const hmacRadio = within(authGroup).getByRole('radio', { name: 'HMAC-SHA256' });
		expect((hmacRadio as HTMLButtonElement).disabled).toBe(true);
		expect(screen.getByText(/HMAC-SHA256 unavailable/i)).toBeTruthy();
	});

	it('validates inputs, creates a header-token endpoint, and reveals the one-time secret modal', async () => {
		const secret = testToken('miru_wh', { seed: 'created-secret' });
		const createdEndpoint = makeEndpoint({
			id: 'inb-new',
			name: 'Home Automation',
			allowedTopics: ['media_requests'],
			authMode: 'header_token',
			authHeaderName: 'X-Custom-Hook',
			secretPrefix: secret.slice(0, 12),
			receiverPath: '/api/v1/webhooks/inbound/inb-new',
			lastReceivedAtMs: null,
			lastEventLabel: null
		});

		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: { endpoint: createdEndpoint, secret },
			response: new Response(null, { status: 201 })
		} as never);

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Endpoint/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Inbound Webhook' })).toBeTruthy()
		);

		// Empty name triggers accessible inline error
		await fireEvent.click(screen.getByRole('button', { name: 'Create Endpoint' }));
		await waitFor(() => {
			expect(screen.getByLabelText('Endpoint Name').getAttribute('aria-invalid')).toBe('true');
			expect(screen.getByText(/Enter a name for this inbound webhook endpoint/i)).toBeTruthy();
		});
		expect(postSpy).not.toHaveBeenCalled();

		await fireEvent.input(screen.getByLabelText('Endpoint Name'), {
			target: { value: 'Home Automation' }
		});

		// Uncheck Reported Issues so only Media Requests stays selected
		await fireEvent.click(screen.getByLabelText(/Reported Issues/i));

		// Switch to Custom Header and test reserved header rejection
		const authGroup = screen.getByRole('radiogroup', { name: 'Authentication mode' });
		await fireEvent.click(within(authGroup).getByRole('radio', { name: 'Custom Header' }));
		await fireEvent.input(screen.getByLabelText('Custom Header Name'), {
			target: { value: 'Authorization' }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Create Endpoint' }));
		await waitFor(() => {
			expect(screen.getByLabelText('Custom Header Name').getAttribute('aria-invalid')).toBe('true');
			expect(screen.getByText(/reserved and cannot be used/i)).toBeTruthy();
		});
		expect(postSpy).not.toHaveBeenCalled();

		await fireEvent.input(screen.getByLabelText('Custom Header Name'), {
			target: { value: 'X-Custom-Hook' }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Create Endpoint' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/inbound', {
				body: {
					name: 'Home Automation',
					classifierKey: 'generic',
					allowedTopics: ['media_requests'],
					authMode: 'header_token',
					authHeaderName: 'X-Custom-Hook',
					enabled: true
				}
			});
		});

		// One-time secret reveal modal appears with full URL and plaintext secret
		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Inbound Webhook Ready' })).toBeTruthy();
		});
		expect(screen.getByTestId('inbound-secret-modal-secret').textContent?.trim()).toBe(secret);
		expect(screen.getByTestId('inbound-secret-modal-url').textContent?.trim()).toBe(
			`${window.location.origin}/api/v1/webhooks/inbound/inb-new`
		);

		await fireEvent.click(screen.getByRole('button', { name: 'Done' }));
		await waitFor(() => {
			expect(screen.queryByTestId('inbound-secret-modal-secret')).toBeNull();
		});
		expect(screen.getByRole('heading', { name: 'Home Automation' })).toBeTruthy();
	});

	it('edits, rotates secret with confirmation, and deletes an endpoint with hold-to-confirm', async () => {
		const rotatedSecret = testToken('miru_wh', { seed: 'rotated-secret' });
		const updatedEndpoint = makeEndpoint({ name: 'Seerr Nudge Renamed' });
		const rotatedEndpoint = makeEndpoint({
			name: 'Seerr Nudge Renamed',
			secretPrefix: rotatedSecret.slice(0, 12)
		});

		const patchSpy = vi.spyOn(api, 'PATCH').mockResolvedValueOnce({
			data: updatedEndpoint,
			response: new Response(null, { status: 200 })
		} as never);
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: { endpoint: rotatedEndpoint, secret: rotatedSecret },
			response: new Response(null, { status: 200 })
		} as never);
		const deleteSpy = vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());

		// Edit first endpoint
		await fireEvent.click(screen.getAllByRole('button', { name: /^Edit$/i })[0]);
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Inbound Webhook · Seerr Nudge/i })).toBeTruthy()
		);
		await fireEvent.input(screen.getByLabelText('Endpoint Name'), {
			target: { value: 'Seerr Nudge Renamed' }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Save Changes' }));

		await waitFor(() => {
			expect(patchSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/inbound/{id}', {
				params: { path: { id: 'inb-1' } },
				body: {
					name: 'Seerr Nudge Renamed',
					classifierKey: 'generic',
					allowedTopics: ['media_requests', 'reported_issues'],
					authHeaderName: null,
					enabled: true
				}
			});
			expect(screen.getByRole('heading', { name: 'Seerr Nudge Renamed' })).toBeTruthy();
		});

		// Rotate secret via ActionMenu -> ConfirmDialog
		await fireEvent.click(
			screen.getByRole('button', { name: 'More actions for Seerr Nudge Renamed' })
		);
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Rotate Secret' }));

		const rotateDialog = await waitFor(() =>
			screen.getByRole('dialog', { name: "Rotate secret for 'Seerr Nudge Renamed'?" })
		);
		await fireEvent.click(within(rotateDialog).getByRole('button', { name: 'Rotate secret' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/inbound/{id}/rotate-secret', {
				params: { path: { id: 'inb-1' } }
			});
			expect(screen.getByRole('heading', { name: 'Inbound Webhook Secret Rotated' })).toBeTruthy();
			expect(screen.getByTestId('inbound-secret-modal-secret').textContent?.trim()).toBe(
				rotatedSecret
			);
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Done' }));

		// Delete via ActionMenu -> ConfirmPopover (holdToConfirm)
		await fireEvent.click(
			screen.getByRole('button', { name: 'More actions for Seerr Nudge Renamed' })
		);
		const deleteMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(deleteMenu).getByRole('menuitem', { name: 'Delete' }));
		const confirmation = await waitFor(() =>
			screen.getByRole('dialog', { name: "Delete inbound webhook 'Seerr Nudge Renamed'?" })
		);
		await fireEvent.pointerDown(
			within(confirmation).getByRole('button', { name: 'Hold to delete endpoint' }),
			{ button: 0, pointerType: 'mouse', pointerId: 1 }
		);

		await waitFor(
			() => {
				expect(deleteSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/inbound/{id}', {
					params: { path: { id: 'inb-1' } }
				});
				expect(screen.queryByRole('heading', { name: 'Seerr Nudge Renamed' })).toBeNull();
			},
			{ timeout: 2500 }
		);
	});
});

describe('WebhooksPanel Inbound tab integration', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
		clearRouteCache();
	});

	it('lazily mounts InboundWebhooksSection when switching to the Inbound tab without refetching on return', async () => {
		const getSpy = vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks') {
				return {
					data: { targets: [], encryptionKeyConfigured: true },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/deliveries') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/inbound') {
				return {
					data: {
						endpoints: [makeEndpoint()],
						encryptionKeyConfigured: true,
						availableClassifiers: ['generic']
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: { servers: [] }, response: new Response(null, { status: 200 }) };
		}) as never);

		const inboundCalls = () =>
			getSpy.mock.calls.filter((call) => (call as unknown[])[0] === '/api/v1/admin/webhooks/inbound')
				.length;

		render(WebhooksPanel, { props: { servers: [] } });
		await waitFor(() => expect(screen.getByText('No webhooks yet')).toBeTruthy());
		expect(inboundCalls()).toBe(0);

		const directionTabs = screen.getByRole('tablist', { name: 'Webhook direction' });
		await fireEvent.click(within(directionTabs).getByRole('tab', { name: 'Inbound' }));

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Inbound Webhooks' })).toBeTruthy();
			expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy();
		});
		expect(inboundCalls()).toBe(1);

		await fireEvent.click(within(directionTabs).getByRole('tab', { name: 'Outbound' }));
		await fireEvent.click(within(directionTabs).getByRole('tab', { name: 'Inbound' }));
		expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy();
		expect(inboundCalls()).toBe(1);
	});
});
