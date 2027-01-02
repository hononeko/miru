<script lang="ts">
	import { tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		WebhookDeliveryDto,
		WebhookServerScope,
		WebhookTargetDto
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Sheet, { type SheetCloseReason } from '$components/ui/Sheet.svelte';
	import { modalBanner, stepSlide } from '$lib/motion';
	import { formatDisambiguatedServerName } from '$lib/serverLabels';
	import { cn, shouldAutoFocusInput } from '$lib/utils';
	import WebhookComposerFooter from './WebhookComposerFooter.svelte';
	import WebhookComposerHeader from './WebhookComposerHeader.svelte';
	import WebhookDeliveryAuthFields from './WebhookDeliveryAuthFields.svelte';
	import WebhookDestinationFields from './WebhookDestinationFields.svelte';
	import WebhookEventPicker, { type EventPickerInvalidField } from './WebhookEventPicker.svelte';
	import WebhookReviewSummary from './WebhookReviewSummary.svelte';
	import { activeThresholdSummaries, type ScopeableServer } from './webhookCatalog';
	import {
		buildWebhookCreateBody,
		buildWebhookPatchBody,
		buildWebhookTestDraftBody,
		createInitialWebhookForm,
		isWebhookEndpointOrAuthDirty,
		isWebhookTargetDirty,
		safeIntOrFallback,
		validateWebhookDelivery,
		validateWebhookEndpoint,
		validateWebhookEvents,
		type WebhookFormSnapshot,
		type WebhookInvalidField
	} from './webhookComposerValidation';

	type AvailableServer = ScopeableServer & { id: string };
	type CreateStep = 1 | 2 | 3;
	type EditTab = 'events' | 'destination' | 'delivery';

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

	let form = $state<WebhookFormSnapshot>(createInitialWebhookForm(null));

	let createStep = $state<CreateStep>(1);
	let stepDirection = $state<1 | -1>(1);
	let editTab = $state<EditTab>('events');
	let authExpanded = $state(false);
	let showAllReviewEvents = $state(false);
	let confirmDiscardOpen = $state(false);
	let formSubmitting = $state(false);
	let formError = $state<string | null>(null);
	let invalidField = $state<WebhookInvalidField>(null);
	let testSending = $state(false);
	let testOutcome = $state<WebhookDeliveryDto | null>(null);
	let testWasDraft = $state(false);

	let bodyScrollEl: HTMLDivElement | undefined = $state();
	let dialogContentEl: HTMLDivElement | null = $state(null);
	let keepEditingBtnEl: HTMLButtonElement | null = $state(null);
	let lastFocusedBeforeDiscard: HTMLElement | null = null;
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
			lastFocusedBeforeDiscard = null;
			showAllReviewEvents = false;
			form = createInitialWebhookForm(editingTarget);
			if (editingTarget) {
				editTab = 'events';
				authExpanded = Boolean(editingTarget.hasSigningSecret || editingTarget.hasAuthHeader);
			} else {
				createStep = 1;
				stepDirection = 1;
				authExpanded = false;
			}
		} else if (!open && wasOpen) {
			wasOpen = false;
		}
	});

	const isEdit = $derived(editingTarget !== null);
	const hasRedactedUrl = $derived(Boolean(editingTarget && form.originalRedactedUrl.includes('?***')));

	const thresholdTags = $derived(
		activeThresholdSummaries({
			subscribedEvents: form.events,
			transcode4kOnly: form.transcode4kOnly,
			transcodeSwOnly: form.transcodeSwOnly,
			concurrentStreamThreshold: safeIntOrFallback(
				form.concurrentThreshold,
				editingTarget?.concurrentStreamThreshold ?? 3
			),
			bufferingSpikeThreshold: safeIntOrFallback(
				form.bufferingThreshold,
				editingTarget?.bufferingSpikeThreshold ?? 3
			),
			bufferingWindowSeconds: safeIntOrFallback(
				form.bufferingWindowSeconds,
				editingTarget?.bufferingWindowSeconds ?? 120
			),
			bandwidthThresholdMbps: safeIntOrFallback(
				form.bandwidthThresholdMbps,
				editingTarget?.bandwidthThresholdMbps ?? 50
			),
			bandwidthWanOnly: form.bandwidthWanOnly,
			staleMediaUnwatchedDays: safeIntOrFallback(
				form.staleMediaUnwatchedDays,
				editingTarget?.staleMediaUnwatchedDays ?? 180
			)
		})
	);

	const editEndpointOrAuthDirty = $derived(
		isWebhookEndpointOrAuthDirty(editingTarget, form, hasRedactedUrl)
	);
	const isEditDirty = $derived(
		isWebhookTargetDirty(editingTarget, form, editEndpointOrAuthDirty)
	);

	const pickerInvalidField = $derived<EventPickerInvalidField>(
		invalidField === 'concurrent' ||
			invalidField === 'bufferingSpikes' ||
			invalidField === 'bufferingWindow' ||
			invalidField === 'bandwidth' ||
			invalidField === 'staleMediaDays'
			? invalidField
			: null
	);

	function serverLabel(serverId: string): string {
		const matched = availableServers.find((srv) => srv.id === serverId);
		return matched ? formatDisambiguatedServerName(matched, availableServers) : serverId;
	}

	const selectedServerLabels = $derived(form.serverIds.map(serverLabel));
	const step2ScopeSummary = $derived(
		form.serverScope === 'SELECTED' ? selectedServerLabels.join(', ') : 'All servers'
	);

	function clearError() {
		formError = null;
		invalidField = null;
	}

	async function openDiscardConfirm() {
		if (!confirmDiscardOpen) {
			lastFocusedBeforeDiscard =
				document.activeElement instanceof HTMLElement ? document.activeElement : null;
			confirmDiscardOpen = true;
		}
		await tick();
		keepEditingBtnEl?.focus();
	}

	async function dismissDiscardConfirm() {
		confirmDiscardOpen = false;
		await tick();
		if (
			lastFocusedBeforeDiscard &&
			lastFocusedBeforeDiscard.isConnected &&
			dialogContentEl?.contains(lastFocusedBeforeDiscard)
		) {
			lastFocusedBeforeDiscard.focus();
		} else {
			dialogContentEl?.focus({ preventScroll: true });
		}
		lastFocusedBeforeDiscard = null;
	}

	function requestClose() {
		if (formSubmitting) return;
		if (isEdit && isEditDirty) {
			void openDiscardConfirm();
			return;
		}
		confirmDiscardOpen = false;
		onOpenChange(false);
	}

	function handleBeforeClose(reason: SheetCloseReason): boolean {
		if (formSubmitting) return false;
		if (reason === 'escape' && confirmDiscardOpen) {
			void dismissDiscardConfirm();
			return false;
		}
		if (reason === 'outside' && confirmDiscardOpen) {
			keepEditingBtnEl?.focus();
			return false;
		}
		if (isEdit && isEditDirty) {
			void openDiscardConfirm();
			return false;
		}
		confirmDiscardOpen = false;
		return true;
	}

	function handleDialogOpenChange(next: boolean) {
		if (next) {
			onOpenChange(true);
		} else {
			confirmDiscardOpen = false;
			onOpenChange(false);
		}
	}

	function startReplaceUrl() {
		form.replacingUrl = true;
		form.url = '';
		clearError();
		void tick().then(() => urlInputEl?.focus());
	}

	function cancelReplaceUrl() {
		form.replacingUrl = false;
		form.url = form.originalRedactedUrl;
		clearError();
	}

	function toggleServer(serverId: string) {
		if (form.serverIds.includes(serverId)) {
			form.serverIds = form.serverIds.filter((id) => id !== serverId);
		} else {
			form.serverIds = [...form.serverIds, serverId];
			if (invalidField === 'servers') clearError();
		}
	}

	function handleServerScopeChange(nextScope: WebhookServerScope) {
		form.serverScope = nextScope;
		if (nextScope === 'ALL') {
			form.serverIds = [];
		} else if (form.serverIds.length === 0 && availableServers.length === 1) {
			form.serverIds = [availableServers[0].id];
		}
	}

	async function reportValidationError(err: { field: WebhookInvalidField; message: string }) {
		formError = err.message;
		invalidField = err.field;
		await focusInvalidField(err.field);
	}

	async function focusInvalidField(field: WebhookInvalidField) {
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
			else serverGridEl?.querySelector<HTMLButtonElement>('button[aria-pressed]')?.focus();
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
			if (field !== 'events') await eventPickerRef?.revealInvalidField(field);
			return;
		}
		if (isEdit) editTab = 'delivery';
		else if (createStep !== 3) {
			stepDirection = 1;
			createStep = 3;
		}
		if (field === 'authHeaderName' || field === 'authHeaderValue') authExpanded = true;
		await tick();
		if (field === 'cooldown') cooldownInputEl?.focus();
		else if (field === 'authHeaderName') authHeaderNameInputEl?.focus();
		else if (field === 'authHeaderValue') authHeaderValueInputEl?.focus();
	}

	async function goToStep(target: CreateStep) {
		if (target === createStep) return;
		clearError();
		if (target > createStep) {
			const endpointErr = validateWebhookEndpoint(form, hasRedactedUrl);
			if (endpointErr) return reportValidationError(endpointErr);
			if (target === 3) {
				const eventsErr = validateWebhookEvents(form);
				if (eventsErr) return reportValidationError(eventsErr);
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

		const endpointErr = validateWebhookEndpoint(form, hasRedactedUrl);
		if (endpointErr) return reportValidationError(endpointErr);

		const deliveryCheck = validateWebhookDelivery(form, editingTarget);
		if (
			deliveryCheck.error !== null &&
			(deliveryCheck.error.field === 'authHeaderName' ||
				deliveryCheck.error.field === 'authHeaderValue')
		) {
			return reportValidationError(deliveryCheck.error);
		}

		testSending = true;
		try {
			const delivery = unwrap(
				await api.POST('/api/v1/admin/webhooks/test', {
					body: buildWebhookTestDraftBody(form, editingTarget, hasRedactedUrl)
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

		const endpointErr = validateWebhookEndpoint(form, hasRedactedUrl);
		if (endpointErr) return reportValidationError(endpointErr);
		const eventsErr = validateWebhookEvents(form);
		if (eventsErr) return reportValidationError(eventsErr);
		const deliveryCheck = validateWebhookDelivery(form, editingTarget);
		if (deliveryCheck.error !== null) return reportValidationError(deliveryCheck.error);

		formSubmitting = true;
		try {
			if (editingTarget) {
				const saved = unwrap(
					await api.PATCH('/api/v1/admin/webhooks/{id}', {
						params: { path: { id: editingTarget.id } },
						body: buildWebhookPatchBody(
							form,
							editingTarget,
							hasRedactedUrl,
							deliveryCheck.cooldownSeconds
						)
					})
				);
				onSaved(saved, 'edit');
			} else {
				const created = unwrap(
					await api.POST('/api/v1/admin/webhooks', {
						body: buildWebhookCreateBody(form, deliveryCheck.cooldownSeconds)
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
</script>

{#snippet destinationFields()}
	<WebhookDestinationFields
		bind:formName={form.name}
		bind:formUrl={form.url}
		formOriginalRedactedUrl={form.originalRedactedUrl}
		{hasRedactedUrl}
		replacingUrl={form.replacingUrl}
		bind:formEnabled={form.enabled}
		formServerScope={form.serverScope}
		formServerIds={form.serverIds}
		{availableServers}
		{invalidField}
		onStartReplaceUrl={startReplaceUrl}
		onCancelReplaceUrl={cancelReplaceUrl}
		onServerScopeChange={handleServerScopeChange}
		onToggleServer={toggleServer}
		bind:nameInputEl
		bind:urlInputEl
		bind:serverGridEl
	/>
{/snippet}

{#snippet deliveryFields()}
	<WebhookDeliveryAuthFields
		{editingTarget}
		{encryptionKeyConfigured}
		bind:formCooldownSeconds={form.cooldownSeconds}
		bind:authExpanded
		bind:formSigningSecret={form.signingSecret}
		bind:formClearSigningSecret={form.clearSigningSecret}
		bind:formAuthHeaderName={form.authHeaderName}
		bind:formAuthHeaderValue={form.authHeaderValue}
		bind:formClearAuthHeader={form.clearAuthHeader}
		{invalidField}
		bind:cooldownInputEl
		bind:authHeaderNameInputEl
		bind:authHeaderValueInputEl
	/>
{/snippet}

{#snippet eventPicker(showPresets: boolean, initialCategory: 'all' | 'selected')}
	<WebhookEventPicker
		bind:this={eventPickerRef}
		{showPresets}
		{initialCategory}
		legacyPreservedEvents={editingTarget?.subscribedEvents ?? []}
		invalidField={pickerInvalidField}
		bind:selectedEvents={form.events}
		bind:transcode4kOnly={form.transcode4kOnly}
		bind:transcodeSwOnly={form.transcodeSwOnly}
		bind:concurrentThreshold={form.concurrentThreshold}
		bind:bufferingThreshold={form.bufferingThreshold}
		bind:bufferingWindowSeconds={form.bufferingWindowSeconds}
		bind:bandwidthThresholdMbps={form.bandwidthThresholdMbps}
		bind:bandwidthWanOnly={form.bandwidthWanOnly}
		bind:staleMediaUnwatchedDays={form.staleMediaUnwatchedDays}
	/>
{/snippet}

<Sheet
	{open}
	onOpenChange={handleDialogOpenChange}
	onBeforeClose={handleBeforeClose}
	busy={formSubmitting}
	desktopLayout="center"
	scrollableBody={false}
	title={isEdit ? `Edit Webhook · ${editingTarget?.name ?? ''}` : 'Add Outbound Webhook'}
	titleClass="truncate"
	description={isEdit
		? 'Update subscriptions, inline thresholds, destination, or authentication'
		: 'Set your endpoint, pick events with inline rules, and test before saving'}
	contentClass="h-[92dvh] md:h-[min(780px,88dvh)] md:w-[min(940px,calc(100vw-2rem))]"
	footerClass="flex-wrap justify-between"
	onsubmit={handleFormSubmit}
	novalidate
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
	bind:contentRef={dialogContentEl}
>
	{#snippet headerExtra()}
		<WebhookComposerHeader
			{isEdit}
			{editTab}
			{createStep}
			eventCount={form.events.length}
			onEditTabChange={(next) => {
				editTab = next;
				clearError();
			}}
			onGoToStep={(step) => void goToStep(step)}
		/>
	{/snippet}

	{#snippet banner()}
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
						bind:ref={keepEditingBtnEl}
						type="button"
						variant="ghost"
						size="sm"
						onclick={() => void dismissDiscardConfirm()}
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
	{/snippet}

	{#if isEdit}
		{#if editTab === 'events'}
			<div class="flex min-h-0 flex-1 flex-col px-5 py-4">
				{@render eventPicker(false, form.events.length > 0 ? 'selected' : 'all')}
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
						{@render deliveryFields()}
					</div>
				{/if}
			</div>
			<OverlayScrollbar target={bodyScrollEl} />
		{/if}
	{:else}
		{#key createStep}
			{#if createStep === 2}
				<div
					in:stepSlide={{ direction: stepDirection, duration: 200 }}
					class="flex min-h-0 flex-1 flex-col gap-2.5 px-5 py-3.5"
				>
					<div class="flex shrink-0 flex-wrap items-center justify-between gap-2 text-xs text-fg-muted">
						<div class="flex min-w-0 items-center gap-1.5">
							<span class="truncate font-heading font-semibold text-fg-primary">
								{form.name.trim()}
							</span>
							<span aria-hidden="true">·</span>
							<span class="truncate">{step2ScopeSummary}</span>
						</div>
						<span class="font-mono text-xs tabular-nums">
							{form.events.length} selected
						</span>
					</div>

					{@render eventPicker(true, 'all')}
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
						<div class="mx-auto flex w-full max-w-2xl flex-col gap-4">
							{@render deliveryFields()}

							<WebhookReviewSummary
								name={form.name}
								url={form.url}
								enabled={form.enabled}
								cooldownSeconds={form.cooldownSeconds}
								hasSigningSecret={form.signingSecret.length > 0}
								authHeaderName={form.authHeaderName}
								serverScope={form.serverScope}
								serverLabels={selectedServerLabels}
								{thresholdTags}
								events={form.events}
								bind:showAllEvents={showAllReviewEvents}
							/>
						</div>
					{/if}
				</div>
				<OverlayScrollbar target={bodyScrollEl} />
			{/if}
		{/key}
	{/if}

	{#snippet beforeFooter()}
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
	{/snippet}

	{#snippet footer()}
		<WebhookComposerFooter
			{isEdit}
			{createStep}
			{editEndpointOrAuthDirty}
			{testSending}
			{formSubmitting}
			onSendTest={() => void handleSendTest()}
			onRequestClose={requestClose}
			onGoBack={goBack}
			onGoNext={goNext}
		/>
	{/snippet}
</Sheet>
