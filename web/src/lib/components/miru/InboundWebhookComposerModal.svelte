<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		CreateInboundWebhookEndpointResponse,
		InboundWebhookAuthMode,
		InboundWebhookEndpointDto,
		InboundWebhookTopic
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { modalBanner } from '$lib/motion';
	import { cn } from '$lib/utils';
	import {
		formatInboundAuthBadge,
		formatInboundClassifierLabel,
		INBOUND_AUTH_MODE_OPTIONS,
		INBOUND_TOPIC_OPTIONS,
		validateInboundAuthHeaderName
	} from './inboundWebhookCatalog';

	type Props = {
		open: boolean;
		editingEndpoint: InboundWebhookEndpointDto | null;
		encryptionKeyConfigured: boolean;
		availableClassifiers: ReadonlyArray<string>;
		onOpenChange: (open: boolean) => void;
		onCreated: (created: CreateInboundWebhookEndpointResponse) => void;
		onUpdated: (updated: InboundWebhookEndpointDto) => void;
	};

	let {
		open = $bindable(false),
		editingEndpoint,
		encryptionKeyConfigured,
		availableClassifiers,
		onOpenChange,
		onCreated,
		onUpdated
	}: Props = $props();

	let name = $state('');
	let classifierKey = $state('generic');
	let allowedTopics = $state<InboundWebhookTopic[]>(['media_requests', 'reported_issues']);
	let authMode = $state<InboundWebhookAuthMode>('bearer_token');
	let authHeaderName = $state('X-Webhook-Token');
	let enabled = $state(true);

	let submitting = $state(false);
	let submitError = $state<string | null>(null);
	let nameError = $state<string | null>(null);
	let topicsError = $state<string | null>(null);
	let authHeaderError = $state<string | null>(null);
	let wasOpen = false;

	const isEdit = $derived(editingEndpoint !== null);
	const modalTitle = $derived(
		editingEndpoint ? `Edit Inbound Webhook · ${editingEndpoint.name}` : 'Add Inbound Webhook'
	);
	const modalDescription = $derived(
		editingEndpoint
			? 'Update topics, custom header name, or enabled state without rotating the secret.'
			: 'Generate a dedicated receiver URL and one-time secret for an external tool or automation.'
	);

	const authModeSegments = $derived<ReadonlyArray<SegmentOption<InboundWebhookAuthMode>>>(
		INBOUND_AUTH_MODE_OPTIONS.map((opt) => ({
			value: opt.value,
			label: opt.label,
			disabled: opt.value === 'hmac_sha256' && !encryptionKeyConfigured,
			title:
				opt.value === 'hmac_sha256' && !encryptionKeyConfigured
					? 'Configure MIRU_ENCRYPTION_KEY (>= 32 chars) to enable HMAC-SHA256 signing.'
					: opt.hint
		}))
	);

	const selectedAuthModeInfo = $derived(
		INBOUND_AUTH_MODE_OPTIONS.find((opt) => opt.value === authMode) ?? INBOUND_AUTH_MODE_OPTIONS[0]
	);

	const classifierOptions = $derived<ReadonlyArray<SelectOption<string>>>(
		(availableClassifiers.length > 0 ? availableClassifiers : ['generic']).map((key) => ({
			value: key,
			label: formatInboundClassifierLabel(key)
		}))
	);

	const showClassifierPicker = $derived(classifierOptions.length > 1);

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			submitError = null;
			nameError = null;
			topicsError = null;
			authHeaderError = null;
			submitting = false;
			if (editingEndpoint) {
				name = editingEndpoint.name;
				classifierKey = editingEndpoint.classifierKey;
				allowedTopics = [...editingEndpoint.allowedTopics];
				authMode = editingEndpoint.authMode;
				authHeaderName = editingEndpoint.authHeaderName ?? 'X-Webhook-Token';
				enabled = editingEndpoint.enabled;
			} else {
				name = '';
				classifierKey = availableClassifiers.includes('generic')
					? 'generic'
					: (availableClassifiers[0] ?? 'generic');
				allowedTopics = ['media_requests', 'reported_issues'];
				authMode = 'bearer_token';
				authHeaderName = 'X-Webhook-Token';
				enabled = true;
			}
		} else if (!open && wasOpen) {
			wasOpen = false;
		}
	});

	function toggleTopic(topic: InboundWebhookTopic, checked: boolean) {
		if (checked) {
			if (!allowedTopics.includes(topic)) {
				allowedTopics = [...allowedTopics, topic];
			}
		} else {
			allowedTopics = allowedTopics.filter((t) => t !== topic);
		}
		if (allowedTopics.length > 0) {
			topicsError = null;
		}
	}

	function validateForm(): boolean {
		let valid = true;
		const trimmedName = name.trim();
		if (!trimmedName) {
			nameError = 'Enter a name for this inbound webhook endpoint.';
			valid = false;
		} else if (trimmedName.length > 120) {
			nameError = 'Endpoint name must be 120 characters or fewer.';
			valid = false;
		} else {
			nameError = null;
		}

		if (allowedTopics.length === 0) {
			topicsError = 'Select at least one allowed topic.';
			valid = false;
		} else {
			topicsError = null;
		}

		if (authMode === 'header_token') {
			authHeaderError = validateInboundAuthHeaderName(authHeaderName);
			if (authHeaderError) valid = false;
		} else {
			authHeaderError = null;
		}

		if (!isEdit && authMode === 'hmac_sha256' && !encryptionKeyConfigured) {
			submitError =
				'HMAC-SHA256 requires MIRU_ENCRYPTION_KEY (>= 32 chars) to store the signing secret encrypted at rest.';
			valid = false;
		}

		return valid;
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (submitting) return;
		submitError = null;
		if (!validateForm()) return;

		submitting = true;
		try {
			if (editingEndpoint) {
				const updated = unwrap(
					await api.PATCH('/api/v1/admin/webhooks/inbound/{id}', {
						params: { path: { id: editingEndpoint.id } },
						body: {
							name: name.trim(),
							classifierKey,
							allowedTopics,
							authHeaderName:
								editingEndpoint.authMode === 'header_token' ? authHeaderName.trim() : null,
							enabled
						}
					})
				);
				onUpdated(updated);
				onOpenChange(false);
			} else {
				const created = unwrap(
					await api.POST('/api/v1/admin/webhooks/inbound', {
						body: {
							name: name.trim(),
							classifierKey,
							allowedTopics,
							authMode,
							authHeaderName: authMode === 'header_token' ? authHeaderName.trim() : null,
							enabled
						}
					})
				);
				onCreated(created);
				onOpenChange(false);
			}
		} catch (err) {
			submitError =
				err instanceof MiruApiError
					? err.detail
					: isEdit
						? 'Failed to update inbound webhook endpoint.'
						: 'Failed to create inbound webhook endpoint.';
		} finally {
			submitting = false;
		}
	}
</script>

<Modal
	bind:open
	{onOpenChange}
	title={modalTitle}
	description={modalDescription}
	size="md"
	busy={submitting}
	onsubmit={handleSubmit}
	novalidate
	autoFocusSelector="#inbound-webhook-name"
	smoothHeight
>
	{#snippet banner()}
		{#if submitError}
			<div
				transition:modalBanner={{ duration: 200, slideY: 0 }}
				role="alert"
				class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				{submitError}
			</div>
		{/if}
	{/snippet}

	<div class="flex flex-col gap-4">
		<div class="flex flex-col gap-1">
			<label for="inbound-webhook-name" class="font-heading text-xs font-semibold text-fg-primary">
				Endpoint Name
			</label>
			<input
				id="inbound-webhook-name"
				type="text"
				required
				maxlength={120}
				placeholder="e.g. Seerr Sync Nudge or Homelab Automation"
				aria-invalid={nameError ? 'true' : undefined}
				aria-describedby={nameError ? 'inbound-webhook-name-error' : undefined}
				bind:value={name}
				oninput={() => {
					if (nameError && name.trim()) nameError = null;
				}}
				class={cn(
					'rounded-lg border bg-canvas px-3 py-2 text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
					nameError ? 'border-danger' : 'border-input-border'
				)}
			/>
			{#if nameError}
				<p id="inbound-webhook-name-error" role="alert" class="text-xs text-danger">
					{nameError}
				</p>
			{/if}
		</div>

		<div class="flex items-center justify-between gap-3 rounded-lg border border-border bg-elevated/45 px-3 py-2.5">
			<div class="min-w-0">
				<label for="inbound-webhook-enabled" class="block font-heading text-xs font-semibold text-fg-primary">
					Enabled
				</label>
				<p class="text-xs text-fg-muted text-pretty">
					Disabled endpoints reject incoming webhook calls without revealing whether the endpoint exists.
				</p>
			</div>
			<Switch id="inbound-webhook-enabled" bind:checked={enabled} size="sm" />
		</div>

		<fieldset class="flex flex-col gap-2" aria-describedby={topicsError ? 'inbound-webhook-topics-error' : undefined}>
			<legend class="font-heading text-xs font-semibold text-fg-primary">Allowed Topics</legend>
			<p class="text-xs text-fg-muted text-pretty">
				Choose which sync domains this endpoint is permitted to nudge.
			</p>
			<div class="flex flex-col gap-2 pt-0.5">
				{#each INBOUND_TOPIC_OPTIONS as topic (topic.value)}
					{@const checked = allowedTopics.includes(topic.value)}
					<label
						class="flex cursor-pointer items-start gap-2.5 rounded-lg border border-border bg-canvas px-3 py-2.5 transition-colors hover:border-border-strong"
					>
						<div class="pt-0.5">
							<Checkbox
								checked={checked}
								onCheckedChange={(next) => toggleTopic(topic.value, next)}
								aria-invalid={topicsError ? 'true' : undefined}
							/>
						</div>
						<span class="min-w-0 flex-1">
							<span class="block font-heading text-xs font-semibold text-fg-primary">
								{topic.label}
							</span>
							<span class="block text-xs text-fg-muted text-pretty">
								{topic.description}
							</span>
						</span>
					</label>
				{/each}
			</div>
			{#if topicsError}
				<p id="inbound-webhook-topics-error" role="alert" class="text-xs text-danger">
					{topicsError}
				</p>
			{/if}
		</fieldset>

		{#if isEdit && editingEndpoint}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Authentication Mode</span>
				<div class="flex flex-wrap items-center gap-2 rounded-lg border border-border bg-elevated/45 px-3 py-2 text-xs">
					<Tag tone="neutral">{formatInboundAuthBadge(editingEndpoint)}</Tag>
					<span class="text-fg-muted text-pretty">
						Authentication mode is fixed after creation. Use Rotate Secret to issue a new credential.
					</span>
				</div>
			</div>
		{:else}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Authentication Mode</span>
				<SegmentedControl
					label="Authentication mode"
					options={authModeSegments}
					value={authMode}
					onchange={(next) => {
						authMode = next;
						authHeaderError = null;
					}}
					fullWidth
					size="md"
					surface="canvas"
				/>
				<p class="text-xs text-fg-muted text-pretty">{selectedAuthModeInfo.hint}</p>
				{#if !encryptionKeyConfigured}
					<div class="flex items-start gap-2 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2 text-xs text-fg-secondary">
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
						<p class="text-pretty">
							<span class="font-heading font-semibold text-warning">HMAC-SHA256 unavailable:</span>
							set <code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) to
							enable HMAC request signing. Bearer Token and Custom Header work without it.
						</p>
					</div>
				{/if}
			</div>
		{/if}

		{#if authMode === 'header_token'}
			<div class="flex flex-col gap-1">
				<label for="inbound-webhook-header-name" class="font-heading text-xs font-semibold text-fg-primary">
					Custom Header Name
				</label>
				<input
					id="inbound-webhook-header-name"
					type="text"
					required
					maxlength={64}
					placeholder="X-Webhook-Token"
					aria-invalid={authHeaderError ? 'true' : undefined}
					aria-describedby={authHeaderError
						? 'inbound-webhook-header-error'
						: 'inbound-webhook-header-hint'}
					bind:value={authHeaderName}
					oninput={() => {
						if (authHeaderError) authHeaderError = validateInboundAuthHeaderName(authHeaderName);
					}}
					class={cn(
						'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring',
						authHeaderError ? 'border-danger' : 'border-input-border'
					)}
				/>
				{#if authHeaderError}
					<p id="inbound-webhook-header-error" role="alert" class="text-xs text-danger">
						{authHeaderError}
					</p>
				{:else}
					<p id="inbound-webhook-header-hint" class="text-xs text-fg-muted text-pretty">
						HTTP header carrying the shared secret. Reserved headers such as
						<code class="font-mono">Authorization</code> and <code class="font-mono">X-Api-Key</code>
						are not allowed.
					</p>
				{/if}
			</div>
		{/if}

		{#if showClassifierPicker}
			<div class="flex flex-col gap-1">
				<label for="inbound-webhook-classifier" class="font-heading text-xs font-semibold text-fg-primary">
					Payload Classifier
				</label>
				<Select
					id="inbound-webhook-classifier"
					ariaLabel="Payload classifier"
					size="md"
					surface="canvas"
					options={classifierOptions}
					value={classifierKey}
					onchange={(next) => (classifierKey = next)}
				/>
			</div>
		{/if}
	</div>

	{#snippet footer()}
		<Button
			type="button"
			variant="outline"
			size="sm"
			disabled={submitting}
			onclick={() => onOpenChange(false)}
		>
			Cancel
		</Button>
		<Button type="submit" variant="primary" size="sm" disabled={submitting}>
			{#if submitting}
				{isEdit ? 'Saving…' : 'Creating…'}
			{:else}
				{isEdit ? 'Save Changes' : 'Create Endpoint'}
			{/if}
		</Button>
	{/snippet}
</Modal>
