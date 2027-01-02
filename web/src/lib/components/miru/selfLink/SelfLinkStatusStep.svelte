<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import CheckCircle2 from '@lucide/svelte/icons/check-circle-2';
	import ChevronRight from '@lucide/svelte/icons/chevron-right';
	import Info from '@lucide/svelte/icons/info';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import type { SelfLinkServerOptionDto } from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import { formatSelfLinkFlowLabel } from '$lib/selfLinking';
	import { cn } from '$lib/utils';
	import type { SelfLinkStep } from './selfLinkFlow.svelte';

	type Props = {
		step: Exclude<SelfLinkStep, 'verifying' | 'confirm'>;
		options: ReadonlyArray<SelfLinkServerOptionDto>;
		selectedServer: SelfLinkServerOptionDto | null;
		statusMessage: string | null;
		allowRetry: boolean;
		onSelectServer: (srv: SelfLinkServerOptionDto) => void;
		stepFocusEl?: HTMLElement | null;
	};

	let {
		step,
		options,
		selectedServer,
		statusMessage,
		allowRetry,
		onSelectServer,
		stepFocusEl = $bindable<HTMLElement | null>(null)
	}: Props = $props();
</script>

{#snippet outcomeCard(
	role: 'status' | 'alert',
	tone: 'success' | 'warning' | 'danger',
	heading: string,
	detail: string
)}
	<div
		{role}
		class={cn(
			'flex flex-col items-center gap-3 rounded-xl px-5 py-6 text-center',
			tone === 'success'
				? 'bg-success-soft'
				: tone === 'danger'
					? 'bg-danger-soft'
					: 'bg-elevated'
		)}
	>
		{#if tone === 'success'}
			<CheckCircle2 aria-hidden="true" class="h-6 w-6 text-success" />
		{:else}
			<AlertTriangle
				aria-hidden="true"
				class={cn('h-6 w-6', tone === 'danger' ? 'text-danger' : 'text-warning')}
			/>
		{/if}
		<div class="max-w-sm space-y-1">
			<p
				tabindex="-1"
				bind:this={stepFocusEl}
				class="rounded-sm font-heading text-sm font-semibold text-fg-primary text-balance focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
			>
				{heading}
			</p>
			<p class={cn('text-xs text-pretty', tone === 'danger' ? 'text-danger' : 'text-fg-secondary')}>
				{detail}
			</p>
		</div>
	</div>
{/snippet}

{#if step === 'choose'}
	{#if options.length === 0}
		<div class="flex flex-col items-center gap-2.5 rounded-xl bg-elevated px-5 py-6 text-center">
			<Info aria-hidden="true" class="h-5 w-5 text-fg-muted" />
			<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
				No media servers available
			</p>
			<p class="max-w-sm text-xs text-fg-secondary text-pretty">
				No media servers are currently available for self-service linking. Ask an administrator if you need help linking a profile.
			</p>
		</div>
	{:else}
		<div class="flex flex-col gap-2.5">
			<p class="text-xs text-fg-secondary text-pretty">
				Select a server below to verify your profile. Miru never asks for or stores your media server password.
			</p>
			<ul aria-label="Media servers available for self-service linking" class="flex flex-col gap-2">
				{#each options as srv (srv.serverId)}
					<li>
						<button
							type="button"
							onclick={() => onSelectServer(srv)}
							class="group flex min-h-12 w-full cursor-pointer items-center justify-between gap-3 rounded-xl bg-elevated px-3.5 py-3 text-left transition-colors duration-150 hover:bg-subtle/65 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring motion-reduce:transition-none"
						>
							<span class="flex min-w-0 flex-1 flex-col gap-1">
								<span class="flex flex-wrap items-center gap-2">
									<ServerBadge
										serverId={srv.serverId}
										serverType={srv.serverType}
										serverName={srv.serverName}
									/>
								</span>
								<span class="text-xs text-fg-muted">
									Verify with {formatSelfLinkFlowLabel(srv.flowType)}
								</span>
							</span>
							<ChevronRight
								aria-hidden="true"
								class="h-4 w-4 shrink-0 text-fg-muted transition-transform duration-150 group-hover:translate-x-0.5 group-hover:text-fg-primary motion-reduce:transition-none"
							/>
						</button>
					</li>
				{/each}
			</ul>
		</div>
	{/if}
{:else if step === 'starting'}
	<div
		role="status"
		aria-live="polite"
		class="flex flex-col items-center justify-center gap-3 py-10 text-center"
	>
		<Loader2
			aria-hidden="true"
			class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none"
		/>
		<div class="space-y-1">
			<p class="font-heading text-sm font-semibold text-fg-primary text-balance">
				{selectedServer?.flowType === 'PLEX_PIN_OAUTH'
					? 'Creating Plex sign-in link…'
					: selectedServer?.flowType === 'SILO_DEVICE_LOGIN'
						? 'Generating Silo device code…'
						: 'Generating Quick Connect code…'}
			</p>
			<p class="text-xs text-fg-muted text-pretty">
				Preparing a one-time verification session for {selectedServer?.serverName ?? 'your media server'}.
			</p>
		</div>
	</div>
{:else if step === 'confirming'}
	<div
		role="status"
		aria-live="polite"
		class="flex flex-col items-center justify-center gap-3 py-10 text-center"
	>
		<Loader2
			aria-hidden="true"
			class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none"
		/>
		<p class="font-heading text-sm font-semibold text-fg-primary">
			Linking your profile…
		</p>
	</div>
{:else if step === 'already-linked' || step === 'linked-complete'}
	{@render outcomeCard(
		'status',
		'success',
		step === 'linked-complete' ? 'Account linked' : 'Already linked',
		statusMessage ?? 'Your account is linked to this media server profile.'
	)}
{:else if step === 'expired'}
	{@render outcomeCard(
		'alert',
		'warning',
		'Verification expired',
		statusMessage ?? 'Verification session expired. Start again to try once more.'
	)}
{:else if step === 'not-found'}
	{@render outcomeCard(
		'alert',
		'warning',
		'No matching user found',
		statusMessage ??
			`No matching active user was found on ${selectedServer?.serverName ?? 'this server'}. Make sure you verified with an account that has access to this server, or contact an administrator.`
	)}
{:else}
	{@render outcomeCard(
		'alert',
		step === 'error' ? 'danger' : 'warning',
		step === 'conflict'
			? 'Unable to link automatically'
			: step === 'denied'
				? allowRetry
					? 'Approval denied'
					: 'Verification unavailable'
				: step === 'canceled'
					? 'Verification canceled'
					: 'Verification failed',
		statusMessage ?? 'Something went wrong while verifying your media account.'
	)}
{/if}
