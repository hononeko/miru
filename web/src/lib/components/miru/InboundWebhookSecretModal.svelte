<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import type { InboundWebhookEndpointDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import Modal from '$components/ui/Modal.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { cn } from '$lib/utils';
	import {
		buildInboundAuthUsageHint,
		composeInboundReceiverUrl,
		formatInboundAuthBadge
	} from './inboundWebhookCatalog';

	type Props = {
		open: boolean;
		endpoint: InboundWebhookEndpointDto | null;
		secret: string | null;
		mode: 'created' | 'rotated';
		onClose: () => void;
		onOpenChangeComplete?: (open: boolean) => void;
	};

	let { open, endpoint, secret, mode, onClose, onOpenChangeComplete }: Props = $props();

	let copiedField = $state<'url' | 'secret' | 'command' | null>(null);
	let copyFeedback = $state('');
	let copyError = $state<string | null>(null);
	let repeatToggle = false;
	let feedbackTimer: ReturnType<typeof setTimeout> | null = null;

	const receiverUrl = $derived(endpoint ? composeInboundReceiverUrl(endpoint.receiverPath) : '');
	const usageHint = $derived(
		endpoint && secret ? buildInboundAuthUsageHint(endpoint, secret, receiverUrl) : null
	);

	function clearFeedbackTimer() {
		if (feedbackTimer !== null) {
			clearTimeout(feedbackTimer);
			feedbackTimer = null;
		}
	}

	function handleOpenChange(next: boolean) {
		if (!next) {
			clearFeedbackTimer();
			copiedField = null;
			copyFeedback = '';
			copyError = null;
			onClose();
		}
	}

	async function copyValue(field: 'url' | 'secret' | 'command', value: string, label: string) {
		if (!value) return;
		clearFeedbackTimer();
		copyError = null;
		try {
			if (!navigator.clipboard?.writeText) {
				throw new Error('Clipboard API unavailable');
			}
			await navigator.clipboard.writeText(value);
			repeatToggle = !repeatToggle;
			copiedField = field;
			// Trailing non-breaking space toggles string equality so VoiceOver re-announces repeated copies.
			copyFeedback = `${label} copied to clipboard.${repeatToggle ? '' : '\u00A0'}`;
			feedbackTimer = setTimeout(() => {
				copiedField = null;
				copyFeedback = '';
				feedbackTimer = null;
			}, 2500);
		} catch {
			copiedField = null;
			copyFeedback = '';
			copyError = `Could not copy ${label.toLowerCase()} automatically — select and copy it manually.`;
		}
	}

	onDestroy(() => {
		clearFeedbackTimer();
	});
</script>

<Modal
	{open}
	onOpenChange={handleOpenChange}
	{onOpenChangeComplete}
	title={mode === 'rotated' ? 'Inbound Webhook Secret Rotated' : 'Inbound Webhook Ready'}
	description={endpoint
		? `Configure '${endpoint.name}' using the receiver URL and one-time secret below.`
		: undefined}
	size="md"
>
	{#if endpoint && secret}
		<div class="flex flex-col gap-4">
			<div
				role="alert"
				class="flex items-start gap-2.5 rounded-lg border border-warning/35 bg-warning-soft px-3 py-2.5 text-xs text-fg-secondary"
			>
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<div class="min-w-0">
					<p class="font-heading font-semibold text-warning text-pretty">
						Copy this secret now — it won&rsquo;t be shown again
					</p>
					<p class="mt-0.5 text-pretty">
						{mode === 'rotated'
							? 'The previous secret is revoked immediately across all nodes.'
							: 'If you lose this secret later, rotate the endpoint to generate a replacement.'}
					</p>
				</div>
			</div>

			<div class="flex flex-col gap-1.5">
				<div class="flex items-center justify-between gap-2">
					<span class="font-heading text-xs font-semibold text-fg-primary">Receiver URL</span>
					<Tag tone="neutral">{formatInboundAuthBadge(endpoint)}</Tag>
				</div>
				<div class="flex items-center gap-2 rounded-lg border border-border bg-canvas px-3 py-2">
					<code
						data-testid="inbound-secret-modal-url"
						class="min-w-0 flex-1 select-all break-all font-mono text-xs text-fg-primary"
					>
						{receiverUrl}
					</code>
					<Button
						type="button"
						variant="outline"
						size="sm"
						aria-label="Copy receiver URL"
						onclick={() => void copyValue('url', receiverUrl, 'Receiver URL')}
						class="shrink-0"
					>
						{#if copiedField === 'url'}
							<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
							<span>Copied</span>
						{:else}
							<Copy class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Copy</span>
						{/if}
					</Button>
				</div>
			</div>

			<div class="flex flex-col gap-1.5">
				<span class="font-heading text-xs font-semibold text-fg-primary">Webhook Secret</span>
				<div class="flex items-center gap-2 rounded-lg border border-success/35 bg-success-soft/55 px-3 py-2">
					<code
						data-testid="inbound-secret-modal-secret"
						class="min-w-0 flex-1 select-all break-all font-mono text-xs font-semibold text-fg-primary"
					>
						{secret}
					</code>
					<Button
						type="button"
						variant="outline"
						size="sm"
						aria-label="Copy webhook secret"
						onclick={() => void copyValue('secret', secret, 'Webhook secret')}
						class="shrink-0"
					>
						{#if copiedField === 'secret'}
							<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
							<span>Copied</span>
						{:else}
							<Copy class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Copy</span>
						{/if}
					</Button>
				</div>
			</div>

			{#if usageHint}
				<div class="flex flex-col gap-1.5">
					<div class="flex items-center justify-between gap-2">
						<span class="font-heading text-xs font-semibold text-fg-primary">
							Verify Connectivity (<code class="font-mono">X-Miru-Test: true</code>)
						</span>
						<Button
							type="button"
							variant="ghost"
							size="sm"
							aria-label="Copy test curl command"
							onclick={() => void copyValue('command', usageHint.testCommand, 'Test command')}
						>
							{#if copiedField === 'command'}
								<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
								<span>Copied</span>
							{:else}
								<Copy class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Copy snippet</span>
							{/if}
						</Button>
					</div>
					<p class="text-xs text-fg-muted text-pretty">{usageHint.summary}</p>
					<pre
						class="overflow-x-auto rounded-lg border border-border bg-canvas px-3 py-2 font-mono text-xs text-fg-secondary"
					><code>{usageHint.testCommand}</code></pre>
				</div>
			{/if}

			<div class="min-h-4 text-xs">
				<span
					role="status"
					aria-live="polite"
					class={cn(
						'text-success transition-opacity duration-150 motion-reduce:transition-none',
						!copyFeedback && 'opacity-0'
					)}
				>
					{copyFeedback}
				</span>
				{#if copyError}
					<p role="alert" class="text-danger">{copyError}</p>
				{/if}
			</div>
		</div>
	{/if}

	{#snippet footer()}
		<div></div>
		<Button type="button" variant="primary" size="sm" onclick={() => handleOpenChange(false)}>
			Done
		</Button>
	{/snippet}
</Modal>
