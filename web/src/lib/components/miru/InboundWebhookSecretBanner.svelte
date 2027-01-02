<script lang="ts">
	import { onDestroy, onMount, tick } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import ChevronDown from '@lucide/svelte/icons/chevron-down';
	import Copy from '@lucide/svelte/icons/copy';
	import Terminal from '@lucide/svelte/icons/terminal';
	import X from '@lucide/svelte/icons/x';
	import type { InboundWebhookEndpointDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import OverlayScrollbar from '$components/ui/OverlayScrollbar.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { createClipboardFeedback } from '$lib/clipboard.svelte';
	import { modalBanner, prefersReducedMotion } from '$lib/motion';
	import { cn } from '$lib/utils';
	import {
		buildInboundAuthSetupCueParts,
		buildInboundAuthUsageHint,
		composeInboundReceiverUrl,
		formatInboundAuthBadge
	} from './inboundWebhookCatalog';

	type CopyTarget = 'url' | 'endpointId' | 'secret' | 'bearer' | 'command';

	type Props = {
		endpoint: InboundWebhookEndpointDto;
		secret: string;
		mode: 'created' | 'rotated';
		userSuppliedSecret?: boolean;
		onDismiss: () => void;
		onCopiedSecretChange?: (copied: boolean) => void;
	};

	let {
		endpoint,
		secret,
		mode,
		userSuppliedSecret = false,
		onDismiss,
		onCopiedSecretChange
	}: Props = $props();

	const clipboard = createClipboardFeedback<CopyTarget>();

	let hasCopiedSecret = $state(false);
	let confirmDismissUncopied = $state(false);
	let curlExpanded = $state(false);
	let bannerEl = $state<HTMLDivElement | null>(null);
	let preEl = $state<HTMLPreElement | null>(null);
	let copySecretBtnEl = $state<HTMLButtonElement | null>(null);
	let dismissBtnEl = $state<HTMLButtonElement | null>(null);
	let keepOpenBtnEl = $state<HTMLButtonElement | null>(null);

	const receiverUrl = $derived(
		composeInboundReceiverUrl(endpoint.receiverPath, endpoint.receiverBaseUrl ?? undefined)
	);
	const setupCueParts = $derived(buildInboundAuthSetupCueParts(endpoint));
	const usageHint = $derived(buildInboundAuthUsageHint(endpoint, secret, receiverUrl));
	const bearerHeaderValue = $derived(`Bearer ${secret}`);
	const isCompanionPluginCompatibleSiloEndpoint = $derived(
		endpoint.classifierKey.trim().toLowerCase() === 'silo' &&
			(endpoint.authMode === 'bearer_token' ||
				(endpoint.authMode === 'hmac_sha256' && endpoint.hmacScheme !== 'silo_v1'))
	);
	const arrivalAnnouncement = $derived(
		mode === 'rotated'
			? `Webhook secret rotated for ${endpoint.name}. Copy the new one-time secret now.`
			: userSuppliedSecret
				? `Inbound webhook ${endpoint.name} created with your signing secret.`
				: `Inbound webhook ${endpoint.name} created. Copy the one-time secret now.`
	);

	export function focusPrimary() {
		const revealAndFocus = () => {
			if (bannerEl && bannerEl.isConnected && typeof bannerEl.scrollIntoView === 'function') {
				bannerEl.scrollIntoView({
					block: 'start',
					behavior: prefersReducedMotion() ? 'auto' : 'smooth'
				});
			}
			if (copySecretBtnEl && copySecretBtnEl.isConnected) {
				copySecretBtnEl.focus({ preventScroll: true });
			}
		};
		void tick().then(() => {
			revealAndFocus();
			if (typeof requestAnimationFrame === 'function') {
				requestAnimationFrame(() => {
					if (bannerEl && bannerEl.isConnected && typeof bannerEl.scrollIntoView === 'function') {
						bannerEl.scrollIntoView({
							block: 'start',
							behavior: prefersReducedMotion() ? 'auto' : 'smooth'
						});
					}
				});
			}
		});
	}

	onMount(() => {
		focusPrimary();
	});

	async function copyField(target: CopyTarget, value: string, label: string) {
		const ok = await clipboard.copy(
			target,
			value,
			`${label} copied to clipboard.`,
			`Could not copy ${label.toLowerCase()} automatically — select and copy it manually.`
		);
		if (ok && (target === 'secret' || target === 'bearer' || target === 'command')) {
			hasCopiedSecret = true;
			confirmDismissUncopied = false;
			onCopiedSecretChange?.(true);
		}
	}

	async function requestDismiss() {
		if (!userSuppliedSecret && !hasCopiedSecret && !confirmDismissUncopied) {
			confirmDismissUncopied = true;
			await tick();
			keepOpenBtnEl?.focus();
			return;
		}
		clipboard.clear();
		onDismiss();
	}

	async function keepBannerOpen() {
		confirmDismissUncopied = false;
		await tick();
		if (dismissBtnEl && dismissBtnEl.isConnected) {
			dismissBtnEl.focus();
		} else {
			copySecretBtnEl?.focus();
		}
	}

	function confirmDismissAnyway() {
		clipboard.clear();
		onDismiss();
	}

	onDestroy(() => {
		clipboard.dispose();
	});
</script>

<div
	bind:this={bannerEl}
	role="region"
	aria-label={mode === 'rotated'
		? `Rotated one-time secret for ${endpoint.name}`
		: `One-time secret for ${endpoint.name}`}
	transition:modalBanner={{ duration: 220, slideY: 0 }}
	data-testid="inbound-secret-banner"
	class="flex scroll-mt-32 flex-col gap-3.5 border-b border-border bg-success-soft px-4 py-4 md:scroll-mt-16"
>
	<span role="status" aria-live="polite" class="sr-only">
		{arrivalAnnouncement}
	</span>

	<div class="flex items-start justify-between gap-2 sm:gap-6">
		<div class="min-w-0 flex-1">
			<div class="flex flex-wrap items-center gap-2">
				<p class="font-heading text-xs font-semibold text-success text-pretty">
					{mode === 'rotated'
						? `Webhook secret rotated for “${endpoint.name}” — copy it now, it won’t be shown again`
						: userSuppliedSecret
							? `Inbound webhook “${endpoint.name}” created with your signing secret`
							: `Inbound webhook “${endpoint.name}” created — copy the secret now, it won’t be shown again`}
				</p>
				<Tag tone="neutral">{formatInboundAuthBadge(endpoint)}</Tag>
			</div>
			<p class="mt-0.5 text-xs text-fg-secondary text-pretty">
				{mode === 'rotated'
					? 'The previous secret is revoked immediately across all nodes.'
					: 'Keep this banner open while pasting values into your other tab — it stays until you dismiss it.'}
			</p>
		</div>

		<Button
			bind:ref={dismissBtnEl}
			type="button"
			variant="ghost"
			size="sm"
			aria-label="Dismiss secret banner"
			onclick={() => void requestDismiss()}
			class="-mt-1 -mr-1 min-h-11 min-w-11 shrink-0 sm:mt-0 sm:mr-0 sm:min-h-8 sm:min-w-0"
		>
			<X class="h-3.5 w-3.5" aria-hidden="true" />
			<span class="hidden sm:inline">Dismiss</span>
		</Button>
	</div>

	{#if confirmDismissUncopied}
		<div
			transition:modalBanner={{ duration: 180, slideY: 0 }}
			role="alert"
			class="flex flex-col gap-2.5 rounded-lg border border-warning/40 bg-warning-soft px-3 py-2.5 text-xs sm:flex-row sm:items-center sm:justify-between"
		>
			<div class="flex items-start gap-2 text-fg-secondary">
				<AlertTriangle class="mt-0.5 h-4 w-4 shrink-0 text-warning" aria-hidden="true" />
				<p class="text-pretty">
					<span class="font-heading font-semibold text-warning">Dismiss without copying the secret?</span>
					It can’t be viewed again — you’d need to rotate the webhook to generate a new one.
				</p>
			</div>
			<div class="flex shrink-0 items-center gap-1.5">
				<Button
					bind:ref={keepOpenBtnEl}
					type="button"
					variant="outline"
					size="sm"
					onclick={() => void keepBannerOpen()}
					class="min-h-11 bg-surface sm:min-h-8"
				>
					Keep open
				</Button>
				<Button
					type="button"
					variant="destructive"
					size="sm"
					onclick={confirmDismissAnyway}
					class="min-h-11 sm:min-h-8"
				>
					Dismiss anyway
				</Button>
			</div>
		</div>
	{/if}

	<div class="flex flex-col gap-3">
		<div class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Receiver URL</span>
			<div class="flex flex-col gap-2 rounded-xl bg-surface/90 p-1.5 sm:flex-row sm:items-center sm:pl-3">
				<code
					data-testid="inbound-secret-banner-url"
					class="min-w-0 flex-1 select-all break-all px-1.5 pt-1 font-mono text-xs text-fg-primary sm:px-0 sm:pt-0"
				>
					{receiverUrl}
				</code>
				<Button
					type="button"
					variant="outline"
					size="sm"
					aria-label={clipboard.copiedKey === 'url' ? 'Copied receiver URL' : 'Copy URL'}
					onclick={() => void copyField('url', receiverUrl, 'Receiver URL')}
					class="min-h-11 shrink-0 rounded-md bg-surface sm:min-h-8"
				>
					{#if clipboard.copiedKey === 'url'}
						<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
						<span class="text-success">Copied</span>
					{:else}
						<Copy class="h-3.5 w-3.5" aria-hidden="true" />
						<span>Copy URL</span>
					{/if}
				</Button>
			</div>
		</div>

		{#if isCompanionPluginCompatibleSiloEndpoint}
			<div class="flex flex-col gap-1" data-testid="inbound-secret-banner-companion-hint">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					Miru Inbound Endpoint ID <span class="font-normal text-fg-muted">(for Miru Companion Plugin)</span>
				</span>
				<div class="flex flex-col gap-2 rounded-xl bg-surface/90 p-1.5 sm:flex-row sm:items-center sm:pl-3">
					<code
						data-testid="inbound-secret-banner-endpoint-id"
						class="min-w-0 flex-1 select-all break-all px-1.5 pt-1 font-mono text-xs text-fg-primary sm:px-0 sm:pt-0"
					>
						{endpoint.id}
					</code>
					<Button
						type="button"
						variant="outline"
						size="sm"
						aria-label={clipboard.copiedKey === 'endpointId' ? 'Copied Endpoint ID' : 'Copy Endpoint ID'}
						onclick={() => void copyField('endpointId', endpoint.id, 'Endpoint ID')}
						class="min-h-11 shrink-0 rounded-md bg-surface sm:min-h-8"
					>
						{#if clipboard.copiedKey === 'endpointId'}
							<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
							<span class="text-success">Copied</span>
						{:else}
							<Copy class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Copy ID</span>
						{/if}
					</Button>
				</div>
				<p class="text-xs text-fg-secondary text-pretty">
					Using <strong class="font-semibold text-fg-primary">Miru Companion</strong> in Silo? In
					<strong class="font-semibold text-fg-primary">Settings → Issues → + Add tracker → Miru</strong>, paste the
					<strong class="font-semibold text-fg-primary">Webhook Secret</strong> into Silo’s
					<strong class="font-semibold text-fg-primary">API key</strong> field (not a Miru admin key), paste this
					<strong class="font-semibold text-fg-primary">Endpoint ID</strong>, and switch
					<strong class="font-semibold text-fg-primary">Send issues to</strong> from <code class="font-mono text-fg-primary">Silo only</code> to Miru.
				</p>
			</div>
		{/if}

		<div class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Webhook Secret</span>
			<div class="flex flex-col gap-2 rounded-xl bg-surface p-1.5 sm:flex-row sm:items-center sm:pl-3">
				<code
					data-testid="inbound-secret-banner-secret"
					class="min-w-0 flex-1 select-all break-all px-1.5 pt-1 font-mono text-xs font-semibold text-fg-primary sm:px-0 sm:pt-0"
				>
					{secret}
				</code>
				<div class="flex shrink-0 flex-wrap items-center gap-1.5">
					<Button
						bind:ref={copySecretBtnEl}
						type="button"
						variant={hasCopiedSecret ? 'outline' : 'primary'}
						size="sm"
						aria-label={clipboard.copiedKey === 'secret' ? 'Copied secret' : 'Copy Secret'}
						onclick={() => void copyField('secret', secret, 'Webhook secret')}
						class={cn(
							'min-h-11 flex-1 shrink-0 rounded-md sm:min-h-8 sm:flex-none',
							hasCopiedSecret && 'bg-surface'
						)}
					>
						{#if clipboard.copiedKey === 'secret'}
							<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
							<span class="text-success">Copied</span>
						{:else}
							<Copy class="h-3.5 w-3.5" aria-hidden="true" />
							<span>Copy Secret</span>
						{/if}
					</Button>
					{#if endpoint.authMode === 'bearer_token'}
						<Button
							type="button"
							variant="outline"
							size="sm"
							aria-label={clipboard.copiedKey === 'bearer'
								? 'Copied Bearer header'
								: 'Copy Bearer header for Authorization field'}
							onclick={() => void copyField('bearer', bearerHeaderValue, 'Bearer header')}
							class="min-h-11 flex-1 shrink-0 rounded-md bg-surface sm:min-h-8 sm:flex-none"
						>
							{#if clipboard.copiedKey === 'bearer'}
								<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
								<span class="text-success">Copied</span>
							{:else}
								<Copy class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Copy Bearer header</span>
							{/if}
						</Button>
					{/if}
				</div>
			</div>
			<p class="text-xs text-fg-secondary text-pretty">
				{#each setupCueParts as part, idx (`${idx}:${part.code ? 'c' : 't'}`)}{#if part.code}<code
						class="font-mono text-fg-primary">{part.text}</code
					>{:else}{part.text}{/if}{/each}
			</p>
		</div>
	</div>

	<div class="flex flex-col gap-2 border-t border-success/20 pt-2.5">
		<div class="flex flex-wrap items-center justify-between gap-2">
			<button
				type="button"
				aria-expanded={curlExpanded}
				aria-controls="inbound-secret-test-snippet"
				onclick={() => {
					curlExpanded = !curlExpanded;
				}}
				class="inline-flex min-h-11 cursor-pointer items-center gap-1.5 rounded-lg px-2 py-1 font-heading text-xs font-semibold text-fg-primary transition-colors hover:bg-surface/65 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8"
			>
				<Terminal class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
				<span>Test connectivity with curl</span>
				<ChevronDown
					aria-hidden="true"
					class={cn(
						'h-3.5 w-3.5 text-fg-secondary transition-transform duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						curlExpanded && 'rotate-180'
					)}
				/>
			</button>

			<div class="min-w-0 text-xs">
				<span
					role="status"
					aria-live="polite"
					class={cn(
						'font-medium text-success transition-opacity duration-150 motion-reduce:transition-none',
						!clipboard.announcement && 'sr-only'
					)}
				>
					{clipboard.announcement}
				</span>
				{#if clipboard.error}
					<p role="alert" class="text-danger">{clipboard.error}</p>
				{/if}
			</div>
		</div>

		<div id="inbound-secret-test-snippet" hidden={!curlExpanded}>
			{#if curlExpanded}
				<div
					transition:modalBanner={{ duration: 180, slideY: 0 }}
					class="flex flex-col gap-2"
				>
					<div class="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between sm:gap-6">
						<p class="text-xs text-fg-secondary text-pretty">{usageHint.summary}</p>
						<Button
							type="button"
							variant="outline"
							size="sm"
							aria-label={clipboard.copiedKey === 'command'
								? 'Copied snippet'
								: 'Copy snippet: test curl command'}
							onclick={() => void copyField('command', usageHint.testCommand, 'Test command')}
							class="min-h-11 shrink-0 self-start rounded-md bg-surface sm:min-h-8"
						>
							{#if clipboard.copiedKey === 'command'}
								<Check class="h-3.5 w-3.5 text-success" aria-hidden="true" />
								<span class="text-success">Copied</span>
							{:else}
								<Copy class="h-3.5 w-3.5" aria-hidden="true" />
								<span>Copy snippet</span>
							{/if}
						</Button>
					</div>
					<div class="relative rounded-lg border border-border bg-canvas">
						<!-- svelte-ignore a11y_no_noninteractive_tabindex -->
						<pre
							bind:this={preEl}
							tabindex="0"
							role="region"
							aria-label="Test curl command"
							class="miru-overlay-scroll overflow-x-auto rounded-lg px-3 py-2.5 font-mono text-xs text-fg-secondary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
						><code>{usageHint.testCommand}</code></pre>
						<OverlayScrollbar target={preEl} orientation="horizontal" alwaysVisible />
					</div>
				</div>
			{/if}
		</div>
	</div>
</div>
