<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Clock from '@lucide/svelte/icons/clock';
	import Info from '@lucide/svelte/icons/info';
	import type { SelfLinkCandidateDto, SelfLinkServerOptionDto } from '$api/types';
	import ServerBadge from '$components/miru/ServerBadge.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { cn } from '$lib/utils';

	type Props = {
		server: SelfLinkServerOptionDto;
		candidates: ReadonlyArray<SelfLinkCandidateDto>;
		selectedCandidateId: string;
		selectedCandidate: SelfLinkCandidateDto | null;
		currentUsername: string;
		pinProtectedProfilesExcluded: boolean;
		confirmError: string | null;
		showCountdown: boolean;
		isLowTime: boolean;
		remainingCountdown: string;
		stepFocusEl?: HTMLElement | null;
	};

	let {
		server,
		candidates,
		selectedCandidateId = $bindable(''),
		selectedCandidate,
		currentUsername,
		pinProtectedProfilesExcluded,
		confirmError,
		showCountdown,
		isLowTime,
		remainingCountdown,
		stepFocusEl = $bindable<HTMLElement | null>(null)
	}: Props = $props();
</script>

<div class="flex flex-col gap-3">
	{#if confirmError}
		<div
			role="alert"
			class="rounded-lg border border-danger/45 bg-danger-soft px-3.5 py-2.5 text-xs text-danger text-pretty"
		>
			{confirmError}
		</div>
	{/if}

	<div
		data-testid="self-link-confirm-card"
		class="flex flex-col gap-3 rounded-2xl bg-elevated p-3"
	>
		<div class="flex flex-wrap items-center justify-between gap-2 px-0.5">
			<div class="flex flex-wrap items-center gap-2">
				<ServerBadge
					serverId={server.serverId}
					serverType={server.serverType}
					serverName={server.serverName}
				/>
				<StatusBadge tone="success">Verified</StatusBadge>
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

		{#if candidates.length > 1}
			<fieldset class="flex flex-col gap-1.5">
				<legend
					tabindex="-1"
					bind:this={stepFocusEl}
					class="mb-1.5 rounded-sm px-0.5 font-heading text-xs font-semibold text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
				>
					Select your profile to link
				</legend>
				{#each candidates as item (item.mediaUserId)}
					{@const checked = selectedCandidateId === item.mediaUserId}
					{@const profileTitle = item.displayName || item.username}
					<label
						class={cn(
							'flex min-h-11 cursor-pointer items-center justify-between gap-3 rounded-md px-3 py-2.5 transition-colors has-[:focus-visible]:outline-2 has-[:focus-visible]:outline-offset-2 has-[:focus-visible]:outline-focus-ring',
							checked ? 'bg-accent-soft ring-1 ring-switch-on' : 'bg-canvas hover:bg-subtle/50'
						)}
					>
						<span class="flex min-w-0 items-center gap-2.5">
							<input
								type="radio"
								name="self-link-candidate"
								value={item.mediaUserId}
								{checked}
								onchange={() => (selectedCandidateId = item.mediaUserId)}
								class="shrink-0 accent-switch-on"
							/>
							<span class="flex min-w-0 flex-col">
								<span
									title={profileTitle}
									class="truncate font-heading text-sm font-semibold text-fg-primary"
								>
									{profileTitle}
								</span>
								{#if item.displayName && item.displayName !== item.username}
									<span
										title={`@${item.username}`}
										class="truncate text-xs text-fg-muted"
									>
										@{item.username}
									</span>
								{/if}
							</span>
						</span>
					</label>
				{/each}
			</fieldset>
			<div class="flex items-center gap-1.5 px-0.5 text-xs text-fg-secondary">
				<ArrowRight aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted" />
				<span>Linking to Miru</span>
				<span class="font-medium text-fg-primary">@{currentUsername}</span>
			</div>
		{:else if selectedCandidate}
			{@const singleTitle = selectedCandidate.displayName || selectedCandidate.username}
			<div
				class="flex flex-col gap-2 rounded-md bg-canvas px-3.5 py-3 sm:flex-row sm:items-center sm:justify-between"
			>
				<div class="min-w-0">
					<p
						tabindex="-1"
						bind:this={stepFocusEl}
						title={singleTitle}
						class="truncate rounded-sm font-heading text-sm font-semibold text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring"
					>
						{singleTitle}
					</p>
					{#if selectedCandidate.displayName && selectedCandidate.displayName !== selectedCandidate.username}
						<p
							title={`@${selectedCandidate.username}`}
							class="truncate text-xs text-fg-muted"
						>
							@{selectedCandidate.username}
						</p>
					{/if}
				</div>
				<div class="flex shrink-0 items-center gap-1.5 text-xs text-fg-secondary">
					<ArrowRight aria-hidden="true" class="h-3.5 w-3.5 text-fg-muted" />
					<span>Miru</span>
					<span class="font-medium text-fg-primary">@{currentUsername}</span>
				</div>
			</div>
		{/if}

		{#if pinProtectedProfilesExcluded}
			<div class="flex items-start gap-2 rounded-md bg-canvas/80 px-3 py-2 text-xs text-fg-secondary">
				<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					PIN-protected profiles were excluded from automatic linking. Ask an administrator if you need to link a PIN-protected profile.
				</p>
			</div>
		{/if}

		<p class="px-0.5 text-xs text-fg-secondary text-pretty">
			Linking connects your playback history, personal highlights, and stats from {server.serverName} to your Miru account. Only an administrator can change or remove links afterward.
		</p>
	</div>
</div>
