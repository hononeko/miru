import type {
	InboundWebhookAuthMode,
	InboundWebhookEndpointDto,
	InboundWebhookReceiptStatus,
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
		description: 'Triggers an immediate sync of media requests from configured request sources.'
	},
	{
		value: 'reported_issues',
		label: 'Reported Issues',
		description: 'Triggers an immediate sync of reported playback and media issues.'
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
		hint: 'Send Authorization: Bearer <secret> on each request. Stored as a one-way SHA-256 hash.'
	},
	{
		value: 'header_token',
		label: 'Custom Header',
		shortLabel: 'Custom Header',
		hint: 'Send the secret in a dedicated HTTP header such as X-Webhook-Token. Stored as a one-way SHA-256 hash.'
	},
	{
		value: 'hmac_sha256',
		label: 'HMAC-SHA256',
		shortLabel: 'HMAC-SHA256',
		hint: 'Signs "<unix-seconds>.<raw-body>" using X-Miru-Timestamp and X-Miru-Signature-256. Requires MIRU_ENCRYPTION_KEY.'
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

const KNOWN_EVENT_LABELS: Record<string, string> = {
	test_ping: 'Test ping',
	generic: 'General sync nudge',
	'generic:media_requests': 'Media requests',
	'generic:reported_issues': 'Reported issues',
	media_requests: 'Media requests',
	reported_issues: 'Reported issues'
};

const KNOWN_OUTCOME_LABELS: Record<string, string> = {
	accepted: 'Sync triggered',
	relayed: 'Relayed to leader',
	test_ping: 'Test ping',
	ignored: 'Ignored',
	topic_not_allowed: 'Topic not allowed',
	no_matching_topics: 'No matching topics',
	unrecognized_event: 'Unrecognized event',
	disabled: 'Webhook disabled',
	missing_auth_header: 'Auth header missing',
	invalid_auth_scheme: 'Missing Bearer prefix',
	invalid_credentials: 'Invalid credentials',
	missing_hmac_headers: 'HMAC headers missing',
	invalid_hmac_timestamp: 'Expired timestamp',
	malformed_hmac_signature: 'Malformed signature',
	decrypt_error: 'Encryption key error',
	rate_limited: 'Rate limited',
	payload_too_large: 'Payload too large',
	unsupported_encoding: 'Unsupported encoding',
	relay_failed: 'Leader relay failed',
	coordinator_unavailable: 'Coordinator busy'
};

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
		return `Header “${trimmed}” is reserved and cannot be used for inbound webhook authentication.`;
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

/**
 * Splits a composed receiver URL into a truncatable prefix and a fixed trailing `/<id>` segment
 * so narrow phone viewports always keep the unique webhook identifier visible.
 */
export function splitInboundReceiverUrl(fullUrl: string): { prefix: string; tail: string } {
	const slashIdx = fullUrl.lastIndexOf('/');
	if (slashIdx <= 0 || slashIdx >= fullUrl.length - 1) {
		return { prefix: fullUrl, tail: '' };
	}
	return {
		prefix: fullUrl.slice(0, slashIdx),
		tail: fullUrl.slice(slashIdx)
	};
}

/**
 * Formats a compact middle-truncated display string for narrow phone rows while keeping both
 * the host and the unique trailing endpoint identifier recognizable.
 */
export function formatCompactInboundReceiverUrl(fullUrl: string): string {
	const { tail } = splitInboundReceiverUrl(fullUrl);
	const rawId = tail.replace(/^\//, '');
	if (!rawId) return fullUrl;
	const shortId = rawId.length > 16 ? `…${rawId.slice(-12)}` : rawId;
	try {
		const parsed = new URL(fullUrl);
		return `${parsed.host}/…/${shortId}`;
	} catch {
		return `…/${shortId}`;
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

export function formatInboundAuthModeName(authMode: InboundWebhookAuthMode): string {
	switch (authMode) {
		case 'bearer_token':
			return 'Bearer Token';
		case 'header_token':
			return 'Custom Header';
		case 'hmac_sha256':
			return 'HMAC-SHA256';
	}
}

function humanizeToken(raw: string): string {
	return raw
		.split(/[-_:]+/)
		.filter(Boolean)
		.map((part) => part.charAt(0).toUpperCase() + part.slice(1).toLowerCase())
		.join(' ');
}

export function formatInboundClassifierLabel(classifierKey: string): string {
	if (classifierKey === 'generic') return 'Generic';
	return humanizeToken(classifierKey);
}

export function formatInboundEventLabel(eventLabel: string | null | undefined): string | null {
	if (!eventLabel) return null;
	const trimmed = eventLabel.trim();
	if (!trimmed) return null;
	const key = trimmed.toLowerCase();
	if (key in KNOWN_EVENT_LABELS) {
		return KNOWN_EVENT_LABELS[key];
	}
	if (key.includes(':')) {
		const [, suffix] = key.split(':', 2);
		if (suffix && suffix in KNOWN_EVENT_LABELS) {
			return KNOWN_EVENT_LABELS[suffix];
		}
	}
	const words = humanizeToken(trimmed);
	return words ? `${words.charAt(0).toUpperCase()}${words.slice(1).toLowerCase()}` : trimmed;
}

export function formatInboundSourceLabel(
	sourceType: string | null | undefined,
	sourceInstanceId: string | null | undefined
): string | null {
	if (!sourceType) return null;
	const provider = humanizeToken(sourceType);
	const instance = sourceInstanceId?.trim();
	if (!instance || instance.toLowerCase() === 'default') {
		return `Source: ${provider}`;
	}
	return `Source: ${provider} (${instance})`;
}

export function formatInboundReceiptStatusLabel(status: InboundWebhookReceiptStatus): string {
	switch (status) {
		case 'ACCEPTED':
			return 'Accepted';
		case 'TEST_PING':
			return 'Test Ping';
		case 'IGNORED':
			return 'Ignored';
		case 'FAILED':
			return 'Failed';
	}
}

export function formatInboundReceiptStatusTone(
	status: InboundWebhookReceiptStatus
): 'success' | 'neutral' | 'danger' {
	switch (status) {
		case 'ACCEPTED':
		case 'TEST_PING':
			return 'success';
		case 'IGNORED':
			return 'neutral';
		case 'FAILED':
			return 'danger';
	}
}

export function formatInboundReceiptOutcomeLabel(outcomeCode: string): string {
	const key = outcomeCode.trim().toLowerCase();
	return KNOWN_OUTCOME_LABELS[key] ?? humanizeToken(outcomeCode);
}

export function buildInboundAuthSetupCue(
	endpoint: Pick<InboundWebhookEndpointDto, 'authMode' | 'authHeaderName'>
): string {
	switch (endpoint.authMode) {
		case 'bearer_token':
			return 'Send header Authorization: Bearer <secret> (in Seerr’s Authorization Header field, paste “Bearer <secret>”).';
		case 'header_token': {
			const headerName = endpoint.authHeaderName || 'X-Webhook-Token';
			return `Send this secret in the ${headerName} HTTP header on each incoming request.`;
		}
		case 'hmac_sha256':
			return 'Sign "<unix-seconds>.<raw-body>" with HMAC-SHA256 using this secret and send X-Miru-Timestamp plus X-Miru-Signature-256: sha256=<hex>.';
	}
}

export function buildInboundAuthUsageHint(
	endpoint: Pick<InboundWebhookEndpointDto, 'authMode' | 'authHeaderName'>,
	secret: string,
	receiverUrl: string
): { summary: string; testCommand: string } {
	const testOutcomeNote =
		'Run this snippet to verify connectivity. X-Miru-Test: true returns HTTP 200 and records a Test Ping in Recent Receipts without triggering a sync.';
	switch (endpoint.authMode) {
		case 'bearer_token':
			return {
				summary: testOutcomeNote,
				testCommand: `curl -X POST '${receiverUrl}' \\\n  -H 'Authorization: Bearer ${secret}' \\\n  -H 'X-Miru-Test: true'`
			};
		case 'header_token': {
			const headerName = endpoint.authHeaderName || 'X-Webhook-Token';
			return {
				summary: testOutcomeNote,
				testCommand: `curl -X POST '${receiverUrl}' \\\n  -H '${headerName}: ${secret}' \\\n  -H 'X-Miru-Test: true'`
			};
		}
		case 'hmac_sha256':
			return {
				summary: testOutcomeNote,
				testCommand:
					`TS=$(date +%s)\nBODY='{}'\nSIG=$(printf '%s.%s' "$TS" "$BODY" \\\n  | openssl dgst -sha256 -hmac '${secret}' \\\n  | awk '{print $2}')\ncurl -X POST '${receiverUrl}' \\\n  -H 'Content-Type: application/json' \\\n  -H "X-Miru-Timestamp: $TS" \\\n  -H "X-Miru-Signature-256: sha256=$SIG" \\\n  -H 'X-Miru-Test: true' \\\n  --data-raw "$BODY"`
			};
	}
}
