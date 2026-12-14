<script lang="ts">
	import { tick } from 'svelte';
	import { Dialog } from 'bits-ui';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import KeyRound from '@lucide/svelte/icons/key-round';
	import Lock from '@lucide/svelte/icons/lock';
	import Send from '@lucide/svelte/icons/send';
	import Server from '@lucide/svelte/icons/server';
	import X from '@lucide/svelte/icons/x';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		WebhookDeliveryDto,
		WebhookEventType,
		WebhookServerScope,
		WebhookTargetDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { smoothResize } from '$lib/actions/smoothResize';
	import { modalBanner, stepSlide } from '$lib/motion';
	import { formatDisambiguatedServerName, getServerDisambiguator } from '$lib/serverLabels';
	import { cn, shouldAutoFocusInput } from '$lib/utils';
	import WebhookEventPicker, { type EventPickerInvalidField } from './WebhookEventPicker.svelte';
	import {
		SERVER_SCOPE_OPTIONS,
		activeThresholdSummaries,
		digitsOnly,
		parseIntegerInRange,
		preventNonDigitKeydown,
		preventNonDigitPaste,
		serverTypeLabel,
		type ScopeableServer
	} from './webhookCatalog';

	type AvailableServer = ScopeableServer & { id: string };
	type CreateStep = 1 | 2 | 3;
	type EditTab = 'events' | 'destination' | 'delivery';
	type InvalidField =
		| 'name'
		| 'url'
		| 'servers'
		| 'events'
		| 'cooldown'
		| 'authHeaderName'
		| 'authHeaderValue'
		| Exclude<EventPickerInvalidField, null>
		| null;

	type Props = {
		open: boolean;
		editingTarget: WebhookTargetDto | null;
		availableServers: ReadonlyArray<AvailableServer>;
		encryptionKeyConfigured: boolean;
		onOpenChange: (open: boolean) => void;
		onSaved: (saved: WebhookTargetDto, mode: 'create' | 'edit') => void;
		onTestDelivered?: (targetId: string, delivery: WebhookDeliveryDto) => void;
	};

	let {
		open = $bindable(false),
		editingTarget,
		availableServers,
		encryptionKeyConfigured,
		onOpenChange,
		onSaved,
		onTestDelivered
	}: Props = $props();

	const CREATE_STEPS: ReadonlyArray<{ step: CreateStep; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Destination', shortLabel: 'Destination' },
		{ step: 2, label: 'Events', shortLabel: 'Events' },
		{ step: 3, label: 'Delivery & Auth', shortLabel: 'Delivery' }
	];

	const REVIEW_EVENTS_CAP = 8;

	// Form state
	let formName = $state('');
	let formUrl = $state('');
	let formOriginalRedactedUrl = $state('');
	let replacingUrl = $state(false);
	let formEnabled = $state(true);
	let formEvents = $state<WebhookEventType[]>([]);
	let formCooldownSeconds = $state('60');
	let formConcurrentThreshold = $state('3');
	let formBufferingThreshold = $state('3');
	let formBufferingWindowSeconds = $state('120');
	let formTranscode4kOnly = $state(false);
	let formTranscodeSwOnly = $state(false);
	let formBandwidthThresholdMbps = $state('50');
	let formBandwidthWanOnly = $state(true);
	let formStaleMediaUnwatchedDays = $state('180');
	let formServerScope = $state<WebhookServerScope>('ALL');
	let formServerIds = $state<string[]>([]);
	let formSigningSecret = $state('');
	let formClearSigningSecret = $state(false);
	let formAuthHeaderName = $state('');
	let formAuthHeaderValue = $state('');
	let formClearAuthHeader = $state(false);

	// Mode & UX state
	let createStep = $state<CreateStep>(1);
	let stepDirection = $state<1 | -1>(1);
	let editTab = $state<EditTab>('events');
	let authExpanded = $state(false);
	let showAllReviewEvents = $state(false);
	let confirmDiscardOpen = $state(false);
	let formSubmitting = $state(false);
	let formError = $state<string | null>(null);
	let invalidField = $state<InvalidField>(null);
	let testSending = $state(false);
	let testOutcome = $state<WebhookDeliveryDto | null>(null);
	let testWasDraft = $state(false);

	// DOM & component refs
	let bodyScrollEl: HTMLDivElement | undefined = $state();
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let nameInputEl: HTMLInputElement | undefined = $state();
	let urlInputEl: HTMLInputElement | undefined = $state();
	let serverGridEl: HTMLDivElement | undefined = $state();
	let cooldownInputEl: HTMLInputElement | undefined = $state();
	let authHeaderNameInputEl: HTMLInputElement | undefined = $state();
	let authHeaderValueInputEl: HTMLInputElement | undefined = $state();
	let eventPickerRef:
		| { revealInvalidField: (field: NonNullable<EventPickerInvalidField>) => Promise<void> }
		| undefined = $state();

	let wasOpen = false;

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			formError = null;
			invalidField = null;
			testOutcome = null;
			testWasDraft = false;
			testSending = false;
			formSubmitting = false;
			confirmDiscardOpen = false;
			showAllReviewEvents = false;
			replacingUrl = false;

			if (editingTarget) {
				formName = editingTarget.name;
				formUrl = editingTarget.url;
				formOriginalRedactedUrl = editingTarget.url;
				formEnabled = editingTarget.enabled;
				formEvents = [...editingTarget.subscribedEvents];
				formCooldownSeconds = String(editingTarget.cooldownSeconds);
				formConcurrentThreshold = String(editingTarget.concurrentStreamThreshold);
				formBufferingThreshold = String(editingTarget.bufferingSpikeThreshold);
				formBufferingWindowSeconds = String(editingTarget.bufferingWindowSeconds);
				formTranscode4kOnly = editingTarget.transcode4kOnly;
				formTranscodeSwOnly = editingTarget.transcodeSwOnly ?? false;
				formBandwidthThresholdMbps = String(editingTarget.bandwidthThresholdMbps ?? 50);
				formBandwidthWanOnly = editingTarget.bandwidthWanOnly ?? true;
				formStaleMediaUnwatchedDays = String(editingTarget.staleMediaUnwatchedDays ?? 180);
				formServerScope = editingTarget.serverScope ?? 'ALL';
				formServerIds = [...(editingTarget.serverIds ?? [])];
				formSigningSecret = '';
				formClearSigningSecret = false;
				formAuthHeaderName = editingTarget.authHeaderName ?? '';
				formAuthHeaderValue = '';
				formClearAuthHeader = false;
				editTab = 'events';
				authExpanded = Boolean(editingTarget.hasSigningSecret || editingTarget.hasAuthHeader);
			} else {
				formName = '';
				formUrl = '';
				formOriginalRedactedUrl = '';
				formEnabled = true;
				formEvents = [];
				formCooldownSeconds = '60';
				formConcurrentThreshold = '3';
				formBufferingThreshold = '3';
				formBufferingWindowSeconds = '120';
				formTranscode4kOnly = false;
				formTranscodeSwOnly = false;
				formBandwidthThresholdMbps = '50';
				formBandwidthWanOnly = true;
				formStaleMediaUnwatchedDays = '180';
				formServerScope = 'ALL';
				formServerIds = [];
				formSigningSecret = '';
				formClearSigningSecret = false;
				formAuthHeaderName = '';
				formAuthHeaderValue = '';
				formClearAuthHeader = false;
				createStep = 1;
				stepDirection = 1;
				authExpanded = false;
			}
		} else if (!open && wasOpen) {
			wasOpen = false;
		}
	});

	const isEdit = $derived(editingTarget !== null);
	const hasRedactedUrl = $derived(Boolean(editingTarget && formOriginalRedactedUrl.includes('?***')));

	const editTabOptions = $derived<ReadonlyArray<SegmentOption<EditTab>>>([
		{ value: 'events', label: `Events (${formEvents.length})` },
		{ value: 'destination', label: 'Destination' },
		{ value: 'delivery', label: 'Delivery & Auth' }
	]);

	function safeIntOrFallback(raw: string, fallback: number): number {
		const trimmed = raw.trim();
		if (!/^\d+$/.test(trimmed)) return fallback;
		const parsed = Number.parseInt(trimmed, 10);
		return Number.isSafeInteger(parsed) ? parsed : fallback;
	}

	const thresholdTags = $derived(
		activeThresholdSummaries({
			subscribedEvents: formEvents,
			transcode4kOnly: formTranscode4kOnly,
			transcodeSwOnly: formTranscodeSwOnly,
			concurrentStreamThreshold: safeIntOrFallback(
				formConcurrentThreshold,
				editingTarget?.concurrentStreamThreshold ?? 3
			),
			bufferingSpikeThreshold: safeIntOrFallback(
				formBufferingThreshold,
				editingTarget?.bufferingSpikeThreshold ?? 3
			),
			bufferingWindowSeconds: safeIntOrFallback(
				formBufferingWindowSeconds,
				editingTarget?.bufferingWindowSeconds ?? 120
			),
			bandwidthThresholdMbps: safeIntOrFallback(
				formBandwidthThresholdMbps,
				editingTarget?.bandwidthThresholdMbps ?? 50
			),
			bandwidthWanOnly: formBandwidthWanOnly,
			staleMediaUnwatchedDays: safeIntOrFallback(
				formStaleMediaUnwatchedDays,
				editingTarget?.staleMediaUnwatchedDays ?? 180
			)
		})
	);

	const editEndpointOrAuthDirty = $derived.by(() => {
		if (!editingTarget) return false;
		const origScope = editingTarget.serverScope ?? 'ALL';
		const origIds = editingTarget.serverIds ?? [];
		const scopeChanged =
			formServerScope !== origScope ||
			formServerIds.length !== origIds.length ||
			formServerIds.some((id) => !origIds.includes(id));
		const urlChanged = hasRedactedUrl ? replacingUrl : formUrl.trim() !== formOriginalRedactedUrl;
		return (
			urlChanged ||
			formSigningSecret.length > 0 ||
			formClearSigningSecret ||
			formAuthHeaderName.trim() !== (editingTarget.authHeaderName ?? '') ||
			formAuthHeaderValue.length > 0 ||
			formClearAuthHeader ||
			scopeChanged
		);
	});

	const isEditDirty = $derived.by(() => {
		if (!editingTarget) return false;
		const origEvents = editingTarget.subscribedEvents;
		const eventsChanged =
			formEvents.length !== origEvents.length ||
			formEvents.some((ev) => !origEvents.includes(ev));
		return (
			editEndpointOrAuthDirty ||
			eventsChanged ||
			formName.trim() !== editingTarget.name ||
			formEnabled !== editingTarget.enabled ||
			formCooldownSeconds.trim() !== String(editingTarget.cooldownSeconds) ||
			formConcurrentThreshold.trim() !== String(editingTarget.concurrentStreamThreshold) ||
			formBufferingThreshold.trim() !== String(editingTarget.bufferingSpikeThreshold) ||
			formBufferingWindowSeconds.trim() !== String(editingTarget.bufferingWindowSeconds) ||
			formTranscode4kOnly !== editingTarget.transcode4kOnly ||
			formTranscodeSwOnly !== (editingTarget.transcodeSwOnly ?? false) ||
			formBandwidthThresholdMbps.trim() !== String(editingTarget.bandwidthThresholdMbps ?? 50) ||
			formBandwidthWanOnly !== (editingTarget.bandwidthWanOnly ?? true) ||
			formStaleMediaUnwatchedDays.trim() !== String(editingTarget.staleMediaUnwatchedDays ?? 180)
		);
	});

	const pickerInvalidField = $derived<EventPickerInvalidField>(
		invalidField === 'concurrent' ||
			invalidField === 'bufferingSpikes' ||
			invalidField === 'bufferingWindow' ||
			invalidField === 'bandwidth' ||
			invalidField === 'staleMediaDays'
			? invalidField
			: null
	);

	const step2ScopeSummary = $derived(
		formServerScope === 'SELECTED'
			? formServerIds.map(serverLabel).join(', ')
			: 'All servers'
	);

	const visibleReviewEvents = $derived(
		showAllReviewEvents ? formEvents : formEvents.slice(0, REVIEW_EVENTS_CAP)
	);
	const hiddenReviewEventCount = $derived(Math.max(0, formEvents.length - visibleReviewEvents.length));

	function clearError() {
		formError = null;
		invalidField = null;
	}

	function requestClose() {
		if (formSubmitting) return;
		if (isEdit && isEditDirty && !confirmDiscardOpen) {
			confirmDiscardOpen = true;
			return;
		}
		confirmDiscardOpen = false;
		onOpenChange(false);
	}

	function handleDialogOpenChange(next: boolean) {
		if (next) {
			onOpenChange(true);
		} else {
			requestClose();
		}
	}

	function startReplaceUrl() {
		replacingUrl = true;
		formUrl = '';
		clearError();
		void tick().then(() => urlInputEl?.focus());
	}

	function cancelReplaceUrl() {
		replacingUrl = false;
		formUrl = formOriginalRedactedUrl;
		clearError();
	}

	function toggleServer(serverId: string) {
		if (formServerIds.includes(serverId)) {
			formServerIds = formServerIds.filter((id) => id !== serverId);
		} else {
			formServerIds = [...formServerIds, serverId];
			if (invalidField === 'servers') {
				invalidField = null;
				formError = null;
			}
		}
	}

	function handleServerScopeChange(nextScope: WebhookServerScope) {
		formServerScope = nextScope;
		if (nextScope === 'ALL') {
			formServerIds = [];
		} else if (formServerIds.length === 0 && availableServers.length === 1) {
			formServerIds = [availableServers[0].id];
		}
	}

	function validateEndpointStep(): { field: InvalidField; message: string } | null {
		if (!formName.trim()) {
			return { field: 'name', message: 'Enter a target name for this webhook.' };
		}
		const keepingRedactedUrl = hasRedactedUrl && !replacingUrl;
		if (!keepingRedactedUrl) {
			const trimmedUrl = formUrl.trim();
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
		if (formServerScope === 'SELECTED' && formServerIds.length === 0) {
			return {
				field: 'servers',
				message: 'Select at least one media server or switch scope to All servers.'
			};
		}
		return null;
	}

	function validateEventsStep(): { field: InvalidField; message: string } | null {
		if (formEvents.length === 0) {
			return { field: 'events', message: 'Select at least one webhook event to subscribe to.' };
		}
		if (formEvents.includes('stream.concurrent_limit')) {
			const parsed = parseIntegerInRange(formConcurrentThreshold, 'Concurrent Limit', 2, 50);
			if (parsed.error) return { field: 'concurrent', message: parsed.error };
		}
		if (formEvents.includes('stream.buffering_spike')) {
			const spikes = parseIntegerInRange(formBufferingThreshold, 'Buffering Spikes', 2, 20);
			if (spikes.error) return { field: 'bufferingSpikes', message: spikes.error };
			const win = parseIntegerInRange(formBufferingWindowSeconds, 'Buffering Window (sec)', 10, 3600);
			if (win.error) return { field: 'bufferingWindow', message: win.error };
		}
		if (formEvents.includes('bandwidth.threshold')) {
			const bw = parseIntegerInRange(formBandwidthThresholdMbps, 'Bandwidth Limit (Mbps)', 1, 10000);
			if (bw.error) return { field: 'bandwidth', message: bw.error };
		}
		if (formEvents.includes('library.stale_media_detected')) {
			const days = parseIntegerInRange(
				formStaleMediaUnwatchedDays,
				'Unwatched Threshold (days)',
				1,
				3650
			);
			if (days.error) return { field: 'staleMediaDays', message: days.error };
		}
		return null;
	}

	function validateDeliveryStep():
		| { cooldownSeconds: number; error: null }
		| { cooldownSeconds: null; error: { field: InvalidField; message: string } } {
		const parsed = parseIntegerInRange(formCooldownSeconds, 'Cooldown (sec)', 0, 86400);
		if (parsed.error !== null) {
			return { cooldownSeconds: null, error: { field: 'cooldown', message: parsed.error } };
		}
		if (!formClearAuthHeader) {
			const trimmedName = formAuthHeaderName.trim();
			const hasNewVal = formAuthHeaderValue.length > 0;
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

	async function focusInvalidField(field: InvalidField) {
		if (!field) return;
		if (field === 'name' || field === 'url' || field === 'servers') {
			if (isEdit) editTab = 'destination';
			else if (createStep !== 1) {
				stepDirection = -1;
				createStep = 1;
			}
			await tick();
			if (field === 'name') nameInputEl?.focus();
			else if (field === 'url') urlInputEl?.focus();
			else if (field === 'servers') {
				serverGridEl?.querySelector<HTMLButtonElement>('button[aria-pressed]')?.focus();
			}
			return;
		}
		if (
			field === 'events' ||
			field === 'concurrent' ||
			field === 'bufferingSpikes' ||
			field === 'bufferingWindow' ||
			field === 'bandwidth' ||
			field === 'staleMediaDays'
		) {
			if (isEdit) editTab = 'events';
			else if (createStep !== 2) {
				stepDirection = createStep > 2 ? -1 : 1;
				createStep = 2;
			}
			await tick();
			if (field !== 'events') {
				await eventPickerRef?.revealInvalidField(field);
			}
			return;
		}
		if (field === 'cooldown' || field === 'authHeaderName' || field === 'authHeaderValue') {
			if (isEdit) editTab = 'delivery';
			else if (createStep !== 3) {
				stepDirection = 1;
				createStep = 3;
			}
			if (field === 'authHeaderName' || field === 'authHeaderValue') {
				authExpanded = true;
			}
			await tick();
			if (field === 'cooldown') cooldownInputEl?.focus();
			else if (field === 'authHeaderName') authHeaderNameInputEl?.focus();
			else if (field === 'authHeaderValue') authHeaderValueInputEl?.focus();
		}
	}

	async function goToStep(target: CreateStep) {
		if (target === createStep) return;
		clearError();
		if (target > createStep) {
			if (createStep === 1) {
				const err = validateEndpointStep();
				if (err) {
					formError = err.message;
					invalidField = err.field;
					await focusInvalidField(err.field);
					return;
				}
			}
			if (target === 3) {
				const err1 = validateEndpointStep();
				if (err1) {
					formError = err1.message;
					invalidField = err1.field;
					await focusInvalidField(err1.field);
					return;
				}
				const err2 = validateEventsStep();
				if (err2) {
					formError = err2.message;
					invalidField = err2.field;
					await focusInvalidField(err2.field);
					return;
				}
			}
			stepDirection = 1;
		} else {
			stepDirection = -1;
		}
		createStep = target;
		await tick();
		if (shouldAutoFocusInput()) {
			if (target === 1) nameInputEl?.focus();
			else if (target === 3) cooldownInputEl?.focus();
		}
	}

	function goNext() {
		if (createStep === 1) void goToStep(2);
		else if (createStep === 2) void goToStep(3);
	}

	function goBack() {
		if (createStep === 3) void goToStep(2);
		else if (createStep === 2) void goToStep(1);
	}

	function serverLabel(serverId: string): string {
		const matched = availableServers.find((srv) => srv.id === serverId);
		return matched ? formatDisambiguatedServerName(matched, availableServers) : serverId;
	}

	async function handleSendTest() {
		if (testSending) return;
		clearError();

		if (editingTarget && !editEndpointOrAuthDirty) {
			testSending = true;
			try {
				const delivery = unwrap(
					await api.POST('/api/v1/admin/webhooks/{id}/test', {
						params: { path: { id: editingTarget.id } }
					})
				);
				testWasDraft = false;
				testOutcome = delivery;
				onTestDelivered?.(editingTarget.id, delivery);
			} catch (err) {
				formError = err instanceof MiruApiError ? err.detail : 'Failed to dispatch test webhook';
			} finally {
				testSending = false;
			}
			return;
		}

		const endpointErr = validateEndpointStep();
		if (endpointErr) {
			formError = endpointErr.message;
			invalidField = endpointErr.field;
			await focusInvalidField(endpointErr.field);
			return;
		}

		const deliveryCheck = validateDeliveryStep();
		if (
			deliveryCheck.error !== null &&
			(deliveryCheck.error.field === 'authHeaderName' ||
				deliveryCheck.error.field === 'authHeaderValue')
		) {
			formError = deliveryCheck.error.message;
			invalidField = deliveryCheck.error.field;
			await focusInvalidField(deliveryCheck.error.field);
			return;
		}

		testSending = true;
		try {
			const trimmedUrl = formUrl.trim();
			const trimmedHeaderName = formAuthHeaderName.trim();
			const urlChanged = !editingTarget || (hasRedactedUrl ? replacingUrl : trimmedUrl !== formOriginalRedactedUrl);
			const headerNameChanged = !editingTarget || trimmedHeaderName !== (editingTarget.authHeaderName ?? '');
			const delivery = unwrap(
				await api.POST('/api/v1/admin/webhooks/test', {
					body: {
						targetId: editingTarget?.id ?? null,
						name: formName.trim() || null,
						url: urlChanged ? trimmedUrl : null,
						signingSecret:
							!formClearSigningSecret && formSigningSecret.length > 0 ? formSigningSecret : null,
						clearSigningSecret: editingTarget ? formClearSigningSecret : false,
						authHeaderName:
							!formClearAuthHeader &&
							(headerNameChanged || formAuthHeaderValue.length > 0) &&
							trimmedHeaderName
								? trimmedHeaderName
								: null,
						authHeaderValue:
							!formClearAuthHeader && formAuthHeaderValue.length > 0 ? formAuthHeaderValue : null,
						clearAuthHeader: editingTarget ? formClearAuthHeader : false,
						serverScope: formServerScope,
						serverIds: formServerScope === 'SELECTED' ? formServerIds : []
					}
				})
			);
			testWasDraft = true;
			testOutcome = delivery;
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to dispatch test webhook';
		} finally {
			testSending = false;
		}
	}

	async function handleFormSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (formSubmitting) return;

		if (!editingTarget && createStep < 3) {
			goNext();
			return;
		}

		clearError();

		const endpointErr = validateEndpointStep();
		if (endpointErr) {
			formError = endpointErr.message;
			invalidField = endpointErr.field;
			await focusInvalidField(endpointErr.field);
			return;
		}

		const eventsErr = validateEventsStep();
		if (eventsErr) {
			formError = eventsErr.message;
			invalidField = eventsErr.field;
			await focusInvalidField(eventsErr.field);
			return;
		}

		const deliveryCheck = validateDeliveryStep();
		if (deliveryCheck.error !== null) {
			formError = deliveryCheck.error.message;
			invalidField = deliveryCheck.error.field;
			await focusInvalidField(deliveryCheck.error.field);
			return;
		}

		const cooldownSeconds = deliveryCheck.cooldownSeconds;
		const concurrentStreamThreshold = safeIntOrFallback(
			formConcurrentThreshold,
			editingTarget?.concurrentStreamThreshold ?? 3
		);
		const bufferingSpikeThreshold = safeIntOrFallback(
			formBufferingThreshold,
			editingTarget?.bufferingSpikeThreshold ?? 3
		);
		const bufferingWindowSeconds = safeIntOrFallback(
			formBufferingWindowSeconds,
			editingTarget?.bufferingWindowSeconds ?? 120
		);
		const bandwidthThresholdMbps = safeIntOrFallback(
			formBandwidthThresholdMbps,
			editingTarget?.bandwidthThresholdMbps ?? 50
		);
		const staleMediaUnwatchedDays = safeIntOrFallback(
			formStaleMediaUnwatchedDays,
			editingTarget?.staleMediaUnwatchedDays ?? 180
		);

		formSubmitting = true;
		try {
			const trimmedName = formName.trim();
			const trimmedUrl = formUrl.trim();
			const trimmedHeaderName = formAuthHeaderName.trim();

			if (editingTarget) {
				const urlChanged = hasRedactedUrl ? replacingUrl : trimmedUrl !== formOriginalRedactedUrl;
				const headerNameChanged = trimmedHeaderName !== (editingTarget.authHeaderName ?? '');
				const saved = unwrap(
					await api.PATCH('/api/v1/admin/webhooks/{id}', {
						params: { path: { id: editingTarget.id } },
						body: {
							name: trimmedName,
							url: urlChanged ? trimmedUrl : null,
							enabled: formEnabled,
							subscribedEvents: formEvents,
							cooldownSeconds,
							concurrentStreamThreshold,
							bufferingSpikeThreshold,
							bufferingWindowSeconds,
							transcode4kOnly: formTranscode4kOnly,
							transcodeSwOnly: formTranscodeSwOnly,
							bandwidthThresholdMbps,
							bandwidthWanOnly: formBandwidthWanOnly,
							staleMediaUnwatchedDays,
							serverScope: formServerScope,
							serverIds: formServerScope === 'SELECTED' ? formServerIds : [],
							signingSecret:
								!formClearSigningSecret && formSigningSecret.length > 0 ? formSigningSecret : null,
							clearSigningSecret: formClearSigningSecret,
							authHeaderName:
								!formClearAuthHeader &&
								(headerNameChanged || formAuthHeaderValue.length > 0) &&
								trimmedHeaderName
									? trimmedHeaderName
									: null,
							authHeaderValue:
								!formClearAuthHeader && formAuthHeaderValue.length > 0 ? formAuthHeaderValue : null,
							clearAuthHeader: formClearAuthHeader
						}
					})
				);
				onSaved(saved, 'edit');
			} else {
				const created = unwrap(
					await api.POST('/api/v1/admin/webhooks', {
						body: {
							name: trimmedName,
							url: trimmedUrl,
							enabled: formEnabled,
							subscribedEvents: formEvents,
							cooldownSeconds,
							concurrentStreamThreshold,
							bufferingSpikeThreshold,
							bufferingWindowSeconds,
							transcode4kOnly: formTranscode4kOnly,
							transcodeSwOnly: formTranscodeSwOnly,
							bandwidthThresholdMbps,
							bandwidthWanOnly: formBandwidthWanOnly,
							staleMediaUnwatchedDays,
							serverScope: formServerScope,
							serverIds: formServerScope === 'SELECTED' ? formServerIds : [],
							signingSecret: formSigningSecret.length > 0 ? formSigningSecret : null,
							authHeaderName: trimmedHeaderName.length > 0 ? trimmedHeaderName : null,
							authHeaderValue: formAuthHeaderValue.length > 0 ? formAuthHeaderValue : null
						}
					})
				);
				onSaved(created, 'create');
			}
			confirmDiscardOpen = false;
			onOpenChange(false);
		} catch (err) {
			formError = err instanceof MiruApiError ? err.detail : 'Failed to save webhook target';
		} finally {
			formSubmitting = false;
		}
	}

	function handleFormKeydown(e: KeyboardEvent) {
		if ((e.metaKey || e.ctrlKey) && e.key === 'Enter') {
			e.preventDefault();
			const form = e.currentTarget as HTMLFormElement;
			form.requestSubmit();
		}
	}
</script>

{#snippet destinationFields()}
	<div class="mx-auto flex w-full max-w-2xl flex-col gap-4">
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Target Name</span>
			<input
				bind:this={nameInputEl}
				type="text"
				required
				maxlength={100}
				placeholder="e.g. Discord Alerts or Home Assistant"
				aria-invalid={invalidField === 'name' ? 'true' : undefined}
				aria-describedby={invalidField === 'name' ? 'webhook-form-error' : undefined}
				bind:value={formName}
				class={cn(
					'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
					invalidField === 'name' ? 'border-danger' : 'border-input-border'
				)}
			/>
		</label>

		{#if hasRedactedUrl && !replacingUrl}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Destination URL</span>
				<div class="flex flex-wrap items-center gap-2 rounded-lg border border-border bg-elevated px-3 py-2">
					<span
						class="min-w-0 flex-1 truncate font-mono text-xs text-fg-secondary"
						title={formOriginalRedactedUrl}
					>
						{formOriginalRedactedUrl}
					</span>
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={startReplaceUrl}
						class="shrink-0"
					>
						Replace URL
					</Button>
				</div>
				<span class="text-xs text-fg-muted">
					Query parameters are hidden to protect secrets. Click Replace URL to enter a new destination.
				</span>
			</div>
		{:else}
			<div class="flex flex-col gap-1">
				<div class="flex items-center justify-between gap-2">
					<label for="webhook-destination-url" class="font-heading text-xs font-semibold text-fg-primary">
						Destination URL
					</label>
					{#if hasRedactedUrl && replacingUrl}
						<button
							type="button"
							onclick={cancelReplaceUrl}
							class="inline-flex min-h-8 cursor-pointer items-center rounded-md px-2 font-heading text-xs font-semibold text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							Keep existing URL
						</button>
					{/if}
				</div>
				<input
					id="webhook-destination-url"
					bind:this={urlInputEl}
					type="url"
					required
					maxlength={2048}
					placeholder="https://hooks.example.com/miru"
					aria-invalid={invalidField === 'url' ? 'true' : undefined}
					aria-describedby={invalidField === 'url' ? 'webhook-form-error' : undefined}
					bind:value={formUrl}
					class={cn(
						'rounded-lg border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
						invalidField === 'url' ? 'border-danger' : 'border-input-border'
					)}
				/>
			</div>
		{/if}

		<!-- Enabled switch (Miru design-system toggle) -->
		<div class="flex min-h-11 items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-2.5">
			<div class="min-w-0">
				<span id="webhook-enabled-label" class="font-heading text-xs font-semibold text-fg-primary">
					Enabled
				</span>
				<p class="mt-0.5 text-xs text-fg-muted">
					Deliver matching events to this endpoint
				</p>
			</div>
			<button
				type="button"
				role="switch"
				aria-checked={formEnabled}
				aria-labelledby="webhook-enabled-label"
				onclick={() => (formEnabled = !formEnabled)}
				class={cn(
					'relative inline-flex h-6 w-11 shrink-0 cursor-pointer items-center rounded-full border transition-colors motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
					formEnabled
						? 'border-switch-on bg-switch-on'
						: 'border-border-strong bg-subtle'
				)}
			>
				<span
					class={cn(
						'inline-block h-4 w-4 rounded-full shadow transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						formEnabled ? 'translate-x-5.5 bg-switch-knob-on' : 'translate-x-1 bg-white'
					)}
				></span>
			</button>
		</div>

		<!-- Server Scope -->
		<div class="rounded-xl bg-elevated px-3.5 py-3">
			<div class="flex flex-wrap items-center justify-between gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">Media Servers</span>
				<SegmentedControl
					options={SERVER_SCOPE_OPTIONS}
					value={formServerScope}
					onchange={handleServerScopeChange}
					label="Webhook server scope"
				/>
			</div>
			<div use:smoothResize={{ duration: 200 }}>
				{#if formServerScope === 'ALL'}
					<div class="pt-2">
						<p class="text-xs text-fg-muted">
							Receives events from every media server, including servers connected later.
						</p>
					</div>
				{:else if availableServers.length === 0}
					<div class="pt-2">
						<p class="text-xs text-warning">
							No saved media servers are available yet. Connect a server first or choose All servers.
						</p>
					</div>
				{:else}
					<div class="pt-2.5">
						<div
							bind:this={serverGridEl}
							role="group"
							aria-label="Media servers"
							class="grid grid-cols-1 gap-2 sm:grid-cols-2"
						>
							{#each availableServers as srv (srv.id)}
								{@const selected = formServerIds.includes(srv.id)}
								{@const disambiguator = getServerDisambiguator(srv, availableServers)}
								<button
									type="button"
									aria-pressed={selected}
									onclick={() => toggleServer(srv.id)}
									class={cn(
										'group flex min-h-12 w-full cursor-pointer items-center justify-between gap-2.5 rounded-lg border px-3 py-2 text-left transition-[background-color,border-color,box-shadow,color,transform] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.99] motion-reduce:transition-none motion-reduce:active:scale-100 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring',
										selected
											? 'border-cyan bg-surface text-fg-primary shadow-xs ring-1 ring-cyan/25 dark:bg-cyan-soft dark:ring-cyan/40'
											: cn(
													'bg-transparent text-fg-secondary hover:border-border-strong hover:bg-surface/80 hover:text-fg-primary dark:bg-surface/75 dark:hover:bg-surface',
													invalidField === 'servers' ? 'border-danger/70' : 'border-border-strong/75 dark:border-border/90'
												)
									)}
								>
									<div class="flex min-w-0 items-center gap-2.5">
										<span
											class={cn(
												'inline-flex h-7 w-7 shrink-0 items-center justify-center rounded-md transition-colors',
												selected
													? 'bg-cyan-soft text-cyan-hi dark:bg-cyan/25'
													: 'bg-canvas/75 text-fg-secondary group-hover:text-fg-primary dark:bg-canvas/60 dark:text-fg-muted dark:group-hover:text-fg-secondary'
											)}
										>
											<Server aria-hidden="true" class="h-3.5 w-3.5" />
										</span>
										<div class="min-w-0 flex-1">
											<span
												class={cn(
													'block truncate font-heading text-xs font-semibold transition-colors',
													selected
														? 'text-fg-primary'
														: 'text-fg-primary/85 group-hover:text-fg-primary dark:text-fg-secondary dark:group-hover:text-fg-primary'
												)}
											>
												{srv.name}
												{#if disambiguator}
													<span class="ml-1 font-mono font-normal text-fg-muted">({disambiguator})</span>
												{/if}
											</span>
											<span class="mt-0.5 flex items-center gap-1.5 text-xs text-fg-muted">
												<span>{serverTypeLabel(srv.serverType)}</span>
												{#if !srv.configured}
													<span>· Disconnected</span>
												{/if}
											</span>
										</div>
									</div>
									<Check
										aria-hidden="true"
										class={cn(
											'h-4 w-4 shrink-0 text-cyan-hi transition-[opacity,transform] duration-150 motion-reduce:transition-none',
											selected ? 'scale-100 opacity-100' : 'scale-75 opacity-0'
										)}
									/>
								</button>
							{/each}
						</div>
					</div>
				{/if}
			</div>
		</div>
	</div>
{/snippet}

{#snippet deliveryAndAuthFields()}
	<div class="flex flex-col gap-3.5">
		<div class="rounded-xl bg-elevated px-3.5 py-3">
			<label class="flex flex-wrap items-center justify-between gap-3">
				<div class="min-w-0 flex-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">Cooldown (sec)</span>
					<p class="mt-0.5 text-xs text-fg-muted text-pretty">
						Minimum seconds between repeated notifications for the same event (<span class="font-mono tabular-nums">0–86400</span>, <span class="font-mono tabular-nums">0</span> = disabled).
					</p>
				</div>
				<input
					bind:this={cooldownInputEl}
					type="text"
					inputmode="numeric"
					autocomplete="off"
					spellcheck={false}
					maxlength={5}
					required
					aria-invalid={invalidField === 'cooldown' ? 'true' : undefined}
					aria-describedby={invalidField === 'cooldown' ? 'webhook-form-error' : undefined}
					value={formCooldownSeconds}
					onkeydown={preventNonDigitKeydown}
					onpaste={preventNonDigitPaste}
					oninput={(e) => {
						const clean = digitsOnly(e.currentTarget.value);
						formCooldownSeconds = clean;
						e.currentTarget.value = clean;
					}}
					class={cn(
						'h-10 w-28 rounded-lg border bg-canvas px-2.5 py-1.5 font-mono text-xs tabular-nums text-fg-primary focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring md:h-9',
						invalidField === 'cooldown' ? 'border-danger' : 'border-input-border'
					)}
				/>
			</label>
		</div>

		<!-- Collapsible Authentication & Signing (full-height >= 44px disclosure button) -->
		<div class="overflow-hidden rounded-xl bg-elevated">
			<button
				type="button"
				aria-expanded={authExpanded}
				onclick={() => (authExpanded = !authExpanded)}
				class="flex min-h-11 w-full cursor-pointer items-center justify-between gap-2 px-3.5 py-3 text-left transition-colors hover:bg-surface/40 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-focus-ring"
			>
				<div class="flex min-w-0 flex-wrap items-center gap-2">
					<Lock class="h-3.5 w-3.5 shrink-0 text-fg-muted" />
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Authentication &amp; Signing (optional)
					</span>
					{#if (editingTarget?.hasSigningSecret && !formClearSigningSecret) || formSigningSecret.length > 0}
						<Tag tone="neutral">Signed</Tag>
					{/if}
					{#if (editingTarget?.hasAuthHeader && !formClearAuthHeader) || formAuthHeaderName.trim().length > 0}
						<Tag tone="neutral">
							Auth header{formAuthHeaderName.trim() ? `: ${formAuthHeaderName.trim()}` : ''}
						</Tag>
					{/if}
				</div>
				<ChevronDown
					aria-hidden="true"
					class={cn(
						'h-4 w-4 shrink-0 text-fg-muted transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						authExpanded && 'rotate-180'
					)}
				/>
			</button>

			<div use:smoothResize={{ duration: 200 }}>
				{#if authExpanded}
					<div class="px-3.5 pb-3.5">
						<div class="animate-panel-in flex flex-col gap-3 border-t border-border pt-3">
							{#if !encryptionKeyConfigured}
								<div
									class="flex items-start gap-2 rounded-lg bg-warning-soft px-3 py-2 text-xs text-fg-secondary"
								>
									<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
									<p class="text-pretty">
										Set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code>
										(&ge; 32 chars) to store signing secrets or auth headers encrypted at rest.
									</p>
								</div>
							{/if}

							<div class="flex flex-col gap-1.5">
								<label class="flex flex-col gap-1">
									<span class="font-heading text-xs font-semibold text-fg-primary">
										HMAC Signing Secret (optional)
									</span>
									<input
										type="password"
										autocomplete="new-password"
										maxlength={512}
										disabled={formClearSigningSecret}
										placeholder={editingTarget?.hasSigningSecret
											? 'Leave blank to keep existing secret'
											: 'Sent as X-Miru-Signature-256'}
										bind:value={formSigningSecret}
										class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
									/>
								</label>
								<p class="text-xs text-fg-muted text-pretty">
									Signs the JSON body with HMAC-SHA256 in <code class="font-mono text-fg-secondary">X-Miru-Signature-256</code> (<code class="font-mono text-fg-secondary">sha256=&lt;hex&gt;</code>).
								</p>
								{#if editingTarget?.hasSigningSecret}
									<label
										class="flex min-h-11 cursor-pointer items-center gap-2 py-1.5 text-xs text-fg-secondary md:min-h-8"
									>
										<input
											type="checkbox"
											bind:checked={formClearSigningSecret}
											onchange={() => {
												if (formClearSigningSecret) formSigningSecret = '';
											}}
											class="h-4 w-4 shrink-0 accent-cyan"
										/>
										<span>Clear existing signing secret</span>
									</label>
								{/if}
							</div>

							<div class="flex flex-col gap-2">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Custom Auth Header (optional)
								</span>
								<div class="grid grid-cols-1 gap-2.5 sm:grid-cols-2">
									<label class="flex flex-col gap-1">
										<span class="font-heading text-xs text-fg-secondary">Header Name</span>
										<input
											bind:this={authHeaderNameInputEl}
											type="text"
											maxlength={128}
											disabled={formClearAuthHeader}
											placeholder="e.g. Authorization or X-Api-Key"
											aria-invalid={invalidField === 'authHeaderName' ? 'true' : undefined}
											aria-describedby={invalidField === 'authHeaderName' ? 'webhook-form-error' : undefined}
											bind:value={formAuthHeaderName}
											class={cn(
												'rounded-lg border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
												invalidField === 'authHeaderName' ? 'border-danger' : 'border-input-border'
											)}
										/>
									</label>
									<label class="flex flex-col gap-1">
										<span class="font-heading text-xs text-fg-secondary">Header Value</span>
										<input
											bind:this={authHeaderValueInputEl}
											type="password"
											autocomplete="new-password"
											maxlength={2048}
											disabled={formClearAuthHeader}
											placeholder={editingTarget?.hasAuthHeader
												? 'Leave blank to keep existing value'
												: 'e.g. Bearer <token>'}
											aria-invalid={invalidField === 'authHeaderValue' ? 'true' : undefined}
											aria-describedby={invalidField === 'authHeaderValue' ? 'webhook-form-error' : undefined}
											bind:value={formAuthHeaderValue}
											class={cn(
												'rounded-lg border bg-canvas px-3 py-2 font-mono text-xs text-fg-primary disabled:opacity-50 focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
												invalidField === 'authHeaderValue' ? 'border-danger' : 'border-input-border'
											)}
										/>
									</label>
								</div>
								{#if editingTarget?.hasAuthHeader}
									<label
										class="flex min-h-11 cursor-pointer items-center gap-2 py-1.5 text-xs text-fg-secondary md:min-h-8"
									>
										<input
											type="checkbox"
											bind:checked={formClearAuthHeader}
											onchange={() => {
												if (formClearAuthHeader) {
													formAuthHeaderName = '';
													formAuthHeaderValue = '';
												} else {
													formAuthHeaderName = editingTarget?.authHeaderName ?? '';
												}
											}}
											class="h-4 w-4 shrink-0 accent-cyan"
										/>
										<span>Clear existing auth header</span>
									</label>
								{/if}
							</div>
						</div>
					</div>
				{/if}
			</div>
		</div>
	</div>
{/snippet}

<Dialog.Root {open} onOpenChange={handleDialogOpenChange}>
	<Dialog.Portal>
		<Dialog.Overlay
			class="fixed inset-0 z-50 bg-black/60 backdrop-blur-[2px] data-[state=open]:animate-fade-in data-[state=closed]:animate-sheet-overlay-out md:data-[state=closed]:animate-fade-out"
		/>
		<Dialog.Content
			bind:ref={dialogContentEl}
			onkeydown={handleFormKeydown}
			onOpenAutoFocus={(e) => {
				if (!shouldAutoFocusInput()) {
					e.preventDefault();
					dialogContentEl?.focus({ preventScroll: true });
					return;
				}
				if (!isEdit && nameInputEl) {
					e.preventDefault();
					nameInputEl.focus();
				}
			}}
			class="fixed inset-x-0 bottom-0 z-50 flex h-[92dvh] max-h-[92dvh] flex-col overflow-hidden rounded-t-2xl border-t border-border-strong bg-surface shadow-2xl focus:outline-none data-[state=open]:animate-sheet-up data-[state=closed]:animate-sheet-down md:inset-auto md:top-1/2 md:left-1/2 md:h-[min(780px,88dvh)] md:w-[min(940px,calc(100vw-2rem))] md:-translate-x-1/2 md:-translate-y-1/2 md:rounded-2xl md:border md:data-[state=open]:animate-fade-in md:data-[state=closed]:animate-fade-out safe-pb"
		>
			<form
				onsubmit={handleFormSubmit}
				novalidate
				class="flex min-h-0 flex-1 flex-col"
			>
				<!-- Fixed Header -->
				<div class="shrink-0 border-b border-border px-5 pt-4 pb-3.5">
					<div class="flex items-start justify-between gap-3">
						<div class="min-w-0 flex-1">
							<Dialog.Title class="truncate font-heading text-base font-semibold text-fg-primary">
								{isEdit ? `Edit Webhook · ${editingTarget?.name ?? ''}` : 'Add Outbound Webhook'}
							</Dialog.Title>
							<Dialog.Description class="mt-0.5 text-xs text-fg-secondary">
								{isEdit
									? 'Update subscriptions, inline thresholds, destination, or authentication'
									: 'Set your endpoint, pick events with inline rules, and test before saving'}
							</Dialog.Description>
						</div>

						<button
							type="button"
							aria-label="Close panel"
							onclick={requestClose}
							class="-mt-1 -mr-1 inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-[background-color,color,transform] duration-150 hover:bg-elevated hover:text-fg-primary active:scale-90 motion-reduce:active:scale-100 md:h-9 md:w-9 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<X class="h-4 w-4" />
						</button>
					</div>

					{#if isEdit}
						<!-- Edit Mode: Compact 3-Tab Workspace (Zero Nested Scrollbars) -->
						<div class="mt-3">
							<SegmentedControl
								options={editTabOptions}
								value={editTab}
								onchange={(next) => {
									editTab = next;
									clearError();
								}}
								label="Edit webhook sections"
							/>
						</div>
					{:else}
						<!-- Create Mode: Guided 3-Step Indicator -->
						<nav aria-label="Webhook setup steps" class="mt-3 flex items-center gap-1.5 sm:gap-2">
							{#each CREATE_STEPS as item, idx (item.step)}
								{@const active = createStep === item.step}
								{@const completed = createStep > item.step}
								<button
									type="button"
									aria-current={active ? 'step' : undefined}
									onclick={() => void goToStep(item.step)}
									class={cn(
										'inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-lg px-2.5 py-1 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-9',
										active
											? 'bg-elevated text-fg-primary ring-1 ring-border-strong'
											: completed
												? 'text-fg-primary hover:bg-elevated/70'
												: 'text-fg-muted hover:bg-elevated/50 hover:text-fg-secondary'
									)}
								>
									<span
										class={cn(
											'inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full font-mono text-xs tabular-nums',
											active
												? 'bg-primary text-primary-fg'
												: completed
													? 'bg-success-soft text-success'
													: 'bg-elevated text-fg-muted'
										)}
									>
										{#if completed}
											<Check class="h-3 w-3" />
										{:else}
											{item.step}
										{/if}
									</span>
									<span class="sm:hidden">{item.shortLabel}</span>
									<span class="hidden sm:inline">{item.label}</span>
									{#if item.step === 2}
										<span class="font-mono text-xs tabular-nums text-fg-muted">
											({formEvents.length})
										</span>
									{/if}
								</button>
								{#if idx < CREATE_STEPS.length - 1}
									<span aria-hidden="true" class="h-px flex-1 bg-border"></span>
								{/if}
							{/each}
						</nav>
					{/if}
				</div>

				<!-- Unsaved Changes Discard Guard (Edit Mode) -->
				{#if confirmDiscardOpen}
					<div
						transition:modalBanner={{ duration: 200 }}
						role="alert"
						class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-warning/40 bg-warning-soft px-5 py-2.5 text-xs"
					>
						<span class="font-heading font-semibold text-warning">
							Discard unsaved changes to this webhook?
						</span>
						<div class="flex items-center gap-2">
							<Button
								type="button"
								variant="ghost"
								size="sm"
								onclick={() => (confirmDiscardOpen = false)}
							>
								Keep editing
							</Button>
							<Button
								type="button"
								variant="destructive"
								size="sm"
								onclick={() => {
									confirmDiscardOpen = false;
									onOpenChange(false);
								}}
							>
								Discard
							</Button>
						</div>
					</div>
				{/if}

				<!-- Error Alert -->
				{#if formError}
					<div
						id="webhook-form-error"
						transition:modalBanner={{ duration: 220 }}
						role="alert"
						class="shrink-0 border-b border-danger/30 bg-danger-soft px-5 py-2.5 text-xs text-danger"
					>
						{formError}
					</div>
				{/if}

				<!-- Body (Single Scroll Surface per View — Zero Nested Scrollbars) -->
				<div class="relative flex min-h-0 flex-1 flex-col">
					{#if isEdit}
						{#if editTab === 'events'}
							<div class="flex min-h-0 flex-1 flex-col px-5 py-4">
								<WebhookEventPicker
									bind:this={eventPickerRef}
									initialCategory={formEvents.length > 0 ? 'selected' : 'all'}
									invalidField={pickerInvalidField}
									bind:selectedEvents={formEvents}
									bind:transcode4kOnly={formTranscode4kOnly}
									bind:transcodeSwOnly={formTranscodeSwOnly}
									bind:concurrentThreshold={formConcurrentThreshold}
									bind:bufferingThreshold={formBufferingThreshold}
									bind:bufferingWindowSeconds={formBufferingWindowSeconds}
									bind:bandwidthThresholdMbps={formBandwidthThresholdMbps}
									bind:bandwidthWanOnly={formBandwidthWanOnly}
									bind:staleMediaUnwatchedDays={formStaleMediaUnwatchedDays}
								/>
							</div>
						{:else}
							<div
								bind:this={bodyScrollEl}
								class="miru-overlay-scroll flex min-h-0 flex-1 flex-col overflow-y-auto px-5 py-4"
							>
								{#if editTab === 'destination'}
									{@render destinationFields()}
								{:else}
									<div class="mx-auto w-full max-w-2xl">
										{@render deliveryAndAuthFields()}
									</div>
								{/if}
							</div>
							<OverlayScrollbar target={bodyScrollEl} />
						{/if}
					{:else}
						<!-- Create Mode: Guided 3-Step Flow -->
						{#key createStep}
							{#if createStep === 2}
								<div
									in:stepSlide={{ direction: stepDirection, duration: 200 }}
									class="flex min-h-0 flex-1 flex-col gap-2.5 px-5 py-3.5"
								>
									<!-- Compact Step 1 Context Reminder -->
									<div class="flex shrink-0 flex-wrap items-center justify-between gap-2 text-xs text-fg-muted">
										<div class="flex min-w-0 items-center gap-1.5">
											<span class="truncate font-heading font-semibold text-fg-primary">
												{formName.trim()}
											</span>
											<span aria-hidden="true">·</span>
											<span class="truncate">{step2ScopeSummary}</span>
										</div>
										<span class="font-mono text-xs tabular-nums">
											{formEvents.length} selected
										</span>
									</div>

									<WebhookEventPicker
										bind:this={eventPickerRef}
										showPresets
										initialCategory="all"
										invalidField={pickerInvalidField}
										bind:selectedEvents={formEvents}
										bind:transcode4kOnly={formTranscode4kOnly}
										bind:transcodeSwOnly={formTranscodeSwOnly}
										bind:concurrentThreshold={formConcurrentThreshold}
										bind:bufferingThreshold={formBufferingThreshold}
										bind:bufferingWindowSeconds={formBufferingWindowSeconds}
										bind:bandwidthThresholdMbps={formBandwidthThresholdMbps}
										bind:bandwidthWanOnly={formBandwidthWanOnly}
										bind:staleMediaUnwatchedDays={formStaleMediaUnwatchedDays}
									/>
								</div>
							{:else}
								<div
									bind:this={bodyScrollEl}
									in:stepSlide={{ direction: stepDirection, duration: 200 }}
									class="miru-overlay-scroll flex min-h-0 flex-1 flex-col overflow-y-auto px-5 py-4"
								>
									{#if createStep === 1}
										{@render destinationFields()}
									{:else}
										<!-- Step 3: Delivery, Security & Review -->
										<div class="mx-auto flex w-full max-w-2xl flex-col gap-4">
											{@render deliveryAndAuthFields()}

											<!-- Review Summary -->
											<div class="flex flex-col gap-2.5 rounded-xl bg-elevated p-3.5 text-xs">
												<div class="flex items-center justify-between gap-2 border-b border-border pb-2">
													<span class="font-heading text-xs font-semibold text-fg-primary">
														Summary
													</span>
													<span class="font-mono text-xs tabular-nums text-fg-muted">
														Cooldown {formCooldownSeconds.trim() || '—'}s
													</span>
												</div>

												<div class="flex flex-wrap items-center gap-1.5">
													<span class="font-heading font-semibold text-fg-primary">
														{formName.trim() || 'Untitled Webhook'}
													</span>
													<StatusBadge tone={formEnabled ? 'success' : 'neutral'}>
														{formEnabled ? 'Enabled' : 'Disabled'}
													</StatusBadge>
													{#if formSigningSecret.length > 0}
														<Tag tone="neutral">
															<Lock class="h-3 w-3" />
															Signed
														</Tag>
													{/if}
													{#if formAuthHeaderName.trim().length > 0}
														<Tag tone="neutral">
															<KeyRound class="h-3 w-3" />
															{formAuthHeaderName.trim()}
														</Tag>
													{/if}
												</div>

												<p class="truncate font-mono text-xs text-fg-muted" title={formUrl}>
													{formUrl.trim()}
												</p>

												<div class="flex flex-wrap items-center gap-1.5">
													{#if formServerScope === 'SELECTED'}
														{#each formServerIds as sid (sid)}
															<Tag tone="neutral">
																<Server class="h-3 w-3" />
																{serverLabel(sid)}
															</Tag>
														{/each}
													{:else}
														<Tag tone="neutral">All servers</Tag>
													{/if}
													{#each thresholdTags as rule (rule)}
														<Tag tone="cyan">{rule}</Tag>
													{/each}
												</div>

												<div class="flex flex-wrap items-center gap-1.5 pt-0.5">
													{#each visibleReviewEvents as ev (ev)}
														<Tag tone="neutral" mono>{ev}</Tag>
													{/each}
													{#if hiddenReviewEventCount > 0}
														<button
															type="button"
															onclick={() => (showAllReviewEvents = true)}
															class="inline-flex min-h-7 cursor-pointer items-center rounded-md bg-surface px-2 font-mono text-xs font-medium text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
														>
															+{hiddenReviewEventCount} more
														</button>
													{:else if showAllReviewEvents && formEvents.length > REVIEW_EVENTS_CAP}
														<button
															type="button"
															onclick={() => (showAllReviewEvents = false)}
															class="inline-flex min-h-7 cursor-pointer items-center rounded-md bg-surface px-2 font-heading text-xs font-semibold text-cyan-hi hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
														>
															Show less
														</button>
													{/if}
												</div>
											</div>
										</div>
									{/if}
								</div>
								<OverlayScrollbar target={bodyScrollEl} />
							{/if}
						{/key}
					{/if}
				</div>

				<!-- Inline Test Outcome Strip -->
				{#if testOutcome}
					<div
						transition:modalBanner={{ duration: 220 }}
						role="status"
						aria-live="polite"
						class={cn(
							'flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-border px-5 py-2.5 text-xs',
							testOutcome.status === 'DELIVERED'
								? 'bg-success-soft text-success'
								: 'bg-danger-soft text-danger'
						)}
					>
						<div class="flex flex-wrap items-center gap-2">
							{#if testOutcome.status === 'DELIVERED'}
								<CheckCircle2 class="h-3.5 w-3.5 shrink-0" />
							{:else}
								<AlertTriangle class="h-3.5 w-3.5 shrink-0" />
							{/if}
							<span class="font-heading font-semibold">
								Test {testOutcome.status === 'DELIVERED' ? 'Delivered' : 'Failed'}
							</span>
							{#if testOutcome.httpStatus !== null && testOutcome.httpStatus !== undefined}
								<span class="font-mono text-xs tabular-nums">HTTP {testOutcome.httpStatus}</span>
							{/if}
							{#if testOutcome.durationMs !== null && testOutcome.durationMs !== undefined}
								<span class="font-mono text-xs tabular-nums">{testOutcome.durationMs}ms</span>
							{/if}
							{#if testWasDraft && isEdit}
								<span class="text-xs opacity-80">· Draft test (not logged until saved)</span>
							{/if}
						</div>
						{#if testOutcome.errorMessage}
							<span class="font-mono text-xs">{testOutcome.errorMessage}</span>
						{/if}
					</div>
				{/if}

				<!-- Fixed Footer -->
				<div
					class="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-border bg-surface px-5 py-3.5"
				>
					{#if isEdit}
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={testSending || formSubmitting}
							onclick={() => void handleSendTest()}
						>
							<Send class="h-3.5 w-3.5" />
							{testSending
								? 'Sending…'
								: editEndpointOrAuthDirty
									? 'Test Unsaved Draft'
									: 'Send Test'}
						</Button>

						<div class="flex items-center gap-2">
							<Button
								type="button"
								variant="ghost"
								size="sm"
								disabled={formSubmitting}
								onclick={requestClose}
							>
								Cancel
							</Button>
							<Button type="submit" variant="primary" size="sm" disabled={formSubmitting}>
								{formSubmitting ? 'Saving…' : 'Save Changes'}
							</Button>
						</div>
					{:else if createStep === 1}
						<span class="font-mono text-xs tabular-nums text-fg-muted">Step 1 of 3</span>
						<div class="flex items-center gap-2">
							<Button type="button" variant="ghost" size="sm" onclick={requestClose}>
								Cancel
							</Button>
							<Button type="button" variant="primary" size="sm" onclick={goNext}>
								Continue
								<ArrowRight class="h-3.5 w-3.5" />
							</Button>
						</div>
					{:else if createStep === 2}
						<Button type="button" variant="outline" size="sm" onclick={goBack}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
						<div class="flex items-center gap-2">
							<Button type="button" variant="ghost" size="sm" onclick={requestClose}>
								Cancel
							</Button>
							<Button type="button" variant="primary" size="sm" onclick={goNext}>
								Continue
								<ArrowRight class="h-3.5 w-3.5" />
							</Button>
						</div>
					{:else}
						<Button type="button" variant="outline" size="sm" onclick={goBack}>
							<ArrowLeft class="h-3.5 w-3.5" />
							Back
						</Button>
						<div class="flex flex-wrap items-center gap-2">
							<Button type="button" variant="ghost" size="sm" onclick={requestClose}>
								Cancel
							</Button>
							<Button
								type="button"
								variant="outline"
								size="sm"
								disabled={testSending || formSubmitting}
								onclick={() => void handleSendTest()}
							>
								<Send class="h-3.5 w-3.5" />
								{testSending ? 'Sending…' : 'Send Test'}
							</Button>
							<Button type="submit" variant="primary" size="sm" disabled={formSubmitting}>
								{formSubmitting ? 'Creating…' : 'Create Webhook'}
							</Button>
						</div>
					{/if}
				</div>
			</form>
		</Dialog.Content>
	</Dialog.Portal>
</Dialog.Root>
