<script lang="ts">
	import { tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		CreateInboundWebhookEndpointResponse,
		InboundWebhookAuthMode,
		InboundWebhookEndpointDto,
		InboundWebhookHmacScheme,
		InboundWebhookTopic
	} from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Checkbox from '$components/ui/Checkbox.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import Select, { type SelectOption } from '$components/ui/Select.svelte';
	import type { SheetCloseReason } from '$components/ui/Sheet.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { modalBanner, prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import {
		formatInboundAuthBadge,
		formatInboundAuthModeName,
		formatInboundClassifierLabel,
		INBOUND_AUTH_MODE_OPTIONS,
		INBOUND_HMAC_SCHEME_OPTIONS,
		INBOUND_TOPIC_OPTIONS,
		validateInboundAuthHeaderName
	} from './inboundWebhookCatalog';

	type Props = {
		open: boolean;
		editingEndpoint: InboundWebhookEndpointDto | null;
		initialClassifier?: string | null;
		initialHmacScheme?: InboundWebhookHmacScheme | null;
		initialTopics?: ReadonlyArray<InboundWebhookTopic> | null;
		encryptionKeyConfigured: boolean;
		availableClassifiers: ReadonlyArray<string>;
		uncopiedSecretWebhookName?: string | null;
		onOpenIntegrations?: () => void;
		onOpenChange: (open: boolean) => void;
		onCreated: (
			created: CreateInboundWebhookEndpointResponse,
			meta?: { userSuppliedSecret?: boolean }
		) => void;
		onUpdated: (updated: InboundWebhookEndpointDto) => void;
		onCreatedCloseAutoFocus?: () => void;
	};

	let {
		open = $bindable(false),
		editingEndpoint,
		initialClassifier = null,
		initialHmacScheme = null,
		initialTopics = null,
		encryptionKeyConfigured,
		availableClassifiers,
		uncopiedSecretWebhookName = null,
		onOpenIntegrations,
		onOpenChange,
		onCreated,
		onUpdated,
		onCreatedCloseAutoFocus
	}: Props = $props();

	let name = $state('');
	let classifierKey = $state('generic');
	let allowedTopics = $state<InboundWebhookTopic[]>(['media_requests', 'reported_issues']);
	let authMode = $state<InboundWebhookAuthMode>('bearer_token');
	let hmacScheme = $state<InboundWebhookHmacScheme>('miru_v1');
	let authHeaderName = $state('X-Webhook-Token');
	let signingSecret = $state('');
	let showSigningSecret = $state(false);
	let enabled = $state(true);

	let initialSnapshot = $state('');
	let confirmDiscardOpen = $state(false);
	let lastFocusedBeforeDiscard: HTMLElement | null = null;
	let dialogContentEl = $state<HTMLDivElement | null>(null);
	let keepEditingBtnEl = $state<HTMLButtonElement | null>(null);
	let nameInputEl = $state<HTMLInputElement | null>(null);
	let headerInputEl = $state<HTMLInputElement | null>(null);
	let headerFieldEl = $state<HTMLDivElement | null>(null);
	let signingSecretInputEl = $state<HTMLInputElement | null>(null);
	let topicsFieldsetEl = $state<HTMLFieldSetElement | null>(null);
	let replaceUncopiedCheckboxEl = $state<HTMLInputElement | null>(null);

	let submitting = $state(false);
	let submitError = $state<string | null>(null);
	let nameError = $state<string | null>(null);
	let topicsError = $state<string | null>(null);
	let authHeaderError = $state<string | null>(null);
	let signingSecretError = $state<string | null>(null);
	let replaceUncopiedConfirmed = $state(false);
	let replaceUncopiedError = $state<string | null>(null);
	let wasOpen = false;
	let skipReturnFocusOnClose = false;

	const isEdit = $derived(editingEndpoint !== null);
	const hasSeerrClassifier = $derived(availableClassifiers.includes('seerr'));
	const seerrEnabled = $derived(capabilitiesStore.seerrIntegrationEnabled);
	const mediaRequestsFeatureEnabled = $derived(
		!capabilitiesStore.loaded || capabilitiesStore.mediaRequestsEnabled
	);
	const reportedIssuesFeatureEnabled = $derived(
		!capabilitiesStore.loaded || capabilitiesStore.reportedIssuesEnabled
	);
	function isTopicEnabled(topic: InboundWebhookTopic): boolean {
		if (topic === 'media_requests') return mediaRequestsFeatureEnabled;
		if (topic === 'reported_issues') return reportedIssuesFeatureEnabled;
		return true;
	}
	const visibleTopicOptions = $derived(
		INBOUND_TOPIC_OPTIONS.filter(
			(opt) =>
				isTopicEnabled(opt.value) ||
				(editingEndpoint?.allowedTopics.includes(opt.value) ?? false)
		)
	);
	const defaultCreateTopics = $derived.by<InboundWebhookTopic[]>(() => {
		const defaults: InboundWebhookTopic[] = [];
		if (mediaRequestsFeatureEnabled) defaults.push('media_requests');
		if (reportedIssuesFeatureEnabled) defaults.push('reported_issues');
		return defaults.length > 0 ? defaults : ['library_catalog'];
	});
	const needsUncopiedReplaceConfirm = $derived(!isEdit && Boolean(uncopiedSecretWebhookName));
	const modalTitle = $derived(
		editingEndpoint ? `Edit Inbound Webhook · ${editingEndpoint.name}` : 'Add Inbound Webhook'
	);
	const modalDescription = $derived.by(() => {
		if (!editingEndpoint) {
			return seerrEnabled
				? 'Create a receiver URL and one-time secret so Silo, Seerr, or custom scripts can trigger immediate syncs.'
				: 'Create a receiver URL and one-time secret so Silo or custom scripts can trigger immediate syncs.';
		}
		if (editingEndpoint.authMode === 'header_token') {
			return 'Update name, topics, custom header name, or enabled state without rotating the secret.';
		}
		return 'Update name, topics, or enabled state without rotating the secret.';
	});

	const currentSnapshot = $derived(
		JSON.stringify({
			name: name.trim(),
			classifierKey,
			allowedTopics: [...allowedTopics].sort(),
			authMode: isEdit ? authMode : 'create',
			hmacScheme: isEdit ? hmacScheme : authMode === 'hmac_sha256' ? hmacScheme : 'miru_v1',
			authHeaderName:
				authMode === 'header_token' && (isEdit || authHeaderName.trim() !== 'X-Webhook-Token')
					? authHeaderName.trim()
					: '',
			signingSecret: !isEdit && authMode === 'hmac_sha256' ? signingSecret.trim() : '',
			enabled
		})
	);
	const isDirty = $derived(initialSnapshot !== '' && currentSnapshot !== initialSnapshot);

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

	const classifierOptions = $derived.by<ReadonlyArray<SelectOption<string>>>(() => {
		const baseKeys = availableClassifiers.length > 0 ? [...availableClassifiers] : ['generic'];
		if (editingEndpoint && !baseKeys.includes(editingEndpoint.classifierKey)) {
			baseKeys.push(editingEndpoint.classifierKey);
		}
		return baseKeys.map((key) => ({
			value: key,
			label: formatInboundClassifierLabel(key)
		}));
	});

	const hmacSchemeOptions = $derived<ReadonlyArray<SelectOption<InboundWebhookHmacScheme>>>(
		INBOUND_HMAC_SCHEME_OPTIONS.map((opt) => ({
			value: opt.value,
			label: opt.label
		}))
	);

	const selectedHmacSchemeInfo = $derived(
		INBOUND_HMAC_SCHEME_OPTIONS.find((opt) => opt.value === hmacScheme) ?? INBOUND_HMAC_SCHEME_OPTIONS[0]
	);

	const showClassifierPicker = $derived(classifierOptions.length > 1);

	const authModeDescribedBy = $derived(
		!encryptionKeyConfigured
			? 'inbound-webhook-auth-hint inbound-webhook-hmac-warning'
			: 'inbound-webhook-auth-hint'
	);

	$effect(() => {
		if (open && !wasOpen) {
			wasOpen = true;
			skipReturnFocusOnClose = false;
			submitError = null;
			nameError = null;
			topicsError = null;
			authHeaderError = null;
			signingSecretError = null;
			replaceUncopiedConfirmed = false;
			replaceUncopiedError = null;
			confirmDiscardOpen = false;
			submitting = false;
			if (editingEndpoint) {
				name = editingEndpoint.name;
				classifierKey = editingEndpoint.classifierKey;
				allowedTopics = [...editingEndpoint.allowedTopics];
				authMode = editingEndpoint.authMode;
				hmacScheme = editingEndpoint.hmacScheme ?? 'miru_v1';
				authHeaderName = editingEndpoint.authHeaderName ?? 'X-Webhook-Token';
				signingSecret = '';
				showSigningSecret = false;
				enabled = editingEndpoint.enabled;
			} else {
				const requestedClassifier = initialClassifier?.trim().toLowerCase() ?? null;
				const resolvedClassifier =
					requestedClassifier && availableClassifiers.includes(requestedClassifier)
						? requestedClassifier
						: availableClassifiers.includes('generic')
							? 'generic'
							: (availableClassifiers[0] ?? 'generic');
				const isSiloPreset = resolvedClassifier === 'silo';
				const filteredInitialTopics =
					initialTopics?.filter((topic) => isTopicEnabled(topic)) ?? [];
				name = '';
				classifierKey = resolvedClassifier;
				allowedTopics =
					filteredInitialTopics.length > 0 ? filteredInitialTopics : [...defaultCreateTopics];
				authMode = isSiloPreset && encryptionKeyConfigured ? 'hmac_sha256' : 'bearer_token';
				hmacScheme = initialHmacScheme ?? (isSiloPreset ? 'silo_v1' : 'miru_v1');
				authHeaderName = 'X-Webhook-Token';
				signingSecret = '';
				showSigningSecret = false;
				enabled = true;
			}
			initialSnapshot = JSON.stringify({
				name: name.trim(),
				classifierKey,
				allowedTopics: [...allowedTopics].sort(),
				authMode: editingEndpoint ? authMode : 'create',
				hmacScheme: editingEndpoint ? hmacScheme : authMode === 'hmac_sha256' ? hmacScheme : 'miru_v1',
				authHeaderName:
					authMode === 'header_token' &&
					(Boolean(editingEndpoint) || authHeaderName.trim() !== 'X-Webhook-Token')
						? authHeaderName.trim()
						: '',
				signingSecret: '',
				enabled
			});
		} else if (!open && wasOpen) {
			wasOpen = false;
			confirmDiscardOpen = false;
		}
	});

	$effect(() => {
		if (!isDirty && confirmDiscardOpen) {
			confirmDiscardOpen = false;
		}
	});

	// If the Create modal opened before capabilities resolved, reconcile away any topics that
	// turned out to be disabled by server config so submit cannot wedge on hidden 409 topics.
	$effect(() => {
		if (!open || isEdit || !capabilitiesStore.loaded) return;
		const filtered = allowedTopics.filter((topic) => isTopicEnabled(topic));
		if (filtered.length !== allowedTopics.length) {
			const nextTopics = filtered.length > 0 ? filtered : [...defaultCreateTopics];
			const wasClean = !isDirty;
			allowedTopics = nextTopics;
			if (wasClean) {
				initialSnapshot = JSON.stringify({
					name: name.trim(),
					classifierKey,
					allowedTopics: [...nextTopics].sort(),
					authMode: 'create',
					hmacScheme: authMode === 'hmac_sha256' ? hmacScheme : 'miru_v1',
					authHeaderName:
						authMode === 'header_token' && authHeaderName.trim() !== 'X-Webhook-Token'
							? authHeaderName.trim()
							: '',
					signingSecret: '',
					enabled
				});
			}
		}
	});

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

	function handleBeforeClose(reason: SheetCloseReason): boolean {
		if (submitting) return false;
		if (reason === 'escape' && confirmDiscardOpen) {
			void dismissDiscardConfirm();
			return false;
		}
		if (reason === 'outside' && confirmDiscardOpen) {
			keepEditingBtnEl?.focus();
			return false;
		}
		if (isDirty) {
			void openDiscardConfirm();
			return false;
		}
		confirmDiscardOpen = false;
		return true;
	}

	function requestClose() {
		if (submitting) return;
		if (isDirty) {
			void openDiscardConfirm();
			return;
		}
		confirmDiscardOpen = false;
		onOpenChange(false);
	}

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

	function focusFirstInvalid(firstInvalid: 'name' | 'topics' | 'header' | 'signingSecret' | null) {
		const target =
			firstInvalid === 'name'
				? nameInputEl
				: firstInvalid === 'topics'
					? topicsFieldsetEl?.querySelector<HTMLElement>('button[role="checkbox"], input[type="checkbox"]') ??
						null
					: firstInvalid === 'header'
						? headerInputEl
						: firstInvalid === 'signingSecret'
							? signingSecretInputEl
							: null;
		if (!target) return;
		target.focus();
		const scrollTarget = firstInvalid === 'header' ? (headerFieldEl ?? target) : target;
		if (typeof scrollTarget.scrollIntoView === 'function') {
			scrollTarget.scrollIntoView({ block: 'nearest' });
		}
	}

	function validateForm(): boolean {
		let firstInvalid: 'name' | 'topics' | 'header' | 'signingSecret' | null = null;
		const trimmedName = name.trim();
		if (!trimmedName) {
			nameError = 'Enter a name for this inbound webhook.';
			firstInvalid ??= 'name';
		} else if (trimmedName.length > 120) {
			nameError = 'Webhook name must be 120 characters or fewer.';
			firstInvalid ??= 'name';
		} else {
			nameError = null;
		}

		if (allowedTopics.length === 0) {
			topicsError = 'Select at least one allowed topic.';
			firstInvalid ??= 'topics';
		} else {
			topicsError = null;
		}

		if (authMode === 'header_token') {
			authHeaderError = validateInboundAuthHeaderName(authHeaderName);
			if (authHeaderError) firstInvalid ??= 'header';
		} else {
			authHeaderError = null;
		}

		if (!isEdit && authMode === 'hmac_sha256') {
			if (!encryptionKeyConfigured) {
				submitError =
					'HMAC-SHA256 requires MIRU_ENCRYPTION_KEY (>= 32 chars) to store the signing secret encrypted at rest.';
				if (firstInvalid !== null) focusFirstInvalid(firstInvalid);
				return false;
			}
			const trimmedSecret = signingSecret.trim();
			if (trimmedSecret.length > 0 && (trimmedSecret.length < 16 || trimmedSecret.length > 512 || /\s/.test(trimmedSecret))) {
				signingSecretError = 'Signing secret must be 16–512 characters with no spaces.';
				firstInvalid ??= 'signingSecret';
			} else {
				signingSecretError = null;
			}
		} else {
			signingSecretError = null;
		}

		if (firstInvalid !== null) {
			focusFirstInvalid(firstInvalid);
			return false;
		}
		return true;
	}

	async function handleSubmit(e: SubmitEvent) {
		e.preventDefault();
		if (submitting || (isEdit && !isDirty)) return;
		if (needsUncopiedReplaceConfirm && !replaceUncopiedConfirmed) {
			replaceUncopiedError = `Confirm replacing the uncopied secret for “${uncopiedSecretWebhookName}” before creating another webhook.`;
			await tick();
			replaceUncopiedCheckboxEl?.focus();
			if (replaceUncopiedCheckboxEl && typeof replaceUncopiedCheckboxEl.scrollIntoView === 'function') {
				replaceUncopiedCheckboxEl.scrollIntoView({ block: 'nearest' });
			}
			return;
		}
		replaceUncopiedError = null;
		confirmDiscardOpen = false;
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
				confirmDiscardOpen = false;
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
							hmacScheme: authMode === 'hmac_sha256' ? hmacScheme : 'miru_v1',
							authHeaderName: authMode === 'header_token' ? authHeaderName.trim() : null,
							...(authMode === 'hmac_sha256' && signingSecret.trim().length > 0
								? { signingSecret: signingSecret.trim() }
								: {}),
							enabled
						}
					})
				);
				confirmDiscardOpen = false;
				skipReturnFocusOnClose = true;
				onCreated(created, {
					userSuppliedSecret: authMode === 'hmac_sha256' && signingSecret.trim().length > 0
				});
				onOpenChange(false);
			}
		} catch (err) {
			submitError =
				err instanceof MiruApiError
					? err.detail
					: isEdit
						? 'Could not update inbound webhook.'
						: 'Could not create inbound webhook.';
		} finally {
			submitting = false;
		}
	}
</script>

<Modal
	bind:open
	bind:contentRef={dialogContentEl}
	{onOpenChange}
	onBeforeClose={handleBeforeClose}
	title={modalTitle}
	titleClass="line-clamp-2 break-words text-balance"
	description={modalDescription}
	size="md"
	busy={submitting}
	onsubmit={handleSubmit}
	onCloseAutoFocus={(e) => {
		if (skipReturnFocusOnClose) {
			e.preventDefault();
			onCreatedCloseAutoFocus?.();
		}
	}}
	novalidate
	autoFocusSelector="#inbound-webhook-name"
	smoothHeight
>
	{#snippet banner()}
		{#if confirmDiscardOpen}
			<div
				transition:modalBanner={{ duration: 180, slideY: 0 }}
				role="alert"
				class="flex flex-col gap-2.5 border-b border-border bg-warning-soft px-4 py-2.5 text-xs sm:flex-row sm:items-center sm:justify-between"
			>
				<div class="flex items-start gap-2 text-fg-secondary">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<p class="text-pretty">
						{#if isEdit}
							<span class="font-heading font-semibold text-warning">Discard unsaved changes?</span>
							Your edits to this inbound webhook won’t be saved.
						{:else}
							<span class="font-heading font-semibold text-warning">Discard new webhook?</span>
							This draft inbound webhook won’t be created.
						{/if}
					</p>
				</div>
				<div class="flex shrink-0 items-center gap-1.5">
					<Button
						bind:ref={keepEditingBtnEl}
						type="button"
						variant="outline"
						size="sm"
						onclick={() => void dismissDiscardConfirm()}
						class="min-h-11 bg-surface sm:min-h-8"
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
						class="min-h-11 sm:min-h-8"
					>
						Discard
					</Button>
				</div>
			</div>
		{/if}
		{#if needsUncopiedReplaceConfirm && uncopiedSecretWebhookName}
			<div
				transition:modalBanner={{ duration: 180, slideY: 0 }}
				role="note"
				class="flex flex-col gap-2 border-b border-border bg-warning-soft px-4 py-2.5 text-xs"
			>
				<div class="flex items-start gap-2 text-fg-secondary">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<p class="text-pretty">
						<span class="font-heading font-semibold text-warning">
							Uncopied secret for “{uncopiedSecretWebhookName}” is still open.
						</span>
						Creating another webhook replaces the secret banner and permanently clears it.
					</p>
				</div>
				<label
					class="flex min-h-11 cursor-pointer items-center gap-2.5 py-1 pl-6 font-heading font-semibold text-fg-primary sm:min-h-7 sm:py-0"
				>
					<Checkbox
						bind:ref={replaceUncopiedCheckboxEl}
						checked={replaceUncopiedConfirmed}
						aria-invalid={replaceUncopiedError ? 'true' : undefined}
						aria-describedby={replaceUncopiedError ? 'inbound-webhook-replace-uncopied-error' : undefined}
						onCheckedChange={(next) => {
							replaceUncopiedConfirmed = next;
							if (next) replaceUncopiedError = null;
						}}
					/>
					<span>Replace uncopied secret for “{uncopiedSecretWebhookName}”</span>
				</label>
				{#if replaceUncopiedError}
					<p
						id="inbound-webhook-replace-uncopied-error"
						role="alert"
						class="ml-6 rounded-md bg-danger-soft px-2.5 py-1.5 text-xs text-danger"
					>
						{replaceUncopiedError}
					</p>
				{/if}
			</div>
		{/if}
		{#if submitError}
			<div
				transition:modalBanner={{ duration: 200, slideY: 0 }}
				role="alert"
				class="border-b border-border bg-danger-soft px-4 py-2.5 text-xs text-danger"
			>
				{submitError}
			</div>
		{/if}
		{#if isEdit && editingEndpoint?.externalWebhookId}
			<div
				role="note"
				data-testid="inbound-webhook-edit-autoconfig-warning"
				class="flex flex-col gap-2 border-b border-border bg-warning-soft px-4 py-2.5 text-xs text-fg-secondary sm:flex-row sm:items-center sm:justify-between"
			>
				<div class="flex min-w-0 items-start gap-2">
					<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
					<p class="min-w-0 text-pretty">
						<span class="font-heading font-semibold text-warning">Managed by Integrations:</span>
						edits here only update Miru’s local receiver and won’t update the remote server. Edit it in Admin → Integrations instead.
					</p>
				</div>
				{#if onOpenIntegrations}
					<Button
						type="button"
						variant="outline"
						size="sm"
						onclick={() => {
							onOpenChange(false);
							onOpenIntegrations();
						}}
						class="min-h-11 shrink-0 self-start bg-surface sm:min-h-7 sm:self-auto"
					>
						Open Integrations
					</Button>
				{/if}
			</div>
		{/if}
	{/snippet}

	<div class="flex flex-col gap-4">
		<div class="flex flex-col gap-1">
			<label for="inbound-webhook-name" class="font-heading text-xs font-semibold text-fg-primary">
				Webhook Name
			</label>
			<input
				bind:this={nameInputEl}
				id="inbound-webhook-name"
				type="text"
				required
				maxlength={120}
				placeholder={seerrEnabled
					? 'e.g. Seerr Sync or Homelab Automation'
					: 'e.g. Silo Sync or Homelab Automation'}
				aria-invalid={nameError ? 'true' : undefined}
				aria-describedby={nameError ? 'inbound-webhook-name-error' : undefined}
				bind:value={name}
				oninput={() => {
					if (nameError && name.trim()) nameError = null;
				}}
				class={cn(
					'min-h-11 rounded-lg border bg-canvas px-3 py-2 text-base text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:min-h-9 sm:text-sm',
					nameError ? 'border-danger' : 'border-input-border'
				)}
			/>
			{#if nameError}
				<p id="inbound-webhook-name-error" role="alert" class="text-xs text-danger">
					{nameError}
				</p>
			{/if}
		</div>

		<div class="flex items-center justify-between gap-3 rounded-lg bg-elevated/60 px-3.5 py-3">
			<div class="min-w-0">
				<label for="inbound-webhook-enabled" class="block cursor-pointer font-heading text-xs font-semibold text-fg-primary">
					Enabled
				</label>
				<p id="inbound-webhook-enabled-desc" class="mt-0.5 text-xs text-fg-muted text-pretty">
					When off, incoming requests are rejected with HTTP 401.
				</p>
			</div>
			<Switch
				id="inbound-webhook-enabled"
				bind:checked={enabled}
				size="sm"
				aria-describedby="inbound-webhook-enabled-desc"
			/>
		</div>

		<fieldset
			bind:this={topicsFieldsetEl}
			class="flex flex-col gap-2"
			aria-describedby={topicsError ? 'inbound-webhook-topics-error' : undefined}
		>
			<legend class="font-heading text-xs font-semibold text-fg-primary">Allowed Topics</legend>
			<p class="text-xs text-fg-muted text-pretty">
				Choose which sync domains this webhook is allowed to trigger.
			</p>
			<div class="flex flex-col gap-2 pt-0.5">
				{#each visibleTopicOptions as topic (topic.value)}
					{@const checked = allowedTopics.includes(topic.value)}
					<label
						class={cn(
							'flex cursor-pointer items-start gap-2.5 rounded-lg bg-elevated/60 px-3.5 py-3 transition-colors hover:bg-elevated',
							topicsError && 'ring-1 ring-danger'
						)}
					>
						<div class="pt-0.5">
							<Checkbox
								{checked}
								onCheckedChange={(next) => toggleTopic(topic.value, next)}
								aria-invalid={topicsError ? 'true' : undefined}
							/>
						</div>
						<span class="min-w-0 flex-1">
							<span class="block font-heading text-xs font-semibold text-fg-primary">
								{topic.label}
							</span>
							<span class="mt-0.5 block text-xs text-fg-muted text-pretty">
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

		{#if showClassifierPicker}
			<div class="flex flex-col gap-1">
				<label for="inbound-webhook-classifier" class="font-heading text-xs font-semibold text-fg-primary">
					Payload Classifier
				</label>
				<Select
					id="inbound-webhook-classifier"
					ariaLabel="Payload classifier"
					ariaDescribedby="inbound-webhook-classifier-hint"
					size="md"
					surface="canvas"
					mobileTouchTarget
					options={classifierOptions}
					value={classifierKey}
					onchange={(next) => {
						classifierKey = next;
						if (!isEdit && next === 'silo' && authMode === 'hmac_sha256') {
							hmacScheme = 'silo_v1';
						}
					}}
				/>
				<p id="inbound-webhook-classifier-hint" class="text-xs text-fg-muted text-pretty">
					{#if hasSeerrClassifier}
						Tells Miru how to parse incoming payloads. Choose Seerr for Seerr webhooks, Silo for Silo webhooks or the Miru Companion plugin, or Generic for custom scripts.
					{:else}
						Tells Miru how to parse incoming payloads. Choose Silo for Silo webhooks or the Miru Companion plugin, or Generic for custom scripts.
					{/if}
				</p>
			</div>
		{/if}

		{#if isEdit && editingEndpoint}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Authentication Mode</span>
				<div class="flex flex-wrap items-center gap-2 rounded-lg bg-elevated/60 px-3.5 py-2.5 text-xs">
					<Tag tone="neutral">{formatInboundAuthBadge(editingEndpoint)}</Tag>
					<span class="text-fg-muted text-pretty">
						Authentication mode ({formatInboundAuthModeName(editingEndpoint.authMode)}) is fixed after creation. Use Rotate Secret to issue a new credential.
					</span>
				</div>
				{#if editingEndpoint.authMode === 'hmac_sha256' && !encryptionKeyConfigured}
					<div
						role="note"
						class="flex items-start gap-2 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2 text-xs text-fg-secondary"
					>
						<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" aria-hidden="true" />
						<p class="text-pretty">
							<span class="font-heading font-semibold text-warning">MIRU_ENCRYPTION_KEY missing:</span>
							incoming HMAC-SHA256 deliveries return HTTP 401 and secret rotation is blocked until
							<code class="font-mono text-fg-primary">MIRU_ENCRYPTION_KEY</code> (&ge; 32 chars) is configured.
						</p>
					</div>
				{/if}
			</div>
		{:else}
			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Authentication Mode</span>
				<SegmentedControl
					label="Authentication mode"
					ariaDescribedby={authModeDescribedBy}
					options={authModeSegments}
					value={authMode}
					onchange={(next) => {
						authMode = next;
						authHeaderError = null;
						if (!isEdit && next === 'hmac_sha256' && classifierKey === 'silo') {
							hmacScheme = 'silo_v1';
						}
						if (next === 'header_token') {
							const scrollHeaderFieldIntoView = () => {
								if (authMode !== 'header_token' || !headerFieldEl?.isConnected) return;
								if (typeof headerFieldEl.scrollIntoView === 'function') {
									headerFieldEl.scrollIntoView({
										block: 'nearest',
										behavior: prefersReducedMotion() ? 'auto' : 'smooth'
									});
								}
							};
							void tick().then(() => {
								if (typeof requestAnimationFrame === 'function') {
									requestAnimationFrame(scrollHeaderFieldIntoView);
								} else {
									scrollHeaderFieldIntoView();
								}
							});
						}
					}}
					fullWidth
					mobileTouchTarget
					size="md"
					surface="canvas"
				/>
				<p id="inbound-webhook-auth-hint" class="text-xs text-fg-muted text-pretty">
					{#each selectedAuthModeInfo.hintParts as part, idx (`${idx}:${part.code ? 'c' : 't'}`)}{#if part.code}<code
							class="font-mono text-fg-primary">{part.text}</code
						>{:else}{part.text}{/if}{/each}
				</p>
				{#if !encryptionKeyConfigured}
					<div
						id="inbound-webhook-hmac-warning"
						class="flex items-start gap-2 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2 text-xs text-fg-secondary"
					>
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
			<div bind:this={headerFieldEl} class="flex scroll-mb-6 flex-col gap-1">
				<label for="inbound-webhook-header-name" class="font-heading text-xs font-semibold text-fg-primary">
					Custom Header Name
				</label>
				<input
					bind:this={headerInputEl}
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
						'min-h-11 rounded-lg border bg-canvas px-3 py-2 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:min-h-9 sm:text-sm',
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

		{#if !isEdit && authMode === 'hmac_sha256' && encryptionKeyConfigured}
			<div class="flex flex-col gap-3 rounded-lg bg-elevated/45 p-3">
				<div class="flex flex-col gap-1">
					<label for="inbound-webhook-hmac-scheme" class="font-heading text-xs font-semibold text-fg-primary">
						HMAC Signature Format
					</label>
					<Select
						id="inbound-webhook-hmac-scheme"
						ariaLabel="HMAC signature format"
						ariaDescribedby="inbound-webhook-hmac-scheme-hint"
						size="md"
						surface="canvas"
						mobileTouchTarget
						options={hmacSchemeOptions}
						value={hmacScheme}
						onchange={(next) => (hmacScheme = next)}
					/>
					<p id="inbound-webhook-hmac-scheme-hint" class="text-xs text-fg-muted text-pretty">
						{selectedHmacSchemeInfo.hint}
					</p>
				</div>

				<div class="flex flex-col gap-1">
					<label for="inbound-webhook-signing-secret" class="font-heading text-xs font-semibold text-fg-primary">
						Signing Secret <span class="font-normal text-fg-muted">(optional)</span>
					</label>
					<div class="relative">
						<input
							bind:this={signingSecretInputEl}
							id="inbound-webhook-signing-secret"
							type={showSigningSecret ? 'text' : 'password'}
							autocomplete="new-password"
							maxlength={512}
							placeholder="Leave blank to auto-generate, or paste a shared secret"
							aria-invalid={signingSecretError ? 'true' : undefined}
							aria-describedby={signingSecretError
								? 'inbound-webhook-signing-secret-error'
								: 'inbound-webhook-signing-secret-hint'}
							bind:value={signingSecret}
							oninput={() => {
								if (signingSecretError) signingSecretError = null;
							}}
							class={cn(
								'min-h-11 w-full rounded-lg border bg-canvas py-2 pr-11 pl-3 font-mono text-base text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring sm:min-h-9 sm:text-sm',
								signingSecretError ? 'border-danger' : 'border-input-border'
							)}
						/>
						<button
							type="button"
							aria-label={showSigningSecret ? 'Hide signing secret' : 'Show signing secret'}
							aria-pressed={showSigningSecret}
							onclick={() => (showSigningSecret = !showSigningSecret)}
							class="absolute top-1/2 right-1.5 inline-flex h-8 w-8 -translate-y-1/2 cursor-pointer items-center justify-center rounded-md text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						>
							<span aria-hidden="true" class="miru-icon-swap h-4 w-4">
								<span class="miru-icon-swap-layer" data-active={showSigningSecret ? 'true' : 'false'}>
									<EyeOff class="h-4 w-4" />
								</span>
								<span class="miru-icon-swap-layer" data-active={!showSigningSecret ? 'true' : 'false'}>
									<Eye class="h-4 w-4" />
								</span>
							</span>
						</button>
					</div>
					{#if signingSecretError}
						<p id="inbound-webhook-signing-secret-error" role="alert" class="text-xs text-danger">
							{signingSecretError}
						</p>
					{:else}
						<p id="inbound-webhook-signing-secret-hint" class="text-xs text-fg-muted text-pretty">
							Leave blank for Miru Companion or custom scripts (Miru generates a secret for you). Paste a secret only when pairing with a server that creates its own.
						</p>
					{/if}
				</div>
			</div>
		{/if}
	</div>

	{#snippet footer()}
		<Button
			type="button"
			variant="outline"
			size="sm"
			disabled={submitting}
			onclick={requestClose}
			class="min-h-11 sm:min-h-8"
		>
			Cancel
		</Button>
		<Button
			type="submit"
			variant="primary"
			size="sm"
			disabled={submitting || (isEdit && !isDirty)}
			class="min-h-11 sm:min-h-8"
		>
			{#if submitting}
				{isEdit ? 'Saving…' : 'Creating…'}
			{:else}
				{isEdit ? 'Save Changes' : 'Create Webhook'}
			{/if}
		</Button>
	{/snippet}
</Modal>
