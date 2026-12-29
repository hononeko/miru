<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Check from '@lucide/svelte/icons/check';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminNotificationPolicyResponse,
		AdminNotificationTopicPolicyDto,
		NotificationDeliveryMode,
		NotificationTopic
	} from '$api/types';
	import {
		buildDeliveryModeOptions,
		NOTIFICATION_TOPIC_META
	} from '$components/miru/notificationCatalog';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
	import {
		createMiruQuery,
		invalidateMiruQueries,
		queryKeys
	} from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';

	let optimisticWebPushEnabled = $state<boolean | null>(null);
	let optimisticModes = $state<Partial<Record<NotificationTopic, NotificationDeliveryMode>>>({});
	let webPushError = $state<string | null>(null);
	let policyError = $state<string | null>(null);
	let savedLabel = $state<string | null>(null);
	let savedPulse = $state(0);
	let resetting = $state(false);
	let savedTimer: ReturnType<typeof setTimeout> | null = null;
	let writeChain: Promise<void> = Promise.resolve();
	let resetEpoch = 0;
	let webPushWriteSeq = 0;
	const topicWriteSeq = new Map<NotificationTopic, number>();

	onDestroy(() => {
		if (savedTimer !== null) {
			clearTimeout(savedTimer);
			savedTimer = null;
		}
	});

	const policyQuery = createMiruQuery<AdminNotificationPolicyResponse>(() => ({
		key: queryKeys.adminNotificationsPolicy(),
		cache: false,
		fallbackError: 'Failed to load notification policy.',
		fetcher: (signal) =>
			api.GET('/api/v1/admin/notifications/policy', { signal }).then(unwrap)
	}));

	const policy = $derived(policyQuery.data ?? null);
	const webPush = $derived(policy?.webPush ?? null);
	const webPushCanToggle = $derived(
		Boolean(webPush && webPush.envEnabled && webPush.encryptionKeyConfigured)
	);
	const displayedWebPushEnabled = $derived(
		optimisticWebPushEnabled ?? webPush?.policyEnabled ?? false
	);

	const visibleTopics = $derived.by<AdminNotificationTopicPolicyDto[]>(() => {
		const list = policy?.topics ?? [];
		return list.filter(
			(topic) =>
				!(topic.capabilityGate === 'sqlite_backups' && !topic.featureActive && !topic.customized)
		);
	});

	const viewerTopics = $derived(visibleTopics.filter((t) => t.audience === 'all_users'));
	const adminAlertTopics = $derived(
		visibleTopics.filter((t) => t.audience === 'admin' && t.group === 'alerts')
	);
	const adminActionTopics = $derived(
		visibleTopics.filter((t) => t.audience === 'admin' && t.group === 'actions')
	);

	function showSaved(message: string) {
		if (savedTimer !== null) clearTimeout(savedTimer);
		savedPulse = savedLabel !== null ? savedPulse + 1 : 1;
		savedLabel = message;
		savedTimer = setTimeout(() => {
			savedLabel = null;
			savedPulse = 0;
			savedTimer = null;
		}, 2500);
	}

	function clearOptimisticTopic(topic: NotificationTopic, seq: number, epoch: number) {
		if (epoch !== resetEpoch || topicWriteSeq.get(topic) !== seq) return;
		if (!(topic in optimisticModes)) return;
		const next = { ...optimisticModes };
		delete next[topic];
		optimisticModes = next;
	}

	function handleWebPushToggle(next: boolean) {
		if (!webPushCanToggle) return;
		const epoch = resetEpoch;
		const seq = ++webPushWriteSeq;
		webPushError = null;
		policyError = null;
		optimisticWebPushEnabled = next;

		writeChain = writeChain.then(async () => {
			try {
				const res = await api.PUT('/api/v1/admin/notifications/policy', {
					body: { webPushEnabled: next }
				});
				if (epoch !== resetEpoch) return;
				if (res.data) {
					policyQuery.setData(res.data);
					if (webPushWriteSeq === seq) {
						optimisticWebPushEnabled = null;
					}
					void invalidateMiruQueries(queryKeys.accountNotificationPreferences());
					void browserNotificationsStore.refreshServerConfig();
					showSaved(next ? 'Web Push enabled' : 'Web Push paused');
					return;
				}
				if (webPushWriteSeq === seq) optimisticWebPushEnabled = null;
				const err = new MiruApiError(res.response.status, res.error);
				webPushError = err.detail;
			} catch (err) {
				if (epoch !== resetEpoch) return;
				if (webPushWriteSeq === seq) optimisticWebPushEnabled = null;
				webPushError =
					err instanceof MiruApiError
						? err.detail
						: err instanceof Error
							? err.message
							: 'Failed to update Web Push policy.';
			}
		});
	}

	function handleTopicPolicyChange(
		topic: AdminNotificationTopicPolicyDto,
		nextMode: NotificationDeliveryMode
	) {
		const currentDisplayed = optimisticModes[topic.topic] ?? topic.policyMode;
		if (nextMode === currentDisplayed) return;

		const epoch = resetEpoch;
		const seq = (topicWriteSeq.get(topic.topic) ?? 0) + 1;
		topicWriteSeq.set(topic.topic, seq);
		policyError = null;
		optimisticModes = { ...optimisticModes, [topic.topic]: nextMode };

		writeChain = writeChain.then(async () => {
			try {
				const res = await api.PUT('/api/v1/admin/notifications/policy', {
					body: { topics: { [topic.topic]: nextMode } }
				});
				if (epoch !== resetEpoch) return;
				if (res.data) {
					policyQuery.setData(res.data);
					clearOptimisticTopic(topic.topic, seq, epoch);
					void invalidateMiruQueries(queryKeys.accountNotificationPreferences());
					showSaved('Policy saved');
					return;
				}
				clearOptimisticTopic(topic.topic, seq, epoch);
				const err = new MiruApiError(res.response.status, res.error);
				policyError = err.detail;
			} catch (err) {
				if (epoch !== resetEpoch) return;
				clearOptimisticTopic(topic.topic, seq, epoch);
				policyError =
					err instanceof MiruApiError
						? err.detail
						: err instanceof Error
							? err.message
							: 'Failed to update notification policy.';
			}
		});
	}

	async function handleResetPolicy() {
		if (resetting) return;
		resetting = true;
		webPushError = null;
		policyError = null;
		resetEpoch += 1;
		webPushWriteSeq += 1;
		for (const topic of topicWriteSeq.keys()) {
			topicWriteSeq.set(topic, (topicWriteSeq.get(topic) ?? 0) + 1);
		}
		optimisticWebPushEnabled = null;
		optimisticModes = {};

		const resetTask = writeChain.then(async () => {
			try {
				const updated = unwrap(await api.POST('/api/v1/admin/notifications/policy/reset'));
				policyQuery.setData(updated);
				optimisticWebPushEnabled = null;
				optimisticModes = {};
				void invalidateMiruQueries(queryKeys.accountNotificationPreferences());
				void browserNotificationsStore.refreshServerConfig();
				showSaved('Reset to defaults');
			} catch (err) {
				policyError =
					err instanceof MiruApiError
						? err.detail
						: err instanceof Error
							? err.message
							: 'Failed to reset notification policy.';
			} finally {
				resetting = false;
			}
		});
		writeChain = resetTask;
		await resetTask;
	}
</script>

{#snippet policyRow(topic: AdminNotificationTopicPolicyDto)}
	{@const meta = NOTIFICATION_TOPIC_META[topic.topic]}
	{@const displayedMode = optimisticModes[topic.topic] ?? topic.policyMode}
	<div
		data-testid={`admin-policy-row-${topic.topic}`}
		class="flex flex-col gap-3 py-3.5 first:pt-1 last:pb-1 sm:flex-row sm:items-center sm:justify-between sm:gap-4"
	>
		<div class="min-w-0 flex-1">
			<div class="flex flex-wrap items-center gap-2">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					{meta.title}
				</span>
				{#if !topic.featureActive}
					<Tag tone="neutral">Inactive</Tag>
				{/if}
				{#if displayedMode !== topic.defaultMode}
					<Tag tone="accent">Custom</Tag>
				{/if}
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				{meta.description}
			</p>
			{#if meta.adminPolicyHint}
				<p class="mt-0.5 text-xs text-fg-secondary text-pretty">
					{meta.adminPolicyHint}
				</p>
			{:else if meta.helperHint}
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					{meta.helperHint}
				</p>
			{/if}
		</div>

		<div class="flex shrink-0 items-center sm:justify-end">
			<SegmentedControl
				options={buildDeliveryModeOptions(topic.supportedModes)}
				value={displayedMode}
				onchange={(mode) => handleTopicPolicyChange(topic, mode)}
				label={meta.title}
				size="sm"
				surface="canvas"
				mobileTouchTarget
			/>
		</div>
	</div>
{/snippet}

{#if policyQuery.loading && !policy}
	<div role="status" aria-busy="true" class="flex flex-col gap-5">
		<span class="sr-only">Loading notification policy…</span>
		<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 sm:p-5">
			<Skeleton class="h-4 w-48" />
			<Skeleton tone="muted" class="h-3.5 w-full max-w-md" />
			<Skeleton class="h-12 w-full rounded-lg" />
		</div>
		<div class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4 sm:p-5">
			<Skeleton class="h-4 w-48" />
			<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
			<Skeleton class="h-14 w-full rounded-lg" />
			<Skeleton class="h-14 w-full rounded-lg" />
		</div>
	</div>
{:else if !policy && policyQuery.error}
	<div role="alert">
		<EmptyState
			icon={AlertTriangle}
			title="Unable to load notification policy"
			description={policyQuery.error}
			action={{
				label: 'Retry',
				onclick: () => void policyQuery.refetch()
			}}
		/>
	</div>
{:else if policy && webPush}
	<div class="flex flex-col gap-5">
		<!-- Card 1: Web Push Delivery (VAPID) -->
		<section
			aria-labelledby="admin-web-push-heading"
			data-testid="admin-web-push-section"
			class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex flex-col gap-1">
				<h2
					id="admin-web-push-heading"
					class="font-heading text-base font-semibold text-fg-primary text-balance"
				>
					Web Push Delivery (VAPID)
				</h2>
				<p class="text-xs text-fg-secondary text-pretty">
					Control outbound VAPID Web Push delivery without restarting Miru. Existing browser subscriptions stay registered while paused.
				</p>
			</div>

			{#if webPushError}
				<div
					role="alert"
					data-testid="admin-web-push-error"
					class="rounded-lg border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger text-pretty"
				>
					{webPushError}
				</div>
			{/if}

			<div class="flex items-center justify-between gap-3">
				<label
					for="admin-web-push-enabled"
					class={cn(
						'min-w-0 flex-1 py-1 select-none',
						webPushCanToggle ? 'cursor-pointer' : 'cursor-default'
					)}
				>
					<span class="flex flex-wrap items-center gap-2">
						<span
							id="admin-web-push-enabled-label"
							class="font-heading text-xs font-semibold text-fg-primary"
						>
							Enable Web Push for closed &amp; mobile PWAs
						</span>
						{#if !webPush.envEnabled}
							<Tag tone="neutral">Disabled by env</Tag>
						{:else if !webPush.encryptionKeyConfigured}
							<Tag tone="warning">Key missing</Tag>
						{:else if displayedWebPushEnabled}
							<Tag tone="success">Active</Tag>
						{:else}
							<Tag tone="neutral">Paused</Tag>
						{/if}
					</span>
					<span
						id="admin-web-push-enabled-desc"
						class="mt-0.5 block text-xs text-fg-muted text-pretty"
					>
						{#if !webPush.envEnabled}
							Disabled via <code class="font-mono text-fg-secondary">WEB_PUSH_ENABLED=false</code>.
						{:else if !webPush.encryptionKeyConfigured}
							Requires <code class="font-mono text-fg-secondary">MIRU_ENCRYPTION_KEY</code> to encrypt VAPID keys and push subscriptions.
						{:else if displayedWebPushEnabled}
							Deliver eligible alerts to subscribed phones and closed browsers. Hidden-tab alerts work on open tabs either way.
						{:else}
							Outbound Web Push relay calls are paused. Hidden-tab alerts still work while Miru is open.
						{/if}
					</span>
				</label>

				<Switch
					id="admin-web-push-enabled"
					size="md"
					checked={displayedWebPushEnabled}
					disabled={!webPushCanToggle}
					onCheckedChange={handleWebPushToggle}
					aria-labelledby="admin-web-push-enabled-label"
					aria-describedby="admin-web-push-enabled-desc"
				/>
			</div>

			{#if webPush.subject && webPush.envEnabled && webPush.encryptionKeyConfigured}
				<div class="flex flex-wrap items-center gap-x-2 gap-y-1 border-t border-border pt-3 text-xs">
					<span class="font-heading font-semibold text-fg-secondary">VAPID subject</span>
					<span class="font-mono text-fg-muted break-all">{webPush.subject}</span>
				</div>
			{/if}
		</section>

		<!-- Card 2: Issuance Policy by Event -->
		<section
			aria-labelledby="admin-topic-policy-heading"
			data-testid="admin-topic-policy-section"
			class="flex flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 dark:shadow-none"
		>
			<div class="flex flex-wrap items-start justify-between gap-3">
				<div class="flex min-w-0 max-w-2xl flex-col gap-1">
					<h2
						id="admin-topic-policy-heading"
						class="font-heading text-base font-semibold text-fg-primary text-balance"
					>
						Issuance Policy by Event
					</h2>
					<p class="text-xs text-fg-secondary text-pretty">
						Set the maximum delivery mode Miru may issue for each event. Accounts inherit these settings automatically and can opt out or narrow them in personal settings.
					</p>
				</div>

				{#if policy.hasCustomizations}
					<Button
						variant="outline"
						size="sm"
						disabled={resetting}
						onclick={() => void handleResetPolicy()}
						class="min-h-11 shrink-0 bg-surface sm:min-h-8"
					>
						<RotateCcw class="h-3.5 w-3.5" aria-hidden="true" />
						{resetting ? 'Resetting…' : 'Reset to defaults'}
					</Button>
				{/if}
			</div>

			<div class="flex flex-wrap items-center gap-x-4 gap-y-1 border-b border-border pb-3">
				<a
					href="/settings#notifications"
					class={cn(
						buttonVariants({ variant: 'ghost', size: 'sm' }),
						'-ml-3 min-h-11 sm:min-h-8'
					)}
				>
					Your personal preferences
					<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
				</a>
				<a
					href="/admin#webhooks"
					class={cn(
						buttonVariants({ variant: 'ghost', size: 'sm' }),
						'-ml-3 min-h-11 sm:ml-0 sm:min-h-8'
					)}
				>
					External webhooks
					<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
				</a>
			</div>

			<div class="flex flex-col gap-5">
				{#if viewerTopics.length > 0}
					<div class="flex flex-col gap-1">
						<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
							Viewer Notifications
						</h3>
						<div class="divide-y divide-border">
							{#each viewerTopics as topic (topic.topic)}
								{@render policyRow(topic)}
							{/each}
						</div>
					</div>
				{/if}

				{#if adminAlertTopics.length > 0}
					<div class="flex flex-col gap-1 border-t border-border pt-4">
						<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
							Admin Alerts &amp; Activity
						</h3>
						<div class="divide-y divide-border">
							{#each adminAlertTopics as topic (topic.topic)}
								{@render policyRow(topic)}
							{/each}
						</div>
					</div>
				{/if}

				{#if adminActionTopics.length > 0}
					<div class="flex flex-col gap-1 border-t border-border pt-4">
						<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
							Admin Background Actions
						</h3>
						<div class="divide-y divide-border">
							{#each adminActionTopics as topic (topic.topic)}
								{@render policyRow(topic)}
							{/each}
						</div>
					</div>
				{/if}
			</div>

			<!-- Persistent viewport-anchored instant-save & error feedback (matches SettingsPreferencesPanel) -->
			<div
				aria-live="polite"
				aria-atomic="true"
				data-testid="admin-policy-live-region"
				class={cn(
					'fixed right-4 bottom-[calc(5.625rem+env(safe-area-inset-bottom,0px))] z-40 flex max-w-[calc(100vw-2rem)] flex-col items-end gap-2 md:right-6 md:bottom-6',
					!savedLabel && !policyError && 'pointer-events-none'
				)}
			>
				{#if policyError}
					<div
						role="alert"
						data-testid="admin-policy-error"
						class="rounded-xl border border-danger/50 bg-danger-soft px-3.5 py-2.5 text-xs text-danger shadow-xl text-pretty"
					>
						{policyError}
					</div>
				{:else if savedLabel}
					<div
						class="inline-flex items-center gap-1 rounded-full border border-border-strong bg-surface/95 p-1 shadow-xl backdrop-blur-md"
					>
						{#key savedPulse}
							<span
								role="status"
								data-testid="admin-policy-saved"
								class={cn(
									'inline-flex h-8 shrink-0 items-center gap-1.5 rounded-full bg-success-soft pl-2.5 pr-3 font-heading text-xs font-semibold text-success',
									savedPulse > 1 ? 'animate-save-repulse' : 'animate-save-pulse'
								)}
							>
								<Check class="h-3.5 w-3.5 shrink-0" strokeWidth={2.25} aria-hidden="true" />
								<span>{savedLabel}</span>
							</span>
						{/key}
					</div>
				{/if}
			</div>
		</section>
	</div>
{/if}
