<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import Clock from '@lucide/svelte/icons/clock';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Info from '@lucide/svelte/icons/info';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import ShieldCheck from '@lucide/svelte/icons/shield-check';
	import type { SelfLinkServerOptionDto } from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import {
		formatCodeForScreenReader,
		formatSiloDeviceCode,
		splitSiloDeviceCodeHalves
	} from '$lib/selfLinking';
	import { cn } from '$lib/utils';

	type Props = {
		server: SelfLinkServerOptionDto;
		code: string | null;
		authUrl: string | null;
		verificationUrl: string | null;
		verificationOrigin: string | null;
		miruDeviceLabel: string;
		pollOpened: boolean;
		pollRetrying: boolean;
		showCountdown: boolean;
		isLowTime: boolean;
		remainingCountdown: string;
		copiedKind: 'code' | 'url' | null;
		copyFailedKind: 'code' | 'url' | null;
		onCopy: (kind: 'code' | 'url', value: string | null) => void;
		onManualCodeCopy: (e: ClipboardEvent) => void;
		stepFocusEl?: HTMLElement | null;
	};

	let {
		server,
		code,
		authUrl,
		verificationUrl,
		verificationOrigin,
		miruDeviceLabel,
		pollOpened,
		pollRetrying,
		showCountdown,
		isLowTime,
		remainingCountdown,
		copiedKind,
		copyFailedKind,
		onCopy,
		onManualCodeCopy,
		stepFocusEl = $bindable<HTMLElement | null>(null)
	}: Props = $props();
</script>

{#snippet statusHeader(statusText: string, showOpenedCheck: boolean)}
	<div class="flex items-center justify-between gap-2 px-0.5">
		<div class="flex min-w-0 flex-col gap-1">
			<ServerBadge
				serverId={server.serverId}
				serverType={server.serverType}
				serverName={server.serverName}
			/>
			<span
				role="status"
				aria-live="polite"
				class="inline-flex items-center gap-1.5 text-xs text-fg-secondary"
			>
				{#if showOpenedCheck}
					<CheckCircle2 aria-hidden="true" class="h-3.5 w-3.5 shrink-0 text-success" />
				{:else}
					<Loader2
						aria-hidden="true"
						class="h-3 w-3 shrink-0 animate-spin text-accent-hi motion-reduce:animate-none"
					/>
				{/if}
				{statusText}
			</span>
		</div>
		{#if showCountdown}
			<Tag
				tone={isLowTime ? 'warning' : 'accent'}
				mono
				aria-label={`Verification expires in ${remainingCountdown}`}
			>
				{#if isLowTime}
					<AlertTriangle aria-hidden="true" class="h-3 w-3" />
				{:else}
					<Clock aria-hidden="true" class="h-3 w-3" />
				{/if}
				{remainingCountdown}
			</Tag>
		{/if}
	</div>
{/snippet}

{#snippet copyButton(
	kind: 'code' | 'url',
	value: string | null,
	idleLabel: string,
	copiedLabel: string,
	variant: 'primary' | 'outline',
	size: 'sm' | 'md',
	extraClass: string
)}
	{@const isCopied = copiedKind === kind}
	<Button
		type="button"
		{variant}
		{size}
		class={extraClass}
		onclick={() => onCopy(kind, value)}
	>
		<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
			<span class="miru-icon-swap-layer" data-active={isCopied ? 'true' : 'false'}>
				<Check class="h-3.5 w-3.5 text-success" />
			</span>
			<span class="miru-icon-swap-layer" data-active={!isCopied ? 'true' : 'false'}>
				<Copy class="h-3.5 w-3.5" />
			</span>
		</span>
		<span class={isCopied ? 'text-success' : ''}>
			{isCopied ? copiedLabel : idleLabel}
		</span>
	</Button>
{/snippet}

{#snippet urlCopyFallback(url: string, testId: string)}
	<div class="flex flex-col gap-1.5 rounded-md bg-canvas px-3 py-2.5 text-xs">
		<p class="text-fg-secondary text-pretty">
			Clipboard access isn’t available here — select and copy below:
		</p>
		<p
			data-testid={testId}
			class="select-all break-all font-mono text-xs text-fg-primary"
		>
			{url}
		</p>
	</div>
{/snippet}

{#snippet deviceApprovalNotice(providerName: string)}
	<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2.5 text-xs text-fg-secondary">
		<ShieldCheck aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
		<p class="text-pretty">
			{providerName} will ask you to approve <strong class="font-semibold text-fg-primary">{miruDeviceLabel}</strong>. Only approve if you started this request.
		</p>
	</div>
{/snippet}

{#if server.flowType === 'QUICK_CONNECT'}
	<div class="flex flex-col gap-3 rounded-2xl bg-elevated p-3">
		{@render statusHeader(
			pollRetrying ? 'Connection interrupted — retrying…' : 'Waiting for Jellyfin approval…',
			false
		)}

		<div class="flex flex-col items-center gap-2.5 rounded-md bg-canvas px-4 py-5 text-center">
			<span
				tabindex="-1"
				bind:this={stepFocusEl}
				class="rounded-sm font-heading text-xs font-semibold text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				Quick Connect code
			</span>
			<p
				data-testid="self-link-qc-code"
				aria-label={`Quick Connect code: ${formatCodeForScreenReader(code, 'QUICK_CONNECT')}`}
				oncopy={onManualCodeCopy}
				class="max-w-full select-all break-words pl-[0.28em] font-mono text-3xl font-bold tracking-[0.28em] tabular-nums text-accent-hi sm:text-4xl"
			>
				{code}
			</p>
			{@render copyButton(
				'code',
				code,
				'Copy code',
				'Code copied',
				verificationUrl ? 'outline' : 'primary',
				'sm',
				'min-h-11 min-w-[7.5rem] sm:min-h-8'
			)}
			{#if copyFailedKind === 'code'}
				<p class="text-xs text-fg-secondary text-pretty">
					Clipboard access isn’t available here — select and copy the code above.
				</p>
			{/if}
		</div>

		{#if verificationUrl}
			<a
				href={verificationUrl}
				target="_blank"
				rel="noopener noreferrer"
				class={cn(buttonVariants({ variant: 'primary', size: 'md' }), 'min-h-11 w-full sm:min-h-9')}
			>
				<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
				Open Jellyfin Quick Connect
			</a>
		{/if}

		<p class="px-0.5 text-xs leading-relaxed text-fg-secondary text-pretty">
			In Jellyfin, open your user menu → <strong class="font-semibold text-fg-primary">Quick Connect</strong> and enter this code, then return here to confirm your profile.
		</p>

		{@render deviceApprovalNotice('Jellyfin')}
	</div>
{:else if server.flowType === 'SILO_DEVICE_LOGIN'}
	{@const siloCodeHalves = splitSiloDeviceCodeHalves(code)}
	<div class="flex flex-col gap-3 rounded-2xl bg-elevated p-3">
		{@render statusHeader(
			pollRetrying
				? 'Connection interrupted — retrying…'
				: pollOpened
					? 'Approval page opened — finish approving in Silo…'
					: 'Waiting for Silo approval…',
			pollOpened && !pollRetrying
		)}

		<div class="flex flex-col items-center gap-2.5 rounded-md bg-canvas px-4 py-5 text-center">
			<span
				tabindex="-1"
				bind:this={stepFocusEl}
				class="rounded-sm font-heading text-xs font-semibold text-fg-muted focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				Device login code
			</span>
			<p
				data-testid="self-link-silo-code"
				aria-label={`Device login code: ${formatCodeForScreenReader(code, 'SILO_DEVICE_LOGIN')}`}
				oncopy={onManualCodeCopy}
				class="max-w-full select-all break-words pl-[0.18em] font-mono text-3xl font-bold tracking-[0.18em] tabular-nums text-accent-hi sm:text-4xl"
			>
				{#if siloCodeHalves}
					<span class="inline-flex items-center justify-center gap-3">
						<span>{siloCodeHalves[0]}</span>
						<span>{siloCodeHalves[1]}</span>
					</span>
				{:else}
					{formatSiloDeviceCode(code)}
				{/if}
			</p>
			{@render copyButton(
				'code',
				code,
				'Copy code',
				'Code copied',
				verificationUrl ? 'outline' : 'primary',
				'sm',
				'min-h-11 min-w-[7.5rem] sm:min-h-8'
			)}
			{#if copyFailedKind === 'code'}
				<p class="text-xs text-fg-secondary text-pretty">
					Clipboard access isn’t available here — select and copy the code above.
				</p>
			{/if}
		</div>

		{#if verificationUrl}
			<div class="flex flex-col gap-1.5">
				<div class="flex flex-col gap-2 sm:flex-row">
					<a
						href={verificationUrl}
						target="_blank"
						rel="noopener noreferrer"
						class={cn(
							buttonVariants({ variant: 'primary', size: 'md' }),
							'min-h-11 w-full sm:min-h-9 sm:w-auto sm:flex-1'
						)}
					>
						<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
						Open Silo approval page<span class="sr-only"> (opens in a new tab)</span>
					</a>
					{@render copyButton(
						'url',
						verificationUrl,
						'Copy approval link',
						'Link copied',
						'outline',
						'md',
						'min-h-11 min-w-[9.5rem] w-full shrink-0 sm:min-h-9 sm:w-auto'
					)}
				</div>
				{#if verificationOrigin}
					<p
						data-testid="self-link-silo-origin"
						class="truncate px-0.5 font-mono text-xs text-fg-muted"
						title={verificationOrigin}
					>
						{verificationOrigin}
					</p>
				{/if}
			</div>

			{#if copyFailedKind === 'url'}
				{@render urlCopyFallback(verificationUrl, 'self-link-silo-url-fallback')}
			{/if}
		{/if}

		<p class="px-0.5 text-xs leading-relaxed text-fg-secondary text-pretty">
			{#if verificationUrl}
				Open the Silo approval page above and approve this code (paste it if it isn’t pre-filled), then return here to confirm your profile.
			{:else}
				In Silo, open <code class="font-mono text-fg-primary">/activate</code> (or your device activation page) and enter this code to approve, then return here to confirm your profile. An administrator can set External URL for a one-tap link.
			{/if}
		</p>

		{@render deviceApprovalNotice('Silo')}
	</div>
{:else}
	<div class="flex flex-col gap-3 rounded-2xl bg-elevated p-3">
		{@render statusHeader(
			pollRetrying
				? 'Connection interrupted — retrying…'
				: pollOpened
					? 'Sign-in opened — finish approving in Plex…'
					: 'Waiting for Plex authorization…',
			false
		)}

		<p
			tabindex="-1"
			bind:this={stepFocusEl}
			class="rounded-sm px-0.5 text-xs leading-relaxed text-fg-secondary text-pretty focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
		>
			Continue to Plex in a new tab to verify your account, then return here to confirm your profile.
		</p>

		<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2 text-xs text-fg-secondary">
			<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
			<p class="text-pretty">
				Plex Managed Home users don’t have a separate <code class="font-mono text-fg-primary">plex.tv</code> sign-in and require an administrator to link their profile.
			</p>
		</div>

		{#if authUrl}
			<div class="flex flex-col gap-2 sm:flex-row">
				<a
					href={authUrl}
					target="_blank"
					rel="noopener noreferrer"
					class={cn(
						buttonVariants({ variant: 'primary', size: 'md' }),
						'min-h-11 w-full sm:min-h-9 sm:w-auto sm:flex-1'
					)}
				>
					<ExternalLink aria-hidden="true" class="h-3.5 w-3.5" />
					Sign in with Plex
				</a>
				{@render copyButton(
					'url',
					authUrl,
					'Copy sign-in link',
					'Link copied',
					'outline',
					'md',
					'min-h-11 min-w-[9.5rem] w-full shrink-0 sm:min-h-9 sm:w-auto'
				)}
			</div>

			{#if copyFailedKind === 'url'}
				{@render urlCopyFallback(authUrl, 'self-link-plex-url-fallback')}
			{/if}
		{/if}

		<p class="px-0.5 text-xs text-fg-muted text-pretty">
			Plex records this verification under <strong class="font-medium text-fg-secondary">Authorized Devices</strong>; Miru reads your Plex user ID once and discards the token immediately.
		</p>
	</div>
{/if}
