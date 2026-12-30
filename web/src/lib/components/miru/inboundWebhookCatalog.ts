import type {
	InboundWebhookAuthMode,
	InboundWebhookEndpointDto,
	InboundWebhookTopic
} from '$api/types';

export interface InboundTopicOption {
	readonly value: InboundWebhookTopic;
	readonly label: string;
	readonly description: string;
}

export interface InboundAuthModeOption {
	readonly value: InboundWebhookAuthMode;
	readonly label: string;
	readonly shortLabel: string;
	readonly hint: string;
}

export const INBOUND_TOPIC_OPTIONS: ReadonlyArray<InboundTopicOption> = [
	{
		value: 'media_requests',
		label: 'Media Requests',
		description: 'Nudges Miru to sync media requests from configured request sources.'
	},
	{
		value: 'reported_issues',
		label: 'Reported Issues',
		description: 'Nudges Miru to sync reported playback and media issues.'
	}
];

export const INBOUND_TOPIC_LABELS: Record<InboundWebhookTopic, string> = {
	media_requests: 'Media Requests',
	reported_issues: 'Reported Issues'
};

export const INBOUND_AUTH_MODE_OPTIONS: ReadonlyArray<InboundAuthModeOption> = [
	{
		value: 'bearer_token',
		label: 'Bearer Token',
		shortLabel: 'Bearer',
		hint: 'Authenticates via Authorization: Bearer <secret>. Stored as a one-way SHA-256 hash.'
	},
	{
		value: 'header_token',
		label: 'Custom Header',
		shortLabel: 'Custom Header',
		hint: 'Authenticates via a dedicated HTTP header such as X-Webhook-Token. Stored as a one-way SHA-256 hash.'
	},
	{
		value: 'hmac_sha256',
		label: 'HMAC-SHA256',
		shortLabel: 'HMAC-SHA256',
		hint: 'Verifies X-Miru-Timestamp and X-Miru-Signature-256 (sha256=<hex> over "<ts>.<raw-body>"). Requires MIRU_ENCRYPTION_KEY.'
	}
];

export const RESERVED_INBOUND_AUTH_HEADERS: ReadonlySet<string> = new Set([
	'authorization',
	'cookie',
	'host',
	'content-type',
	'content-length',
	'content-encoding',
	'transfer-encoding',
	'origin',
	'referer',
	'forwarded',
	'proxy-authorization',
	'x-real-ip',
	'x-api-key'
]);

const HEADER_NAME_PATTERN = /^[A-Za-z0-9-]{3,64}$/;

export function validateInboundAuthHeaderName(raw: string): string | null {
	const trimmed = raw.trim();
	if (!trimmed) {
		return 'Enter a custom header name such as X-Webhook-Token.';
	}
	if (!HEADER_NAME_PATTERN.test(trimmed)) {
		return 'Header name must be 3–64 characters using only ASCII letters, digits, and hyphens.';
	}
	const lower = trimmed.toLowerCase();
	if (
		RESERVED_INBOUND_AUTH_HEADERS.has(lower) ||
		lower.startsWith('x-forwarded-') ||
		lower.startsWith('x-miru-')
	) {
		return `Header '${trimmed}' is reserved and cannot be used for inbound webhook authentication.`;
	}
	return null;
}

export function composeInboundReceiverUrl(receiverPath: string, origin?: string): string {
	const base =
		origin ??
		(typeof window !== 'undefined' && window.location?.origin ? window.location.origin : '');
	if (!base) return receiverPath;
	try {
		return new URL(receiverPath, base).toString();
	} catch {
		return `${base.replace(/\/$/, '')}${receiverPath.startsWith('/') ? receiverPath : `/${receiverPath}`}`;
	}
}

export function formatInboundAuthBadge(
	endpoint: Pick<InboundWebhookEndpointDto, 'authMode' | 'authHeaderName'>
): string {
	switch (endpoint.authMode) {
		case 'bearer_token':
			return 'Bearer';
		case 'header_token':
			return endpoint.authHeaderName ? `Header: ${endpoint.authHeaderName}` : 'Custom Header';
		case 'hmac_sha256':
			return 'HMAC-SHA256';
	}
}

export function formatInboundClassifierLabel(classifierKey: string): string {
	if (classifierKey === 'generic') return 'Generic';
	return classifierKey
		.split(/[-_]+/)
		.filter(Boolean)
		.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
		.join(' ');
}

export function buildInboundAuthUsageHint(
	endpoint: Pick<InboundWebhookEndpointDto, 'authMode' | 'authHeaderName'>,
	secret: string,
	receiverUrl: string
): { summary: string; testCommand: string } {
	switch (endpoint.authMode) {
		case 'bearer_token':
			return {
				summary: 'Send the secret in the Authorization header using the Bearer scheme.',
				testCommand: `curl -X POST '${receiverUrl}' \\\n  -H 'Authorization: Bearer ${secret}' \\\n  -H 'X-Miru-Test: true'`
			};
		case 'header_token': {
			const headerName = endpoint.authHeaderName || 'X-Webhook-Token';
			return {
				summary: `Send the secret in the ${headerName} header on every webhook request.`,
				testCommand: `curl -X POST '${receiverUrl}' \\\n  -H '${headerName}: ${secret}' \\\n  -H 'X-Miru-Test: true'`
			};
		}
		case 'hmac_sha256':
			return {
				summary:
					'Sign "<unix-seconds>.<raw-body>" with HMAC-SHA256 using this secret and send X-Miru-Timestamp plus X-Miru-Signature-256: sha256=<hex>.',
				testCommand:
					`TS=$(date +%s)\nBODY='{}'\nSIG=$(printf '%s.%s' "$TS" "$BODY" | openssl dgst -sha256 -hmac '${secret}' | awk '{print $2}')\ncurl -X POST '${receiverUrl}' \\\n  -H 'Content-Type: application/json' \\\n  -H "X-Miru-Timestamp: $TS" \\\n  -H "X-Miru-Signature-256: sha256=$SIG" \\\n  -H 'X-Miru-Test: true' \\\n  --data-raw "$BODY"`
			};
	}
}
