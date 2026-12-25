import type {
	CreateWebhookTargetRequest,
	UpdateWebhookTargetRequest,
	WebhookEventType,
	WebhookServerScope,
	WebhookTargetDto
} from '$api/types';
import type { EventPickerInvalidField } from './WebhookEventPicker.svelte';
import { parseIntegerInRange } from './webhookCatalog';

export type WebhookInvalidField =
	| 'name'
	| 'url'
	| 'servers'
	| 'events'
	| 'cooldown'
	| 'authHeaderName'
	| 'authHeaderValue'
	| Exclude<EventPickerInvalidField, null>
	| null;

export interface WebhookFormSnapshot {
	name: string;
	url: string;
	originalRedactedUrl: string;
	replacingUrl: boolean;
	enabled: boolean;
	events: WebhookEventType[];
	cooldownSeconds: string;
	concurrentThreshold: string;
	bufferingThreshold: string;
	bufferingWindowSeconds: string;
	transcode4kOnly: boolean;
	transcodeSwOnly: boolean;
	bandwidthThresholdMbps: string;
	bandwidthWanOnly: boolean;
	staleMediaUnwatchedDays: string;
	serverScope: WebhookServerScope;
	serverIds: string[];
	signingSecret: string;
	clearSigningSecret: boolean;
	authHeaderName: string;
	authHeaderValue: string;
	clearAuthHeader: boolean;
}

export function createInitialWebhookForm(editingTarget: WebhookTargetDto | null): WebhookFormSnapshot {
	if (editingTarget) {
		return {
			name: editingTarget.name,
			url: editingTarget.url,
			originalRedactedUrl: editingTarget.url,
			replacingUrl: false,
			enabled: editingTarget.enabled,
			events: [...editingTarget.subscribedEvents],
			cooldownSeconds: String(editingTarget.cooldownSeconds),
			concurrentThreshold: String(editingTarget.concurrentStreamThreshold),
			bufferingThreshold: String(editingTarget.bufferingSpikeThreshold),
			bufferingWindowSeconds: String(editingTarget.bufferingWindowSeconds),
			transcode4kOnly: editingTarget.transcode4kOnly,
			transcodeSwOnly: editingTarget.transcodeSwOnly ?? false,
			bandwidthThresholdMbps: String(editingTarget.bandwidthThresholdMbps ?? 50),
			bandwidthWanOnly: editingTarget.bandwidthWanOnly ?? true,
			staleMediaUnwatchedDays: String(editingTarget.staleMediaUnwatchedDays ?? 180),
			serverScope: editingTarget.serverScope ?? 'ALL',
			serverIds: [...(editingTarget.serverIds ?? [])],
			signingSecret: '',
			clearSigningSecret: false,
			authHeaderName: editingTarget.authHeaderName ?? '',
			authHeaderValue: '',
			clearAuthHeader: false
		};
	}
	return {
		name: '',
		url: '',
		originalRedactedUrl: '',
		replacingUrl: false,
		enabled: true,
		events: [],
		cooldownSeconds: '60',
		concurrentThreshold: '3',
		bufferingThreshold: '3',
		bufferingWindowSeconds: '120',
		transcode4kOnly: false,
		transcodeSwOnly: false,
		bandwidthThresholdMbps: '50',
		bandwidthWanOnly: true,
		staleMediaUnwatchedDays: '180',
		serverScope: 'ALL',
		serverIds: [],
		signingSecret: '',
		clearSigningSecret: false,
		authHeaderName: '',
		authHeaderValue: '',
		clearAuthHeader: false
	};
}

export function safeIntOrFallback(raw: string, fallback: number): number {
	const trimmed = raw.trim();
	if (!/^\d+$/.test(trimmed)) return fallback;
	const parsed = Number.parseInt(trimmed, 10);
	return Number.isSafeInteger(parsed) ? parsed : fallback;
}

export function isWebhookEndpointOrAuthDirty(
	editingTarget: WebhookTargetDto | null,
	form: WebhookFormSnapshot,
	hasRedactedUrl: boolean
): boolean {
	if (!editingTarget) return false;
	const origScope = editingTarget.serverScope ?? 'ALL';
	const origIds = editingTarget.serverIds ?? [];
	const scopeChanged =
		form.serverScope !== origScope ||
		form.serverIds.length !== origIds.length ||
		form.serverIds.some((id) => !origIds.includes(id));
	const urlChanged = hasRedactedUrl ? form.replacingUrl : form.url.trim() !== form.originalRedactedUrl;
	return (
		urlChanged ||
		form.signingSecret.length > 0 ||
		form.clearSigningSecret ||
		form.authHeaderName.trim() !== (editingTarget.authHeaderName ?? '') ||
		form.authHeaderValue.length > 0 ||
		form.clearAuthHeader ||
		scopeChanged
	);
}

export function isWebhookTargetDirty(
	editingTarget: WebhookTargetDto | null,
	form: WebhookFormSnapshot,
	endpointOrAuthDirty: boolean
): boolean {
	if (!editingTarget) return false;
	const origEvents = editingTarget.subscribedEvents;
	const eventsChanged =
		form.events.length !== origEvents.length || form.events.some((ev) => !origEvents.includes(ev));
	return (
		endpointOrAuthDirty ||
		eventsChanged ||
		form.name.trim() !== editingTarget.name ||
		form.enabled !== editingTarget.enabled ||
		form.cooldownSeconds.trim() !== String(editingTarget.cooldownSeconds) ||
		form.concurrentThreshold.trim() !== String(editingTarget.concurrentStreamThreshold) ||
		form.bufferingThreshold.trim() !== String(editingTarget.bufferingSpikeThreshold) ||
		form.bufferingWindowSeconds.trim() !== String(editingTarget.bufferingWindowSeconds) ||
		form.transcode4kOnly !== editingTarget.transcode4kOnly ||
		form.transcodeSwOnly !== (editingTarget.transcodeSwOnly ?? false) ||
		form.bandwidthThresholdMbps.trim() !== String(editingTarget.bandwidthThresholdMbps ?? 50) ||
		form.bandwidthWanOnly !== (editingTarget.bandwidthWanOnly ?? true) ||
		form.staleMediaUnwatchedDays.trim() !== String(editingTarget.staleMediaUnwatchedDays ?? 180)
	);
}

export function validateWebhookEndpoint(
	form: Pick<WebhookFormSnapshot, 'name' | 'url' | 'replacingUrl' | 'serverScope' | 'serverIds'>,
	hasRedactedUrl: boolean
): { field: WebhookInvalidField; message: string } | null {
	if (!form.name.trim()) {
		return { field: 'name', message: 'Enter a target name for this webhook.' };
	}
	const keepingRedactedUrl = hasRedactedUrl && !form.replacingUrl;
	if (!keepingRedactedUrl) {
		const trimmedUrl = form.url.trim();
		if (!trimmedUrl) {
			return { field: 'url', message: 'Enter a destination URL.' };
		}
		if (trimmedUrl.includes('?***')) {
			return {
				field: 'url',
				message: "Enter the full destination URL without redacted '?***' placeholders."
			};
		}
		try {
			const parsed = new URL(trimmedUrl);
			if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
				return { field: 'url', message: 'Destination URL must start with http:// or https://.' };
			}
		} catch {
			return { field: 'url', message: 'Enter a valid http:// or https:// destination URL.' };
		}
	}
	if (form.serverScope === 'SELECTED' && form.serverIds.length === 0) {
		return {
			field: 'servers',
			message: 'Select at least one media server or switch scope to All servers.'
		};
	}
	return null;
}

export function validateWebhookEvents(
	form: Pick<
		WebhookFormSnapshot,
		| 'events'
		| 'concurrentThreshold'
		| 'bufferingThreshold'
		| 'bufferingWindowSeconds'
		| 'bandwidthThresholdMbps'
		| 'staleMediaUnwatchedDays'
	>
): { field: WebhookInvalidField; message: string } | null {
	if (form.events.length === 0) {
		return { field: 'events', message: 'Select at least one webhook event to subscribe to.' };
	}
	if (form.events.includes('stream.concurrent_limit')) {
		const parsed = parseIntegerInRange(form.concurrentThreshold, 'Concurrent Limit', 2, 50);
		if (parsed.error) return { field: 'concurrent', message: parsed.error };
	}
	if (form.events.includes('stream.buffering_spike')) {
		const spikes = parseIntegerInRange(form.bufferingThreshold, 'Buffering Spikes', 2, 20);
		if (spikes.error) return { field: 'bufferingSpikes', message: spikes.error };
		const win = parseIntegerInRange(form.bufferingWindowSeconds, 'Buffering Window (sec)', 10, 3600);
		if (win.error) return { field: 'bufferingWindow', message: win.error };
	}
	if (form.events.includes('bandwidth.threshold')) {
		const bw = parseIntegerInRange(form.bandwidthThresholdMbps, 'Bandwidth Limit (Mbps)', 1, 10000);
		if (bw.error) return { field: 'bandwidth', message: bw.error };
	}
	if (form.events.includes('library.stale_media_detected')) {
		const days = parseIntegerInRange(
			form.staleMediaUnwatchedDays,
			'Unwatched Threshold (days)',
			1,
			3650
		);
		if (days.error) return { field: 'staleMediaDays', message: days.error };
	}
	return null;
}

export function validateWebhookDelivery(
	form: Pick<
		WebhookFormSnapshot,
		'cooldownSeconds' | 'clearAuthHeader' | 'authHeaderName' | 'authHeaderValue'
	>,
	editingTarget: WebhookTargetDto | null
):
	| { cooldownSeconds: number; error: null }
	| { cooldownSeconds: null; error: { field: WebhookInvalidField; message: string } } {
	const parsed = parseIntegerInRange(form.cooldownSeconds, 'Cooldown (sec)', 0, 86400);
	if (parsed.error !== null) {
		return { cooldownSeconds: null, error: { field: 'cooldown', message: parsed.error } };
	}
	if (!form.clearAuthHeader) {
		const trimmedName = form.authHeaderName.trim();
		const hasNewVal = form.authHeaderValue.length > 0;
		const hasStoredVal = Boolean(editingTarget?.hasAuthHeader);
		if (trimmedName.length > 0 && !hasNewVal && !hasStoredVal) {
			return {
				cooldownSeconds: null,
				error: {
					field: 'authHeaderValue',
					message: 'Enter a header value for the custom auth header, or clear the header name.'
				}
			};
		}
		if (hasNewVal && trimmedName.length === 0) {
			return {
				cooldownSeconds: null,
				error: {
					field: 'authHeaderName',
					message: 'Enter a header name (e.g. Authorization or X-Api-Key) for the custom auth header.'
				}
			};
		}
	}
	return { cooldownSeconds: parsed.value, error: null };
}

export function buildWebhookTestDraftBody(
	form: WebhookFormSnapshot,
	editingTarget: WebhookTargetDto | null,
	hasRedactedUrl: boolean
) {
	const trimmedUrl = form.url.trim();
	const trimmedHeaderName = form.authHeaderName.trim();
	const urlChanged =
		!editingTarget || (hasRedactedUrl ? form.replacingUrl : trimmedUrl !== form.originalRedactedUrl);
	const headerNameChanged = !editingTarget || trimmedHeaderName !== (editingTarget.authHeaderName ?? '');
	return {
		targetId: editingTarget?.id ?? null,
		name: form.name.trim() || null,
		url: urlChanged ? trimmedUrl : null,
		signingSecret:
			!form.clearSigningSecret && form.signingSecret.length > 0 ? form.signingSecret : null,
		clearSigningSecret: editingTarget ? form.clearSigningSecret : false,
		authHeaderName:
			!form.clearAuthHeader &&
			(headerNameChanged || form.authHeaderValue.length > 0) &&
			trimmedHeaderName
				? trimmedHeaderName
				: null,
		authHeaderValue:
			!form.clearAuthHeader && form.authHeaderValue.length > 0 ? form.authHeaderValue : null,
		clearAuthHeader: editingTarget ? form.clearAuthHeader : false,
		serverScope: form.serverScope,
		serverIds: form.serverScope === 'SELECTED' ? form.serverIds : []
	};
}

export function buildWebhookPatchBody(
	form: WebhookFormSnapshot,
	editingTarget: WebhookTargetDto,
	hasRedactedUrl: boolean,
	cooldownSeconds: number
): UpdateWebhookTargetRequest {
	const trimmedUrl = form.url.trim();
	const trimmedHeaderName = form.authHeaderName.trim();
	const urlChanged = hasRedactedUrl ? form.replacingUrl : trimmedUrl !== form.originalRedactedUrl;
	const headerNameChanged = trimmedHeaderName !== (editingTarget.authHeaderName ?? '');
	return {
		name: form.name.trim(),
		url: urlChanged ? trimmedUrl : null,
		enabled: form.enabled,
		subscribedEvents: form.events,
		cooldownSeconds,
		concurrentStreamThreshold: safeIntOrFallback(
			form.concurrentThreshold,
			editingTarget.concurrentStreamThreshold
		),
		bufferingSpikeThreshold: safeIntOrFallback(
			form.bufferingThreshold,
			editingTarget.bufferingSpikeThreshold
		),
		bufferingWindowSeconds: safeIntOrFallback(
			form.bufferingWindowSeconds,
			editingTarget.bufferingWindowSeconds
		),
		transcode4kOnly: form.transcode4kOnly,
		transcodeSwOnly: form.transcodeSwOnly,
		bandwidthThresholdMbps: safeIntOrFallback(
			form.bandwidthThresholdMbps,
			editingTarget.bandwidthThresholdMbps ?? 50
		),
		bandwidthWanOnly: form.bandwidthWanOnly,
		staleMediaUnwatchedDays: safeIntOrFallback(
			form.staleMediaUnwatchedDays,
			editingTarget.staleMediaUnwatchedDays ?? 180
		),
		serverScope: form.serverScope,
		serverIds: form.serverScope === 'SELECTED' ? form.serverIds : [],
		signingSecret:
			!form.clearSigningSecret && form.signingSecret.length > 0 ? form.signingSecret : null,
		clearSigningSecret: form.clearSigningSecret,
		authHeaderName:
			!form.clearAuthHeader &&
			(headerNameChanged || form.authHeaderValue.length > 0) &&
			trimmedHeaderName
				? trimmedHeaderName
				: null,
		authHeaderValue:
			!form.clearAuthHeader && form.authHeaderValue.length > 0 ? form.authHeaderValue : null,
		clearAuthHeader: form.clearAuthHeader
	};
}

export function buildWebhookCreateBody(
	form: WebhookFormSnapshot,
	cooldownSeconds: number
): CreateWebhookTargetRequest {
	const trimmedHeaderName = form.authHeaderName.trim();
	return {
		name: form.name.trim(),
		url: form.url.trim(),
		enabled: form.enabled,
		subscribedEvents: form.events,
		cooldownSeconds,
		concurrentStreamThreshold: safeIntOrFallback(form.concurrentThreshold, 3),
		bufferingSpikeThreshold: safeIntOrFallback(form.bufferingThreshold, 3),
		bufferingWindowSeconds: safeIntOrFallback(form.bufferingWindowSeconds, 120),
		transcode4kOnly: form.transcode4kOnly,
		transcodeSwOnly: form.transcodeSwOnly,
		bandwidthThresholdMbps: safeIntOrFallback(form.bandwidthThresholdMbps, 50),
		bandwidthWanOnly: form.bandwidthWanOnly,
		staleMediaUnwatchedDays: safeIntOrFallback(form.staleMediaUnwatchedDays, 180),
		serverScope: form.serverScope,
		serverIds: form.serverScope === 'SELECTED' ? form.serverIds : [],
		signingSecret: form.signingSecret.length > 0 ? form.signingSecret : null,
		authHeaderName: trimmedHeaderName.length > 0 ? trimmedHeaderName : null,
		authHeaderValue: form.authHeaderValue.length > 0 ? form.authHeaderValue : null
	};
}
