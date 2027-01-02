<script lang="ts">
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Eye from '@lucide/svelte/icons/eye';
	import EyeOff from '@lucide/svelte/icons/eye-off';
	import Info from '@lucide/svelte/icons/info';
	import Lock from '@lucide/svelte/icons/lock';
	import type { AccountResponse, UserSummaryDto } from '$api/types';
	import Button from '$components/ui/Button.svelte';
	import StatusBadge from '$components/ui/StatusBadge.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import MediaUserPicker from './MediaUserPicker.svelte';
	import ServerBadge from './ServerBadge.svelte';
	import { accountLabel, isNoAuthAccount, isUnclaimedAccount } from '$lib/accounts';
	import { modalBanner } from '$lib/motion';
	import { isAnonymousExternalUserId } from '$lib/trackingIgnore';
	import { cn } from '$lib/utils';

	type Props = {
		target: AccountResponse;
		targetLabel: string;
		isUnclaimed: boolean;
		linksOnly: boolean;
		emailLinkingEnabled: boolean;
		preselectMediaUserId: string | null;
		linksChanged: boolean;
		linkedMediaUsers: ReadonlyArray<UserSummaryDto>;
		trackingOverrides: Readonly<Record<string, boolean>>;
		trackingBusyUserId: string | null;
		mediaUsers: ReadonlyArray<UserSummaryDto>;
		selectedMediaUserIds: ReadonlyArray<string>;
		mediaUserOwnerById: ReadonlyMap<string, AccountResponse>;
		conflictingLinkUsers: ReadonlyArray<ReadonlyArray<UserSummaryDto>>;
		reassignedMediaUsers: ReadonlyArray<{ user: UserSummaryDto; owner: AccountResponse }>;
		submitting: boolean;
		linkModeSubmitting: boolean;
		confirmEmailLinkingOpen: boolean;
		tabTransitionClass: string;
		onToggleMediaUser: (id: string) => void;
		onToggleTracking: (mediaUser: UserSummaryDto, nextIgnored: boolean, triggerEl: HTMLButtonElement | null) => void;
		onUseEmailLinking: () => void | Promise<void>;
		onBannerTransitionStart: () => void;
		onBannerTransitionEnd: () => void;
	};

	let {
		target,
		targetLabel,
		isUnclaimed,
		linksOnly,
		emailLinkingEnabled,
		preselectMediaUserId,
		linksChanged,
		linkedMediaUsers,
		trackingOverrides,
		trackingBusyUserId,
		mediaUsers,
		selectedMediaUserIds,
		mediaUserOwnerById,
		conflictingLinkUsers,
		reassignedMediaUsers,
		submitting,
		linkModeSubmitting,
		confirmEmailLinkingOpen = $bindable(false),
		tabTransitionClass,
		onToggleMediaUser,
		onToggleTracking,
		onUseEmailLinking,
		onBannerTransitionStart,
		onBannerTransitionEnd
	}: Props = $props();

	function isMediaUserIgnored(mu: UserSummaryDto): boolean {
		return trackingOverrides[mu.id] ?? Boolean(mu.trackingIgnored);
	}

	const toggleableLinkedMediaUsers = $derived(
		linkedMediaUsers.filter((mu) => !isAnonymousExternalUserId(mu.externalUserId))
	);
</script>

<div
	role={linksOnly ? undefined : 'tabpanel'}
	id="manage-account-panel-links"
	aria-labelledby={linksOnly ? undefined : 'manage-account-tab-links'}
	class={cn('flex flex-col gap-3.5', tabTransitionClass)}
>
	{#if preselectMediaUserId && linksChanged}
		{@const preselected = mediaUsers.find((mu) => mu.id === preselectMediaUserId)}
		{#if preselected}
			<div
				class="flex items-start gap-2.5 animate-fade-in rounded-xl border border-accent/35 bg-accent-soft/50 px-3.5 py-2.5 text-xs text-fg-primary"
			>
				<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" />
				<p class="text-pretty">
					Pre-selected <strong>{preselected.displayName || preselected.username}</strong> — click <strong>{isUnclaimed ? 'Save Profile Changes' : 'Save Account Changes'}</strong> below to confirm the link.
				</p>
			</div>
		{/if}
	{/if}

	{#if target.authProvider === 'OIDC' && target.role !== 'ADMIN'}
		{#if !emailLinkingEnabled}
			<div
				class="flex items-start gap-2.5 rounded-xl bg-elevated px-3.5 py-3 text-xs text-fg-secondary"
			>
				<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					Automatic email linking is currently disabled, so SSO sign-in never changes these links.
				</p>
			</div>
		{:else if target.mediaUserLinkMode === 'AUTO'}
			<div
				class="flex items-start gap-2.5 rounded-xl bg-elevated px-3.5 py-3 text-xs text-fg-secondary"
			>
				<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
				<p class="text-pretty">
					Linked by email: matches media-server users with the same verified email on sign-in and hourly sync. Self-linked profiles stay intact during automatic email sync.
					{#if target.emailVerified === false}
						Identity provider has not verified this email, so no email links apply.
					{:else if target.emailVerified == null}
						Email is checked at next SSO sign-in.
					{/if}
					Saving a selection below switches to manual linking.
				</p>
			</div>
		{:else}
			<div class="flex flex-col gap-2.5 rounded-xl bg-elevated px-3.5 py-3">
				<div class="flex flex-col items-start gap-2.5 sm:flex-row sm:items-center sm:justify-between">
					<div class="flex min-w-0 flex-1 items-start gap-2.5">
						<Info aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" />
						<div class="min-w-0 flex-1">
							<div class="mb-1 flex flex-wrap items-center gap-1.5">
								<span class="font-heading text-xs font-semibold text-fg-primary">
									Manual linking
								</span>
								<Tag tone="neutral">Applies immediately</Tag>
							</div>
							<p class="text-xs text-fg-secondary text-pretty">
								Miru keeps these links as selected. Switching to email linking relinks right away if verified at last SSO sign-in while keeping any self-linked profiles intact.
								{#if target.emailVerified === false}
									Email is unverified, so switching will clear email-managed and manual links.
								{/if}
							</p>
						</div>
					</div>
					<Button
						type="button"
						variant="outline"
						size="sm"
						disabled={linkModeSubmitting || submitting}
						onclick={() => {
							if (linksChanged) {
								confirmEmailLinkingOpen = true;
							} else {
								void onUseEmailLinking();
							}
						}}
						class="min-h-11 shrink-0 sm:min-h-8"
					>
						{linkModeSubmitting ? 'Switching…' : 'Link by email instead'}
					</Button>
				</div>
				{#if confirmEmailLinkingOpen && linksChanged}
					<div
						role="alert"
						class="flex flex-wrap items-center justify-between gap-2 rounded-lg border border-warning/40 bg-warning-soft px-3 py-2 text-xs text-warning"
					>
						<span class="min-w-0 flex-1 font-medium text-pretty">
							Switching to email linking immediately discards your unsaved manual link picks.
						</span>
						<div class="flex shrink-0 items-center gap-2">
							<Button
								type="button"
								variant="ghost"
								size="sm"
								class="min-h-11 sm:min-h-8"
								disabled={linkModeSubmitting}
								onclick={() => (confirmEmailLinkingOpen = false)}
							>
								Keep manual picks
							</Button>
							<Button
								type="button"
								variant="outline"
								size="sm"
								class="min-h-11 sm:min-h-8"
								disabled={linkModeSubmitting}
								onclick={() => {
									confirmEmailLinkingOpen = false;
									void onUseEmailLinking();
								}}
							>
								Switch to email linking
							</Button>
						</div>
					</div>
				{/if}
			</div>
		{/if}
	{/if}

	{#if !linksOnly && !isUnclaimed && target.selfLinkLocked}
		<div
			role="note"
			data-testid="manage-account-links-locked-note"
			class="flex items-start gap-2.5 rounded-xl bg-elevated px-3.5 py-2.5 text-xs text-fg-secondary"
		>
			<Lock aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
			<p class="text-pretty">
				Self-service linking is locked for this user. You can adjust this in <strong class="font-medium text-fg-primary">Access &amp; Security</strong>.
			</p>
		</div>
	{/if}

	{#if conflictingLinkUsers.length > 0}
		<div
			role="alert"
			class="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs text-warning"
		>
			<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
			<span class="text-pretty">
				Linked to more than one user on the same server:
				{conflictingLinkUsers
					.map((users) => users.map((mu) => mu.displayName || mu.username).join(' and '))
					.join('; ')}. Keep one per server to save.
			</span>
		</div>
	{/if}

	<div class="flex flex-col">
		{#if reassignedMediaUsers.length > 0}
			<div
				role="status"
				transition:modalBanner={{ duration: 180 }}
				onintrostart={onBannerTransitionStart}
				onintroend={onBannerTransitionEnd}
				onoutrostart={onBannerTransitionStart}
				onoutroend={onBannerTransitionEnd}
				class="pb-3.5"
			>
				<div
					class="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning-soft px-3.5 py-2.5 text-xs text-warning"
				>
					<AlertTriangle aria-hidden="true" class="mt-0.5 h-3.5 w-3.5 shrink-0" />
					<span class="text-pretty">
						Saving will reassign
						{reassignedMediaUsers
							.map(
								({ user, owner }) =>
									`${user.displayName || user.username} from ${isUnclaimedAccount(owner) || isNoAuthAccount(owner) ? accountLabel(owner) : `@${owner.username}`}`
							)
							.join(', ')} to {targetLabel}.
					</span>
				</div>
			</div>
		{/if}

		<div class="flex items-start justify-between gap-3">
			<p class="min-w-0 flex-1 text-xs text-fg-muted text-pretty">
				One user per server — selecting another replaces the current pick.
			</p>
			<span class="shrink-0 text-xs text-fg-muted">
				<span class="font-mono font-medium text-fg-secondary tabular-nums">{selectedMediaUserIds.length}</span>
				selected
			</span>
		</div>
	</div>

	<MediaUserPicker
		{mediaUsers}
		selectedIds={selectedMediaUserIds}
		ontoggle={onToggleMediaUser}
		ownerById={mediaUserOwnerById}
		linkSourceById={target.linkedMediaUserSources}
	/>

	{#if !linksOnly && toggleableLinkedMediaUsers.length > 0}
		<div
			data-testid="manage-account-tracking-section"
			class="flex flex-col gap-2.5 rounded-xl bg-elevated px-3.5 py-3"
		>
			<div class="flex flex-col gap-1">
				<div class="flex flex-wrap items-center justify-between gap-2">
					<div class="flex flex-wrap items-center gap-1.5">
						<span class="font-heading text-xs font-semibold text-fg-primary">Live Tracking</span>
						<Tag tone="neutral">Applies immediately</Tag>
					</div>
				</div>
				<p class="text-xs text-fg-muted text-pretty">
					Turn off tracking for individual servers without splitting this account.
					{#if linksChanged}
						Save link changes below before adjusting tracking on newly linked profiles.
					{/if}
				</p>
			</div>
			<div class="divide-y divide-border/70 border-t border-border/70">
				{#each toggleableLinkedMediaUsers as mu (mu.id)}
					{@const ignored = isMediaUserIgnored(mu)}
					{@const busy = trackingBusyUserId === mu.id}
					<div class="flex flex-wrap items-center justify-between gap-2 py-2.5 last:pb-0">
						<div class="flex min-w-0 flex-1 flex-wrap items-center gap-1.5">
							<ServerBadge
								serverId={mu.serverId}
								serverType={mu.serverType}
								serverName={mu.serverName}
								omitRedundantType
							/>
							<span class="truncate text-xs font-medium text-fg-primary">
								{mu.displayName || mu.username}
							</span>
							<span class="truncate text-xs text-fg-muted">@{mu.username}</span>
							{#if ignored}
								<StatusBadge tone="warning">
									{#snippet indicator()}
										<EyeOff class="h-3 w-3 shrink-0" aria-hidden="true" />
									{/snippet}
									Tracking off
								</StatusBadge>
							{/if}
						</div>
						<Button
							type="button"
							variant="outline"
							size="sm"
							disabled={busy || trackingBusyUserId !== null || submitting}
							aria-busy={busy}
							aria-label={ignored
								? `Resume tracking for ${mu.displayName || mu.username} on ${mu.serverName || mu.serverId}`
								: `Turn off tracking for ${mu.displayName || mu.username} on ${mu.serverName || mu.serverId}`}
							onclick={(e) =>
								onToggleTracking(mu, !ignored, e.currentTarget as HTMLButtonElement)}
							class="min-h-11 shrink-0 sm:min-h-7"
						>
							{#if ignored}
								<Eye class="h-3.5 w-3.5" />
								{busy ? 'Updating…' : 'Resume'}
							{:else}
								<EyeOff class="h-3.5 w-3.5" />
								{busy ? 'Updating…' : 'Turn off'}
							{/if}
						</Button>
					</div>
				{/each}
			</div>
		</div>
	{/if}
</div>
