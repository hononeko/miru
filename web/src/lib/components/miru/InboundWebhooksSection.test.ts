import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { InboundWebhookEndpointDto, InboundWebhookReceiptDto } from '$api/types';
import { clearRouteCache } from '$lib/routeCache';
import { capabilitiesStore } from '$stores/capabilities.svelte';
import { testToken } from '$testing/testCredentials';
import InboundWebhooksSection from './InboundWebhooksSection.svelte';
import WebhooksPanel from './WebhooksPanel.svelte';
import {
	buildInboundAuthSetupCue,
	buildInboundAuthSetupCueParts,
	buildInboundAuthUsageHint,
	composeInboundReceiverUrl,
	formatCompactInboundReceiverUrl,
	formatInboundAuthBadge,
	formatInboundEventLabel,
	formatInboundSourceLabel,
	splitCompactInboundReceiverUrl,
	splitInboundReceiverUrl,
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
		hmacScheme: 'miru_v1',
		authHeaderName: null,
		secretPrefix: 'miru_wh_ab12',
		hasSecret: true,
		externalWebhookId: null,
		enabled: true,
		receiverPath: '/api/v1/webhooks/inbound/inb-1',
		lastReceivedAtMs: 1_700_000_250_000,
		lastEventLabel: 'test_ping',
		createdAtMs: 1_700_000_000_000,
		updatedAtMs: 1_700_000_100_000,
		...overrides
	};
}

function makeReceipt(overrides: Partial<InboundWebhookReceiptDto> = {}): InboundWebhookReceiptDto {
	return {
		id: 'rcpt-1',
		endpointId: 'inb-1',
		endpointName: 'Seerr Nudge',
		status: 'FAILED',
		httpStatus: 401,
		outcomeCode: 'invalid_auth_scheme',
		eventLabel: null,
		triggeredTopics: [],
		errorMessage: "Authorization header must start with 'Bearer ' followed by the webhook secret.",
		receivedAtMs: 1_700_000_300_000,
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

	it('composes and splits receiver URLs cleanly while humanizing event and source labels', () => {
		const full = composeInboundReceiverUrl('/api/v1/webhooks/inbound/ep-42', 'https://miru.example.com');
		expect(full).toBe('https://miru.example.com/api/v1/webhooks/inbound/ep-42');
		expect(splitInboundReceiverUrl(full)).toEqual({
			prefix: 'https://miru.example.com/api/v1/webhooks/inbound',
			tail: '/ep-42'
		});
		expect(splitCompactInboundReceiverUrl(full)).toEqual({
			prefix: 'miru.example.com/…',
			tail: '/ep-42'
		});
		expect(
			splitCompactInboundReceiverUrl(
				'https://miru.homelab.example.com/api/v1/webhooks/inbound/a1b2c3d4-e5f6-7890-abcd-ef1234567890'
			)
		).toEqual({
			prefix: 'miru.homelab.example.com/…',
			tail: '/…ef1234567890'
		});
		expect(splitCompactInboundReceiverUrl('/api/v1/webhooks/inbound/ep-42')).toEqual({
			prefix: '…',
			tail: '/ep-42'
		});
		expect(formatCompactInboundReceiverUrl(full)).toBe('miru.example.com/…/ep-42');
		expect(
			formatCompactInboundReceiverUrl(
				'https://miru.example.com/api/v1/webhooks/inbound/a1b2c3d4-e5f6-7890-abcd-ef1234567890'
			)
		).toBe('miru.example.com/…/…ef1234567890');
		expect(formatInboundEventLabel('test_ping')).toBe('Test ping');
		expect(formatInboundEventLabel('generic:reported_issues')).toBe('Reported issues');
		expect(formatInboundSourceLabel('seerr', 'default')).toBe('Source: Seerr');
		expect(formatInboundSourceLabel('seerr', 'primary')).toBe('Source: Seerr (primary)');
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
			formatInboundAuthBadge({
				authMode: 'hmac_sha256',
				hmacScheme: 'silo_v1',
				authHeaderName: null
			})
		).toBe('HMAC (Silo)');
		expect(
			buildInboundAuthSetupCue({
				authMode: 'hmac_sha256',
				hmacScheme: 'silo_v1',
				authHeaderName: null
			})
		).toContain('X-Silo-Signature');
		expect(
			buildInboundAuthUsageHint(
				{ authMode: 'hmac_sha256', hmacScheme: 'silo_v1', authHeaderName: null },
				secret,
				url
			).testCommand
		).toContain('X-Silo-Signature');

		const bearerCue = buildInboundAuthSetupCue({ authMode: 'bearer_token', authHeaderName: null });
		expect(bearerCue).toContain('Authorization: Bearer <secret>');
		expect(bearerCue).not.toContain('Seerr');
		expect(bearerCue).not.toContain('“');
		expect(bearerCue).not.toContain('”');
		expect(
			buildInboundAuthSetupCueParts({ authMode: 'bearer_token', authHeaderName: null })
				.filter((part) => part.code)
				.map((part) => part.text)
		).toEqual(['Authorization: Bearer <secret>']);
		const seerrBearerCue = buildInboundAuthSetupCue({
			authMode: 'bearer_token',
			authHeaderName: null,
			classifierKey: 'seerr'
		});
		expect(seerrBearerCue).toContain('Seerr’s Authorization Header field');
		expect(
			buildInboundAuthSetupCueParts({
				authMode: 'bearer_token',
				authHeaderName: null,
				classifierKey: 'seerr'
			})
				.filter((part) => part.code)
				.map((part) => part.text)
		).toEqual(['Authorization: Bearer <secret>', 'Bearer <secret>']);
		expect(
			buildInboundAuthSetupCue({ authMode: 'header_token', authHeaderName: 'X-Hook-Secret' })
		).toContain('X-Hook-Secret');
		expect(
			buildInboundAuthSetupCueParts({ authMode: 'header_token', authHeaderName: 'X-Hook-Secret' })
				.filter((part) => part.code)
				.map((part) => part.text)
		).toEqual(['X-Hook-Secret']);
		const hmacCue = buildInboundAuthSetupCue({ authMode: 'hmac_sha256', authHeaderName: null });
		expect(hmacCue).toContain('X-Miru-Signature-256');
		expect(hmacCue).not.toContain('"');
		expect(
			buildInboundAuthSetupCueParts({ authMode: 'hmac_sha256', authHeaderName: null })
				.filter((part) => part.code)
				.map((part) => part.text)
		).toEqual(['<unix-seconds>.<raw-body>', 'X-Miru-Timestamp', 'X-Miru-Signature-256: sha256=<hex>']);

		const bearerHint = buildInboundAuthUsageHint(
			{ authMode: 'bearer_token', authHeaderName: null },
			secret,
			url
		);
		expect(bearerHint.testCommand).toContain(`Authorization: Bearer ${secret}`);
		expect(bearerHint.summary).toContain('HTTP 200');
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
			if (url === '/api/v1/admin/webhooks/inbound/receipts') {
				return {
					data: {
						items: [
							makeReceipt(),
							makeReceipt({
								id: 'rcpt-2',
								status: 'ACCEPTED',
								httpStatus: 202,
								outcomeCode: 'accepted',
								triggeredTopics: ['media_requests'],
								errorMessage: null,
								receivedAtMs: 1_700_000_200_000
							})
						],
						totalCount: 2,
						limit: 20,
						offset: 0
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

	it('renders endpoints, humanized event labels, recent receipts with expandable error details, and accessible copy feedback', async () => {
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
		expect(screen.getByText('Last event: Test ping')).toBeTruthy();
		expect(screen.getByText('Never received')).toBeTruthy();

		const expectedUrl = `${window.location.origin}/api/v1/webhooks/inbound/inb-1`;
		// Mobile URL row splits host/prefix and trailing ID into a two-part flex row so the ID stays unclipped
		const mobileUrlRow = screen.getByTitle(expectedUrl).querySelector('span[aria-hidden="true"]');
		expect(mobileUrlRow?.className).toContain('inline-flex');
		expect(mobileUrlRow?.children).toHaveLength(2);
		expect(mobileUrlRow?.children[0].className).toContain('truncate');
		expect(mobileUrlRow?.children[1].className).toContain('shrink-0');
		expect(mobileUrlRow?.children[1].textContent).toBe('/inb-1');

		await fireEvent.click(screen.getByRole('button', { name: 'Copy URL for Seerr Nudge' }));
		await waitFor(() => {
			expect(writeText).toHaveBeenCalledWith(expectedUrl);
			expect(screen.getByRole('button', { name: 'Copied URL for Seerr Nudge' })).toBeTruthy();
		});

		// Recent Receipts card displays failed 401 receipt with expandable diagnostics
		const receiptsCard = screen.getByTestId('inbound-webhook-receipts-card');
		await waitFor(() => {
			expect(within(receiptsCard).getByText('Recent Receipts')).toBeTruthy();
			expect(within(receiptsCard).getByText('HTTP 401')).toBeTruthy();
			expect(within(receiptsCard).getByText('Missing Bearer prefix')).toBeTruthy();
		});

		await fireEvent.click(within(receiptsCard).getByRole('button', { name: 'Error details' }));
		expect(
			within(receiptsCard).getByText(/Authorization header must start with 'Bearer '/i)
		).toBeTruthy();
	});

	it('renders an explicit Retry empty state when the initial load fails instead of claiming no webhooks exist', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks/inbound') {
				return {
					error: { title: 'Internal Error', status: 500, detail: 'Database unreachable' },
					response: new Response(null, { status: 500 })
				};
			}
			return {
				data: { items: [], totalCount: 0, limit: 20, offset: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(InboundWebhooksSection);

		await waitFor(() => {
			expect(screen.getByText('Couldn’t load inbound webhooks')).toBeTruthy();
			expect(screen.getByText('Database unreachable')).toBeTruthy();
			expect(screen.getByRole('button', { name: 'Retry' })).toBeTruthy();
		});
		expect(screen.queryByText('No inbound webhooks yet')).toBeNull();
	});

	it('surfaces dismissible clipboard errors visibly when copying fails', async () => {
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText: vi.fn().mockRejectedValue(new Error('Permission denied')) },
			configurable: true
		});

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());

		await fireEvent.click(screen.getByRole('button', { name: 'Copy URL for Seerr Nudge' }));
		await waitFor(() => {
			expect(screen.getByRole('alert').textContent).toContain('Could not copy the receiver URL');
		});

		await fireEvent.click(screen.getByRole('button', { name: 'Dismiss error' }));
		await waitFor(() => {
			expect(screen.queryByRole('alert')).toBeNull();
		});
	});

	it('guards HMAC-SHA256 creation and rotation when MIRU_ENCRYPTION_KEY is unconfigured', async () => {
		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
			if (url === '/api/v1/admin/webhooks/inbound') {
				return {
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
				};
			}
			return {
				data: { items: [], totalCount: 0, limit: 20, offset: 0 },
				response: new Response(null, { status: 200 })
			};
		}) as never);

		render(InboundWebhooksSection);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Signed Hook' })).toBeTruthy();
		});
		expect(screen.getByText('MIRU_ENCRYPTION_KEY is not configured')).toBeTruthy();
		expect(screen.getByText('Key missing')).toBeTruthy();
		expect(screen.getByText(/HMAC deliveries return HTTP 401/i)).toBeTruthy();

		// Rotate Secret menu item is proactively disabled for HMAC endpoints when key is missing
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Signed Hook' }));
		const menu = await waitFor(() => screen.getByRole('menu'));
		const rotateItem = within(menu).getByRole('menuitem', { name: 'Rotate Secret' });
		expect(rotateItem.getAttribute('aria-disabled')).toBe('true');

		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Webhook/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Inbound Webhook' })).toBeTruthy()
		);

		const authGroup = screen.getByRole('radiogroup', { name: 'Authentication mode' });
		const hmacRadio = within(authGroup).getByRole('radio', { name: 'HMAC-SHA256' });
		expect((hmacRadio as HTMLButtonElement).disabled).toBe(true);
		expect(screen.getByText(/HMAC-SHA256 unavailable/i)).toBeTruthy();
	});

	it('validates inputs, creates a webhook, reveals persistent inline secret banner with uncopied guard, and expands curl snippet', async () => {
		const secret = testToken('miru_wh', { seed: 'created-secret' });
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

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

		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Webhook/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Inbound Webhook' })).toBeTruthy()
		);

		// Empty name triggers accessible inline error
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));
		await waitFor(() => {
			expect(screen.getByLabelText('Webhook Name').getAttribute('aria-invalid')).toBe('true');
			expect(screen.getByText(/Enter a name for this inbound webhook/i)).toBeTruthy();
		});
		expect(postSpy).not.toHaveBeenCalled();

		await fireEvent.input(screen.getByLabelText('Webhook Name'), {
			target: { value: 'Home Automation' }
		});
		await fireEvent.click(screen.getByLabelText(/Reported Issues/i));

		const authGroup = screen.getByRole('radiogroup', { name: 'Authentication mode' });
		await fireEvent.click(within(authGroup).getByRole('radio', { name: 'Custom Header' }));
		const headerInput = screen.getByLabelText('Custom Header Name');
		expect(headerInput.parentElement?.className).toContain('scroll-mb-6');
		await fireEvent.input(headerInput, {
			target: { value: 'Authorization' }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));
		await waitFor(() => {
			expect(screen.getByLabelText('Custom Header Name').getAttribute('aria-invalid')).toBe('true');
			expect(screen.getByText(/reserved and cannot be used/i)).toBeTruthy();
		});
		expect(postSpy).not.toHaveBeenCalled();

		await fireEvent.input(screen.getByLabelText('Custom Header Name'), {
			target: { value: 'X-Custom-Hook' }
		});
		await fireEvent.click(screen.getByRole('button', { name: 'Create Webhook' }));

		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/inbound', {
				body: {
					name: 'Home Automation',
					classifierKey: 'generic',
					allowedTopics: ['media_requests'],
					authMode: 'header_token',
					hmacScheme: 'miru_v1',
					authHeaderName: 'X-Custom-Hook',
					enabled: true
				}
			});
		});

		// Persistent inline secret banner appears (not a dismissible modal)
		const banner = await waitFor(() => screen.getByTestId('inbound-secret-banner'));
		expect(within(banner).getByTestId('inbound-secret-banner-secret').textContent?.trim()).toBe(secret);
		expect(within(banner).getByTestId('inbound-secret-banner-url').textContent?.trim()).toBe(
			`${window.location.origin}/api/v1/webhooks/inbound/inb-new`
		);

		// Dismissing before copying prompts inline confirmation; Keep open restores focus to Dismiss
		const dismissBtn = within(banner).getByRole('button', { name: 'Dismiss secret banner' });
		await fireEvent.click(dismissBtn);
		expect(within(banner).getByText(/Dismiss without copying the secret/i)).toBeTruthy();
		await fireEvent.click(within(banner).getByRole('button', { name: 'Keep open' }));
		await waitFor(() => {
			expect(document.activeElement).toBe(dismissBtn);
		});

		// Collapsed curl disclosure keeps its aria-controls target mounted in the DOM
		const curlToggle = within(banner).getByRole('button', { name: /Test connectivity with curl/i });
		expect(curlToggle.getAttribute('aria-expanded')).toBe('false');
		const controlsId = curlToggle.getAttribute('aria-controls');
		expect(controlsId).toBeTruthy();
		expect(document.getElementById(controlsId!)).not.toBeNull();

		// Auth setup cue renders monospace <code> tokens without curly quotes directly beside the secret
		const setupCueCodes = Array.from(banner.querySelectorAll('p code')).map((el) => el.textContent);
		expect(setupCueCodes).toContain('X-Custom-Hook');
		expect(within(banner).getByText(/Send this secret in the/i).closest('p')?.className).not.toContain(
			'max-w-2xl'
		);
		expect(
			within(banner).getByText(/stays until you dismiss it/i).className
		).not.toContain('max-w-2xl');

		// Expand curl snippet and copy secret -> Dismiss works immediately
		await fireEvent.click(curlToggle);
		expect(within(banner).getByLabelText('Test curl command').getAttribute('tabindex')).toBe('0');

		await fireEvent.click(within(banner).getByRole('button', { name: 'Copy Secret' }));
		await waitFor(() => expect(writeText).toHaveBeenCalledWith(secret));

		await fireEvent.click(within(banner).getByRole('button', { name: 'Dismiss secret banner' }));
		await waitFor(() => {
			expect(screen.queryByTestId('inbound-secret-banner')).toBeNull();
		});
		expect(screen.getByRole('heading', { name: 'Home Automation' })).toBeTruthy();
	});

	it('edits, rotates secret into inline banner with Bearer copy option, and deletes with hold-to-confirm', async () => {
		const rotatedSecret = testToken('miru_wh', { seed: 'rotated-secret' });
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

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

		// Edit first webhook — Save Changes stays disabled while clean and clears discard banner if reverted
		await fireEvent.click(screen.getAllByRole('button', { name: /^Edit$/i })[0]);
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: /Edit Inbound Webhook · Seerr Nudge/i })).toBeTruthy()
		);
		const saveBtn = screen.getByRole('button', { name: 'Save Changes' }) as HTMLButtonElement;
		expect(saveBtn.disabled).toBe(true);
		await fireEvent.input(screen.getByLabelText('Webhook Name'), {
			target: { value: 'Seerr Nudge Temp' }
		});
		expect(saveBtn.disabled).toBe(false);
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.getByText(/Discard unsaved changes\?/i)).toBeTruthy());
		await fireEvent.input(screen.getByLabelText('Webhook Name'), {
			target: { value: 'Seerr Nudge' }
		});
		await waitFor(() => expect(screen.queryByText(/Discard unsaved changes\?/i)).toBeNull());
		expect(saveBtn.disabled).toBe(true);

		await fireEvent.input(screen.getByLabelText('Webhook Name'), {
			target: { value: 'Seerr Nudge Renamed' }
		});
		await fireEvent.click(saveBtn);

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

		// Rotate secret via ActionMenu -> ConfirmDialog -> inline banner
		await fireEvent.click(
			screen.getByRole('button', { name: 'More actions for Seerr Nudge Renamed' })
		);
		const menu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(menu).getByRole('menuitem', { name: 'Rotate Secret' }));

		const rotateDialog = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Rotate secret for “Seerr Nudge Renamed”?' })
		);
		await fireEvent.click(within(rotateDialog).getByRole('button', { name: 'Rotate secret' }));

		const banner = await waitFor(() => screen.getByTestId('inbound-secret-banner'));
		expect(postSpy).toHaveBeenCalledWith('/api/v1/admin/webhooks/inbound/{id}/rotate-secret', {
			params: { path: { id: 'inb-1' } }
		});
		expect(within(banner).getByTestId('inbound-secret-banner-secret').textContent?.trim()).toBe(
			rotatedSecret
		);
		// Bearer mode offers one-click Copy Bearer header
		await fireEvent.click(
			within(banner).getByRole('button', { name: /Copy Bearer header/i })
		);
		await waitFor(() => expect(writeText).toHaveBeenCalledWith(`Bearer ${rotatedSecret}`));

		await fireEvent.click(within(banner).getByRole('button', { name: 'Dismiss secret banner' }));

		// Delete via ActionMenu -> ConfirmPopover (holdToConfirm)
		await fireEvent.click(
			screen.getByRole('button', { name: 'More actions for Seerr Nudge Renamed' })
		);
		const deleteMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(deleteMenu).getByRole('menuitem', { name: 'Delete' }));
		const confirmation = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Delete inbound webhook “Seerr Nudge Renamed”?' })
		);
		await fireEvent.pointerDown(
			within(confirmation).getByRole('button', { name: 'Hold to delete webhook' }),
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

	it('resets uncopied-secret guard when rotating a second webhook while a copied banner is open', async () => {
		const secretA = testToken('miru_wh', { seed: 'rotate-a' });
		const secretB = testToken('miru_wh', { seed: 'rotate-b' });
		const writeText = vi.fn().mockResolvedValue(undefined);
		Object.defineProperty(navigator, 'clipboard', {
			value: { writeText },
			configurable: true
		});

		vi.spyOn(api, 'POST')
			.mockResolvedValueOnce({
				data: { endpoint: makeEndpoint({ secretPrefix: secretA.slice(0, 12) }), secret: secretA },
				response: new Response(null, { status: 200 })
			} as never)
			.mockResolvedValueOnce({
				data: {
					endpoint: makeEndpoint({
						id: 'inb-2',
						name: 'Issues Bot',
						secretPrefix: secretB.slice(0, 12)
					}),
					secret: secretB
				},
				response: new Response(null, { status: 200 })
			} as never);

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());

		// Rotate webhook A and copy its secret
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Seerr Nudge' }));
		await fireEvent.click(within(await waitFor(() => screen.getByRole('menu'))).getByRole('menuitem', { name: 'Rotate Secret' }));
		await fireEvent.click(
			within(await waitFor(() => screen.getByRole('dialog', { name: 'Rotate secret for “Seerr Nudge”?' }))).getByRole('button', { name: 'Rotate secret' })
		);
		const bannerA = await waitFor(() => screen.getByTestId('inbound-secret-banner'));
		await fireEvent.click(within(bannerA).getByRole('button', { name: 'Copy Secret' }));
		await waitFor(() => expect(writeText).toHaveBeenCalledWith(secretA));

		// Without dismissing banner A, rotate webhook B -> uncopied guard MUST re-arm for secret B
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Issues Bot' }));
		await fireEvent.click(within(await waitFor(() => screen.getByRole('menu'))).getByRole('menuitem', { name: 'Rotate Secret' }));
		await fireEvent.click(
			within(await waitFor(() => screen.getByRole('dialog', { name: 'Rotate secret for “Issues Bot”?' }))).getByRole('button', { name: 'Rotate secret' })
		);
		const bannerB = await waitFor(() => {
			const el = screen.getByTestId('inbound-secret-banner');
			expect(within(el).getByTestId('inbound-secret-banner-secret').textContent?.trim()).toBe(secretB);
			return el;
		});

		await fireEvent.click(within(bannerB).getByRole('button', { name: 'Dismiss secret banner' }));
		expect(within(bannerB).getByText(/Dismiss without copying the secret/i)).toBeTruthy();
	});

	it('warns before replacing an open uncopied secret on rotate or create and uses create-specific discard copy', async () => {
		const secretA = testToken('miru_wh', { seed: 'uncopied-a' });
		const secretB = testToken('miru_wh', { seed: 'uncopied-b' });

		vi.spyOn(api, 'POST')
			.mockResolvedValueOnce({
				data: { endpoint: makeEndpoint({ secretPrefix: secretA.slice(0, 12) }), secret: secretA },
				response: new Response(null, { status: 200 })
			} as never)
			.mockResolvedValueOnce({
				data: {
					endpoint: makeEndpoint({
						id: 'inb-2',
						name: 'Issues Bot',
						secretPrefix: secretB.slice(0, 12)
					}),
					secret: secretB
				},
				response: new Response(null, { status: 200 })
			} as never);

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());

		// Previewing auth modes in Create without typing does not trigger discard prompt; typing shows create copy
		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Webhook/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Inbound Webhook' })).toBeTruthy()
		);
		const authGroup = screen.getByRole('radiogroup', { name: 'Authentication mode' });
		await fireEvent.click(within(authGroup).getByRole('radio', { name: 'Custom Header' }));
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() =>
			expect(screen.queryByRole('heading', { name: 'Add Inbound Webhook' })).toBeNull()
		);

		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Webhook/i }));
		await waitFor(() =>
			expect(screen.getByRole('heading', { name: 'Add Inbound Webhook' })).toBeTruthy()
		);
		await fireEvent.input(screen.getByLabelText('Webhook Name'), { target: { value: 'Draft Hook' } });
		await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
		await waitFor(() => expect(screen.getByText(/Discard new webhook\?/i)).toBeTruthy());
		await fireEvent.click(screen.getByRole('button', { name: 'Discard' }));
		await waitFor(() =>
			expect(screen.queryByRole('heading', { name: 'Add Inbound Webhook' })).toBeNull()
		);

		// Rotate Seerr Nudge without copying -> banner opens, Add Inbound Webhook demotes from primary
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Seerr Nudge' }));
		await fireEvent.click(
			within(await waitFor(() => screen.getByRole('menu'))).getByRole('menuitem', {
				name: 'Rotate Secret'
			})
		);
		await fireEvent.click(
			within(
				await waitFor(() =>
					screen.getByRole('dialog', { name: 'Rotate secret for “Seerr Nudge”?' })
				)
			).getByRole('button', { name: 'Rotate secret' })
		);
		await waitFor(() => screen.getByTestId('inbound-secret-banner'));

		// Opening Create while secret is uncopied shows a 44px mobile confirmation row and accessible submit validation
		await fireEvent.click(screen.getByRole('button', { name: /Add Inbound Webhook/i }));
		const createDialog = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Add Inbound Webhook' })
		);
		expect(
			within(createDialog).getByText(/Uncopied secret for “Seerr Nudge” is still open\./i)
		).toBeTruthy();
		const replaceCheckbox = within(createDialog).getByRole('checkbox', {
			name: /Replace uncopied secret for “Seerr Nudge”/i
		}) as HTMLInputElement;
		expect(replaceCheckbox.closest('label')?.className).toContain('min-h-11');

		await fireEvent.input(within(createDialog).getByLabelText('Webhook Name'), {
			target: { value: 'Second Hook' }
		});
		const createForm = createDialog.querySelector('form')!;
		await fireEvent.submit(createForm);
		await waitFor(() => {
			expect(replaceCheckbox.getAttribute('aria-invalid')).toBe('true');
			expect(document.activeElement).toBe(replaceCheckbox);
			expect(
				within(createDialog).getByText(
					/Confirm replacing the uncopied secret for “Seerr Nudge” before creating another webhook\./i
				)
			).toBeTruthy();
		});
		await fireEvent.click(replaceCheckbox);
		await waitFor(() => {
			expect(replaceCheckbox.getAttribute('aria-invalid')).toBeNull();
			expect(
				within(createDialog).queryByText(
					/Confirm replacing the uncopied secret for “Seerr Nudge” before creating another webhook\./i
				)
			).toBeNull();
		});
		await fireEvent.click(within(createDialog).getByRole('button', { name: 'Cancel' }));
		await fireEvent.click(within(createDialog).getByRole('button', { name: 'Discard' }));

		// Opening Rotate on Issues Bot while Seerr Nudge secret is uncopied warns explicitly
		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Issues Bot' }));
		await fireEvent.click(
			within(await waitFor(() => screen.getByRole('menu'))).getByRole('menuitem', {
				name: 'Rotate Secret'
			})
		);
		const rotateDialogB = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Rotate secret for “Issues Bot”?' })
		);
		expect(
			within(rotateDialogB).getByText(/Uncopied secret for “Seerr Nudge” will be lost\./i)
		).toBeTruthy();
		await fireEvent.click(
			within(rotateDialogB).getByRole('button', { name: 'Replace secret & rotate' })
		);
		await waitFor(() => {
			expect(screen.getByTestId('inbound-secret-banner-secret').textContent?.trim()).toBe(secretB);
		});
	});

	it('places Failed second in receipt filters, shows a loading skeleton before first load, surfaces IGNORED reasons, and offers Retry on refetch errors', async () => {
		let resolveInitialReceipts: ((v: unknown) => void) | null = null;
		let receiptRequestCount = 0;

		vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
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
			if (url === '/api/v1/admin/webhooks/inbound/receipts') {
				receiptRequestCount += 1;
				if (receiptRequestCount === 1) {
					return await new Promise((resolve) => {
						resolveInitialReceipts = resolve;
					});
				}
				return {
					error: { title: 'Unavailable', status: 503, detail: 'Receipts backend busy' },
					response: new Response(null, { status: 503 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		render(InboundWebhooksSection);

		// Only a single Refresh button exists (on Recent Receipts, not duplicated in top Inbound header)
		await waitFor(() => expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy());
		expect(screen.getAllByRole('button', { name: /^Refresh$/i })).toHaveLength(1);

		const receiptsCard = screen.getByTestId('inbound-webhook-receipts-card');
		// Loading skeleton renders instead of false "No receipts yet"
		expect(within(receiptsCard).getByText('Loading recent inbound webhook receipts…')).toBeTruthy();
		expect(within(receiptsCard).queryByText('No receipts yet')).toBeNull();

		// Status filter puts Failed directly after All
		const statusGroup = within(receiptsCard).getByRole('radiogroup', { name: 'Receipt status' });
		const labels = within(statusGroup)
			.getAllByRole('radio')
			.map((el) => el.textContent?.trim());
		expect(labels).toEqual(['All', 'Failed', 'Accepted', 'Test Ping', 'Ignored']);

		// Resolve initial load with an IGNORED receipt bearing a specific outcome code
		resolveInitialReceipts!({
			data: {
				items: [
					makeReceipt({
						id: 'rcpt-ignored',
						status: 'IGNORED',
						httpStatus: 202,
						outcomeCode: 'topic_not_allowed',
						errorMessage: null
					})
				],
				totalCount: 1,
				limit: 20,
				offset: 0
			},
			response: new Response(null, { status: 200 })
		});

		await waitFor(() => {
			expect(within(receiptsCard).getByText('Topic not allowed')).toBeTruthy();
		});

		// Switching filter when API fails shows inline alert with Retry button and clean sentence spacing
		await fireEvent.click(within(statusGroup).getByRole('radio', { name: 'Failed' }));
		await waitFor(() => {
			const alert = within(receiptsCard).getByRole('alert');
			expect(alert.textContent).toContain('Receipts backend busy Showing previous results.');
			expect(within(alert).getByRole('button', { name: 'Retry' })).toBeTruthy();
		});
	});

	it('resets receipts pagination on deletion, clamps out-of-range pages, and refreshes endpoints on Refresh or tab return', async () => {
		let endpointFetchCount = 0;
		let totalReceipts = 25;
		const seenOffsets: number[] = [];

		vi.spyOn(api, 'GET').mockImplementation((async (url: string, opts?: { params?: { query?: { offset?: number } } }) => {
			if (url === '/api/v1/admin/webhooks/inbound') {
				endpointFetchCount += 1;
				return {
					data: {
						endpoints: [
							makeEndpoint({
								lastEventLabel: endpointFetchCount === 1 ? null : 'test_ping',
								lastReceivedAtMs: endpointFetchCount === 1 ? null : 1_700_000_500_000
							}),
							makeEndpoint({
								id: 'inb-2',
								name: 'Issues Bot',
								receiverPath: '/api/v1/webhooks/inbound/inb-2',
								lastEventLabel: 'generic:reported_issues'
							})
						],
						encryptionKeyConfigured: true,
						availableClassifiers: ['generic']
					},
					response: new Response(null, { status: 200 })
				};
			}
			if (url === '/api/v1/admin/webhooks/inbound/receipts') {
				const requestedOffset = opts?.params?.query?.offset ?? 0;
				seenOffsets.push(requestedOffset);
				const items =
					requestedOffset < totalReceipts
						? [
								makeReceipt({
									id: `rcpt-${requestedOffset}`,
									status: 'ACCEPTED',
									httpStatus: 202,
									outcomeCode: 'accepted',
									errorMessage: null
								})
							]
						: [];
				return {
					data: {
						items,
						totalCount: totalReceipts,
						limit: 20,
						offset: requestedOffset
					},
					response: new Response(null, { status: 200 })
				};
			}
			return { data: {}, response: new Response(null, { status: 200 }) };
		}) as never);

		vi.spyOn(api, 'DELETE').mockResolvedValueOnce({
			response: new Response(null, { status: 204 })
		} as never);

		render(InboundWebhooksSection);
		await waitFor(() => expect(screen.getByText('Never received')).toBeTruthy());

		const receiptsCard = screen.getByTestId('inbound-webhook-receipts-card');
		await waitFor(() => {
			expect(within(receiptsCard).getByRole('button', { name: 'Next' })).toBeTruthy();
		});

		// Clicking Refresh refreshes both receipts AND endpoints (updating Last event)
		await fireEvent.click(within(receiptsCard).getByRole('button', { name: 'Refresh' }));
		await waitFor(() => {
			expect(endpointFetchCount).toBe(2);
			expect(screen.getByText('Last event: Test ping')).toBeTruthy();
		});

		// Returning to a visible browser tab also refreshes endpoints & receipts
		Object.defineProperty(document, 'visibilityState', {
			value: 'visible',
			configurable: true
		});
		document.dispatchEvent(new Event('visibilitychange'));
		await waitFor(() => {
			expect(endpointFetchCount).toBe(3);
		});

		// Advance to page 2 (offset = 20), wait for page 2 to settle, then prune totalReceipts to 15 and refresh -> auto-clamps to offset 0
		await fireEvent.click(within(receiptsCard).getByRole('button', { name: 'Next' }));
		await waitFor(() => {
			expect(within(receiptsCard).getByText('Showing 21–21 of 25')).toBeTruthy();
			expect((within(receiptsCard).getByRole('button', { name: 'Refresh' }) as HTMLButtonElement).disabled).toBe(false);
		});

		totalReceipts = 15;
		await fireEvent.click(within(receiptsCard).getByRole('button', { name: 'Refresh' }));
		await waitFor(() => {
			expect(seenOffsets[seenOffsets.length - 1]).toBe(0);
			expect((within(receiptsCard).getByRole('button', { name: 'Refresh' }) as HTMLButtonElement).disabled).toBe(false);
		});

		// Advance to page 2 again under "All webhooks" and delete an endpoint -> resets offset to 0
		totalReceipts = 25;
		await fireEvent.click(within(receiptsCard).getByRole('button', { name: 'Refresh' }));
		await waitFor(() => {
			expect((within(receiptsCard).getByRole('button', { name: 'Next' }) as HTMLButtonElement).disabled).toBe(false);
		});
		await fireEvent.click(within(receiptsCard).getByRole('button', { name: 'Next' }));
		await waitFor(() => {
			expect(within(receiptsCard).getByText('Showing 21–21 of 25')).toBeTruthy();
		});

		await fireEvent.click(screen.getByRole('button', { name: 'More actions for Issues Bot' }));
		const deleteMenu = await waitFor(() => screen.getByRole('menu'));
		await fireEvent.click(within(deleteMenu).getByRole('menuitem', { name: 'Delete' }));
		const confirmation = await waitFor(() =>
			screen.getByRole('dialog', { name: 'Delete inbound webhook “Issues Bot”?' })
		);
		await fireEvent.pointerDown(
			within(confirmation).getByRole('button', { name: 'Hold to delete webhook' }),
			{ button: 0, pointerType: 'mouse', pointerId: 1 }
		);

		await waitFor(
			() => {
				expect(seenOffsets[seenOffsets.length - 1]).toBe(0);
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

	it('keeps aria-controls valid before click and lazily mounts InboundWebhooksSection without refetching on return', async () => {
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
			if (url === '/api/v1/admin/webhooks/inbound/receipts') {
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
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

		// aria-controls target exists in DOM even before Inbound tab is clicked
		const directionTabs = screen.getByRole('tablist', { name: 'Webhook direction' });
		const inboundTab = within(directionTabs).getByRole('tab', { name: /Inbound/i });
		expect(document.getElementById(inboundTab.getAttribute('aria-controls') ?? '')).not.toBeNull();

		await fireEvent.click(inboundTab);

		await waitFor(() => {
			expect(screen.getByRole('heading', { name: 'Inbound Webhooks' })).toBeTruthy();
			expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy();
		});
		expect(inboundCalls()).toBe(1);

		await fireEvent.click(within(directionTabs).getByRole('tab', { name: /Outbound/i }));
		await fireEvent.click(within(directionTabs).getByRole('tab', { name: /Inbound/i }));
		expect(screen.getByRole('heading', { name: 'Seerr Nudge' })).toBeTruthy();
		expect(inboundCalls()).toBe(1);
	});

	it('hides Seerr copy in Inbound Webhooks header, empty state, and composer modal when seerrIntegration is disabled', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			seerrIntegration: false
		};
		capabilitiesStore.loaded = true;
		try {
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/webhooks/inbound') {
					return {
						data: {
							endpoints: [],
							encryptionKeyConfigured: true,
							availableClassifiers: ['generic', 'silo']
						},
						response: new Response(null, { status: 200 })
					};
				}
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}) as never);

			render(InboundWebhooksSection);

			await waitFor(() => expect(screen.getByText('No inbound webhooks yet')).toBeTruthy());
			expect(document.body.textContent).not.toContain('Seerr');

			await fireEvent.click(screen.getByRole('button', { name: 'Add Inbound Webhook' }));
			const dialog = await waitFor(() =>
				screen.getByRole('dialog', { name: 'Add Inbound Webhook' })
			);
			expect(dialog.textContent).not.toContain('Seerr');
			const nameInput = within(dialog).getByLabelText('Webhook Name') as HTMLInputElement;
			expect(nameInput.placeholder).not.toContain('Seerr');
		} finally {
			capabilitiesStore.reset();
		}
	});

	it('hides disabled media_requests and reported_issues topics in composer and falls back to library_catalog', async () => {
		capabilitiesStore.features = {
			...capabilitiesStore.features,
			mediaRequests: false,
			reportedIssues: false
		};
		capabilitiesStore.loaded = true;
		try {
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/webhooks/inbound') {
					return {
						data: {
							endpoints: [],
							encryptionKeyConfigured: true,
							availableClassifiers: ['generic']
						},
						response: new Response(null, { status: 200 })
					};
				}
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}) as never);
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
				data: {
					endpoint: makeEndpoint({ allowedTopics: ['library_catalog'] }),
					secret: testToken('inb-gated')
				},
				response: new Response(null, { status: 201 })
			} as never);

			render(InboundWebhooksSection);
			await waitFor(() => expect(screen.getByText('No inbound webhooks yet')).toBeTruthy());

			await fireEvent.click(screen.getByRole('button', { name: 'Add Inbound Webhook' }));
			const dialog = await waitFor(() =>
				screen.getByRole('dialog', { name: 'Add Inbound Webhook' })
			);
			expect(within(dialog).queryByText('Media Requests')).toBeNull();
			expect(within(dialog).queryByText('Reported Issues')).toBeNull();
			expect(within(dialog).getByText('Library Catalog')).toBeTruthy();

			await fireEvent.input(within(dialog).getByLabelText('Webhook Name'), {
				target: { value: 'Catalog Hook' }
			});
			await fireEvent.click(within(dialog).getByRole('button', { name: 'Create Webhook' }));

			await waitFor(() =>
				expect(postSpy).toHaveBeenCalledWith(
					'/api/v1/admin/webhooks/inbound',
					expect.objectContaining({
						body: expect.objectContaining({
							allowedTopics: ['library_catalog']
						})
					})
				)
			);
		} finally {
			capabilitiesStore.reset();
		}
	});

	it('reconciles cold-load Create modal topics when capabilities resolve disabled and keeps unchecked legacy topics mounted in Edit mode', async () => {
		try {
			// Start with capabilities NOT yet loaded (cold load)
			capabilitiesStore.reset();
			const legacyEndpoint = makeEndpoint({
				id: 'inb-legacy',
				name: 'Legacy Hook',
				allowedTopics: ['media_requests', 'library_catalog']
			});
			vi.spyOn(api, 'GET').mockImplementation((async (url: string) => {
				if (url === '/api/v1/admin/webhooks/inbound') {
					return {
						data: {
							endpoints: [legacyEndpoint],
							encryptionKeyConfigured: true,
							availableClassifiers: ['generic']
						},
						response: new Response(null, { status: 200 })
					};
				}
				return {
					data: { items: [], totalCount: 0, limit: 20, offset: 0 },
					response: new Response(null, { status: 200 })
				};
			}) as never);
			const postSpy = vi.spyOn(api, 'POST').mockResolvedValue({
				data: {
					endpoint: makeEndpoint({ id: 'inb-cold', allowedTopics: ['library_catalog'] }),
					secret: testToken('inb-cold')
				},
				response: new Response(null, { status: 201 })
			} as never);

			render(InboundWebhooksSection);
			await waitFor(() => expect(screen.getByRole('heading', { name: 'Legacy Hook' })).toBeTruthy());

			// 1. Open Create modal BEFORE capabilities resolve, then resolve with requests+issues disabled
			await fireEvent.click(screen.getByRole('button', { name: 'Add Inbound Webhook' }));
			const createDialog = await waitFor(() =>
				screen.getByRole('dialog', { name: 'Add Inbound Webhook' })
			);
			capabilitiesStore.features = {
				...capabilitiesStore.features,
				mediaRequests: false,
				reportedIssues: false
			};
			capabilitiesStore.loaded = true;

			await waitFor(() => {
				expect(within(createDialog).queryByText('Media Requests')).toBeNull();
			});
			await fireEvent.input(within(createDialog).getByLabelText('Webhook Name'), {
				target: { value: 'Cold Catalog Hook' }
			});
			await fireEvent.click(within(createDialog).getByRole('button', { name: 'Create Webhook' }));
			await waitFor(() =>
				expect(postSpy).toHaveBeenCalledWith(
					'/api/v1/admin/webhooks/inbound',
					expect.objectContaining({
						body: expect.objectContaining({
							allowedTopics: ['library_catalog']
						})
					})
				)
			);

			// 2. Edit legacy endpoint: unchecking disabled Media Requests topic keeps its checkbox mounted for undo before save
			await fireEvent.click(screen.getAllByRole('button', { name: /^Edit$/i })[0]);
			const editDialog = await waitFor(() =>
				screen.getByRole('dialog', { name: /Edit Inbound Webhook · Legacy Hook/i })
			);
			const mediaReqLabel = within(editDialog).getByText('Media Requests');
			await fireEvent.click(mediaReqLabel);
			// Still mounted so keyboard focus isn't lost and user can re-check before saving
			expect(within(editDialog).getByText('Media Requests')).toBeTruthy();
		} finally {
			capabilitiesStore.reset();
		}
	});
});
