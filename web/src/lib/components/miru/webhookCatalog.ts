import type { WebhookEventType, WebhookServerScope } from '$api/types';
import { getProviderDisplayName } from '$lib/providers/core';

export type ScopeableServer = {
	id?: string | null;
	slug?: string | null;
	name: string;
	serverType: string;
	configured: boolean;
};

export type EventMeta = {
	key: WebhookEventType;
	label: string;
	description: string;
};

export type EventGroup = {
	id: string;
	label: string;
	events: ReadonlyArray<EventMeta>;
};

export type WebhookPreset = {
	id: string;
	label: string;
	description: string;
	events: ReadonlyArray<WebhookEventType>;
};

export const SERVER_SCOPE_OPTIONS: ReadonlyArray<{ value: WebhookServerScope; label: string }> = [
	{ value: 'ALL', label: 'All servers' },
	{ value: 'SELECTED', label: 'Selected servers' }
];

export const CONFIGURABLE_EVENT_KEYS: ReadonlySet<WebhookEventType> = new Set([
	'transcode.started',
	'stream.concurrent_limit',
	'stream.buffering_spike',
	'bandwidth.threshold',
	'library.stale_media_detected'
]);

export const WEBHOOK_EVENT_GROUPS: ReadonlyArray<EventGroup> = [
	{
		id: 'playback',
		label: 'Playback Lifecycle',
		events: [
			{
				key: 'playback.started',
				label: 'Playback Started',
				description: 'A viewer begins a new playback session'
			},
			{
				key: 'playback.stopped',
				label: 'Playback Stopped',
				description: 'Any playback session ends, with final duration and completion %'
			},
			{
				key: 'playback.paused',
				label: 'Playback Paused',
				description: 'A playing stream transitions into paused'
			},
			{
				key: 'playback.resumed',
				label: 'Playback Resumed',
				description: 'A paused stream returns to playing'
			},
			{
				key: 'playback.watched',
				label: 'Playback Watched',
				description: 'A play finishes and reaches the watched threshold for the first time'
			}
		]
	},
	{
		id: 'streams',
		label: 'Streams & Bandwidth',
		events: [
			{
				key: 'transcode.started',
				label: 'Transcode Started',
				description: 'A stream begins or transitions into video transcoding'
			},
			{
				key: 'stream.decision_changed',
				label: 'Stream Decision Changed',
				description: 'A stream switches between Direct Play, Direct Stream, and Transcode'
			},
			{
				key: 'stream.concurrent_limit',
				label: 'Concurrent Stream Limit',
				description: 'A user exceeds the configured simultaneous stream threshold'
			},
			{
				key: 'stream.buffering_spike',
				label: 'Buffering Spike',
				description: 'A session buffers repeatedly inside the sliding window'
			},
			{
				key: 'bandwidth.threshold',
				label: 'Bandwidth Threshold',
				description: 'Aggregate WAN or total server bandwidth exceeds the Mbps threshold'
			}
		]
	},
	{
		id: 'guardrails',
		label: 'Guardrails & Stream Control',
		events: [
			{
				key: 'stream.terminated',
				label: 'Stream Terminated',
				description: 'An admin or automated guardrail terminates a live stream'
			},
			{
				key: 'stream.terminate_failed',
				label: 'Stream Terminate Failed',
				description: 'A manual or guardrail stream termination fails upstream'
			},
			{
				key: 'guardrail.warned',
				label: 'Guardrail Warned',
				description: 'A guardrail in WARN (dry-run) mode triggers on a live stream'
			}
		]
	},
	{
		id: 'library',
		label: 'Library & Imports',
		events: [
			{
				key: 'library.item_added',
				label: 'Library Item Added',
				description: 'New media items detected after a debounced scan (grouped per show/artist)'
			},
			{
				key: 'library.sync_completed',
				label: 'Library Sync Completed',
				description: 'A fast or deep library sync finishes with section & item counts'
			},
			{
				key: 'library.sync_failed',
				label: 'Library Sync Failed',
				description: 'One or more library sections fail to sync'
			},
			{
				key: 'library.stale_media_detected',
				label: 'Stale Media Digest',
				description:
					'Scheduled per-library digest of media unwatched past the day threshold (enable Library Hygiene Alerts in Admin → Tasks)'
			},
			{
				key: 'import.completed',
				label: 'Import Completed',
				description: 'An async Tautulli SQLite import job completes'
			},
			{
				key: 'import.failed',
				label: 'Import Failed',
				description: 'An async Tautulli SQLite import job fails'
			},
			{
				key: 'backup.completed',
				label: 'Backup Completed',
				description: 'A manual or scheduled SQLite backup finishes and passes verification'
			},
			{
				key: 'backup.failed',
				label: 'Backup Failed',
				description: 'A manual or scheduled SQLite backup fails'
			}
		]
	},
	{
		id: 'requests',
		label: 'Media Requests',
		events: [
			{
				key: 'media_request.created',
				label: 'Media Request Created',
				description: 'A new media request arrives from a connected request source (deduplicated across mirrored sources)'
			},
			{
				key: 'media_request.failed',
				label: 'Media Request Failed',
				description: 'A media request fails during processing or download on a connected source'
			},
			{
				key: 'media_request.available',
				label: 'Media Request Available',
				description: 'A requested movie or show becomes available to watch'
			}
		]
	},
	{
		id: 'issues',
		label: 'Media Issues',
		events: [
			{
				key: 'media.issue_reported',
				label: 'Media Issue Reported',
				description: 'A new open media issue is reported on a connected source (deduplicated across mirrored sources)'
			}
		]
	},
	{
		id: 'users-auth',
		label: 'Users & Authentication',
		events: [
			{
				key: 'user.new_device',
				label: 'User New Device',
				description: 'A user streams from a client/device machine ID never seen in history'
			},
			{
				key: 'user.added',
				label: 'User Added',
				description: 'User sync detects a newly added media server user'
			},
			{
				key: 'user.access_revoked',
				label: 'User Access Revoked',
				description: 'User sync deactivates a user who lost server access'
			},
			{
				key: 'auth.unlinked_user_login',
				label: 'Unlinked SSO Login',
				description: 'A non-admin OIDC user signs in without a linked media profile'
			},
			{
				key: 'auth.rate_limited',
				label: 'Auth Rate Limited',
				description: 'Login or setup requests trip Miru’s auth rate limiter'
			}
		]
	},
	{
		id: 'server-health',
		label: 'Server Health & Realtime',
		events: [
			{
				key: 'server.unreachable',
				label: 'Server Unreachable',
				description: 'A configured media server fails consecutive health/reconciliation checks'
			},
			{
				key: 'server.recovered',
				label: 'Server Recovered',
				description: 'Media server reachability returns after an outage'
			},
			{
				key: 'server.realtime_degraded',
				label: 'Realtime Degraded',
				description: 'A media server WebSocket stays in polling fallback past the threshold'
			},
			{
				key: 'server.realtime_restored',
				label: 'Realtime Restored',
				description: 'A media server WebSocket reconnects after realtime degradation'
			}
		]
	}
];

export const ALL_WEBHOOK_EVENTS: ReadonlyArray<EventMeta> = WEBHOOK_EVENT_GROUPS.flatMap(
	(group) => group.events
);

export const EVENT_LABELS: Record<string, string> = Object.fromEntries([
	...ALL_WEBHOOK_EVENTS.map((ev) => [ev.key, ev.label]),
	['webhook.test', 'Test Event']
]);

export const WEBHOOK_PRESETS: ReadonlyArray<WebhookPreset> = [
	{
		id: 'stream-alerts',
		label: 'Stream Alerts',
		description: 'Transcodes, stream caps, buffering spikes, bandwidth & terminations',
		events: [
			'transcode.started',
			'stream.concurrent_limit',
			'stream.buffering_spike',
			'bandwidth.threshold',
			'stream.terminated',
			'guardrail.warned'
		]
	},
	{
		id: 'server-health',
		label: 'Server Health',
		description: 'Outages, recoveries, and realtime WebSocket drops',
		events: [
			'server.unreachable',
			'server.recovered',
			'server.realtime_degraded',
			'server.realtime_restored'
		]
	},
	{
		id: 'library-imports',
		label: 'Library & Imports',
		description: 'Newly added media, sync results, and Tautulli imports',
		events: [
			'library.item_added',
			'library.sync_completed',
			'library.sync_failed',
			'import.completed',
			'import.failed'
		]
	},
	{
		id: 'playback-feed',
		label: 'Playback Feed',
		description: 'Real-time play starts, stops, and watched completions',
		events: ['playback.started', 'playback.stopped', 'playback.watched']
	},
	{
		id: 'users-security',
		label: 'Users & Security',
		description: 'New devices, access changes, unlinked SSO, and rate limits',
		events: [
			'user.new_device',
			'user.added',
			'user.access_revoked',
			'auth.unlinked_user_login',
			'auth.rate_limited'
		]
	}
];

export interface WebhookThresholdValues {
	subscribedEvents: ReadonlyArray<WebhookEventType>;
	transcode4kOnly: boolean;
	transcodeSwOnly: boolean;
	concurrentStreamThreshold: number;
	bufferingSpikeThreshold: number;
	bufferingWindowSeconds: number;
	bandwidthThresholdMbps: number;
	bandwidthWanOnly: boolean;
	staleMediaUnwatchedDays?: number;
}

export function activeThresholdSummaries(values: WebhookThresholdValues): string[] {
	const tags: string[] = [];
	const selected = new Set(values.subscribedEvents);
	if (selected.has('transcode.started')) {
		if (values.transcode4kOnly) tags.push('4K transcodes only');
		if (values.transcodeSwOnly) tags.push('Software transcodes only');
	}
	if (selected.has('stream.concurrent_limit')) {
		tags.push(`Concurrent > ${values.concurrentStreamThreshold}`);
	}
	if (selected.has('stream.buffering_spike')) {
		tags.push(`Buffering ≥ ${values.bufferingSpikeThreshold} / ${values.bufferingWindowSeconds}s`);
	}
	if (selected.has('bandwidth.threshold')) {
		tags.push(`${values.bandwidthWanOnly ? 'WAN' : 'Total'} > ${values.bandwidthThresholdMbps} Mbps`);
	}
	if (selected.has('library.stale_media_detected')) {
		tags.push(`Unwatched ≥ ${values.staleMediaUnwatchedDays ?? 180}d`);
	}
	return tags;
}

export function serverTypeLabel(serverType: string): string {
	return getProviderDisplayName(serverType);
}

const ALLOWED_CONTROL_KEYS = new Set([
	'Backspace',
	'Delete',
	'Tab',
	'Enter',
	'Escape',
	'ArrowLeft',
	'ArrowRight',
	'ArrowUp',
	'ArrowDown',
	'Home',
	'End'
]);

/** Blocks `-`, `+`, `e`, `E`, `.`, and any other non-digit printable keys in integer fields. */
export function preventNonDigitKeydown(e: KeyboardEvent): void {
	if (e.ctrlKey || e.metaKey || e.altKey) return;
	if (ALLOWED_CONTROL_KEYS.has(e.key)) return;
	if (!/^\d$/.test(e.key)) {
		e.preventDefault();
	}
}

/** Rejects clipboard paste containing non-digit characters (e.g. `e67`, `-5`). */
export function preventNonDigitPaste(e: ClipboardEvent): void {
	const text = e.clipboardData?.getData('text');
	if (text !== undefined && text.length > 0 && !/^\d+$/.test(text.trim())) {
		e.preventDefault();
	}
}

/** Strips any non-digit characters as a defensive input guard. */
export function digitsOnly(value: string): string {
	return value.replace(/\D+/g, '');
}

export function parseIntegerInRange(
	raw: string,
	label: string,
	min: number,
	max: number
): { value: number; error: null } | { value: null; error: string } {
	const trimmed = raw.trim();
	if (!/^\d+$/.test(trimmed)) {
		return { value: null, error: `${label} must be a whole number between ${min} and ${max}.` };
	}
	const num = Number.parseInt(trimmed, 10);
	if (!Number.isSafeInteger(num) || num < min || num > max) {
		return { value: null, error: `${label} must be a whole number between ${min} and ${max}.` };
	}
	return { value: num, error: null };
}
