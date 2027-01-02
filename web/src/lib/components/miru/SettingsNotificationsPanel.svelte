<script lang="ts">
	import { onDestroy } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import ArrowRight from '@lucide/svelte/icons/arrow-right';
	import Bell from '@lucide/svelte/icons/bell';
	import BellOff from '@lucide/svelte/icons/bell-off';
	import Info from '@lucide/svelte/icons/info';
	import Monitor from '@lucide/svelte/icons/monitor';
	import RotateCcw from '@lucide/svelte/icons/rotate-ccw';
	import Smartphone from '@lucide/svelte/icons/smartphone';
	import Trash2 from '@lucide/svelte/icons/trash-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AccountNotificationPreferencesResponse,
		AccountNotificationTopicPreferenceDto,
		NotificationDeliveryMode,
		NotificationTopic
	} from '$api/types';
	import { buttonVariants } from '$components/ui/Button.svelte';
	import Button from '$components/ui/Button.svelte';
	import EmptyState from '$components/ui/EmptyState.svelte';
	import SegmentedControl from '$components/ui/SegmentedControl.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import Switch from '$components/ui/Switch.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import Timestamp from '$components/ui/Timestamp.svelte';
	import {
		buildDeliveryModeOptions,
		formatDeliveryModeLabel,
		formatWebPushDisabledExplanation,
		NOTIFICATION_MODE_RANK,
		NOTIFICATION_TOPIC_META
	} from '$components/miru/notificationCatalog';
	import { browserNotificationsStore } from '$lib/notifications/browserNotifications.svelte';
	import {
		detectPushDeviceKind,
		formatPushDeviceLabel
	} from '$lib/notifications/pushDeviceLabel';
	import { createMiruQuery, queryKeys } from '$lib/query/createMiruQuery.svelte';
	import { cn } from '$lib/utils';
	import { authStore } from '$stores/auth.svelte';
	import { capabilitiesStore } from '$stores/capabilities.svelte';
	import { toastsStore } from '$stores/toasts.svelte';

	type Props = {
		active?: boolean;
	};

	let { active = true }: Props = $props();

	const TOPIC_TOAST_KEY = 'settings:notifications:topics';
	const DEVICE_TOAST_KEY = 'settings:notifications:device';
	const TEST_TOAST_KEY = 'settings:notifications:test';

	type InlineFeedback = { tone: 'warning' | 'error'; message: string };

	let browserNotifFeedback = $state<InlineFeedback | null>(null);
	let deviceError = $state<string | null>(null);
	let removingIds = $state<Record<string, boolean>>({});

	let optimisticModes = $state<Partial<Record<NotificationTopic, NotificationDeliveryMode>>>({});
	let policyDriftNotice = $state<string | null>(null);
	let resetting = $state(false);
	let writeChain: Promise<void> = Promise.resolve();
	let resetEpoch = 0;
	const topicWriteSeq = new Map<NotificationTopic, number>();

	$effect(() => {
		if (!active) return;
		return toastsStore.registerInlineScope('settings:notifications');
	});

	let activated = $state(false);
	let wasActive = false;
	$effect(() => {
		if (active && !activated) {
			activated = true;
		}
		const accountId = browserNotificationsStore.accountId;
		if (active && accountId && !wasActive) {
			wasActive = true;
			void browserNotificationsStore.refreshServerConfig();
		} else if (!active) {
			wasActive = false;
		}
	});

	onDestroy(() => {
		toastsStore.dismissByDedupeKey(TOPIC_TOAST_KEY, { onlyErrors: true });
	});

	const prefsQuery = createMiruQuery<AccountNotificationPreferencesResponse>(() => ({
		key: activated && authStore.authenticated ? queryKeys.accountNotificationPreferences() : null,
		enabled: activated && !authStore.loading && authStore.authenticated,
		cache: true,
		fallbackError: 'Failed to load notification preferences.',
		fetcher: (signal) =>
			api.GET('/api/v1/auth/me/notifications/preferences', { signal }).then(unwrap)
	}));

	const prefs = $derived(prefsQuery.data ?? null);
	const effectiveDisabledReason = $derived(
		browserNotificationsStore.disabledReason ?? prefs?.webPushDisabledReason ?? null
	);
	const disabledReasonHint = $derived(
		browserNotificationsStore.supported && browserNotificationsStore.permission !== 'denied'
			? formatWebPushDisabledExplanation(effectiveDisabledReason)
			: null
	);

	const visibleTopics = $derived.by<AccountNotificationTopicPreferenceDto[]>(() => {
		const list = prefs?.topics ?? [];
		if (authStore.isAdmin) {
			return list.filter(
				(topic) =>
					topic.featureActive ||
					topic.savedMode != null ||
					topic.clampedByPolicy ||
					topic.disabledByPolicy
			);
		}
		return list.filter((topic) => topic.audience === 'all_users' && topic.featureActive);
	});

	const alertTopics = $derived(visibleTopics.filter((topic) => topic.group === 'alerts'));
	const actionTopics = $derived(visibleTopics.filter((topic) => topic.group === 'actions'));

	const deviceDescription = $derived.by(() => {
		if (!browserNotificationsStore.supported) {
			return 'Not supported in this browser.';
		}
		if (browserNotificationsStore.permission === 'denied') {
			return 'Blocked in browser site settings — allow notifications for this site to enable.';
		}
		const closedPwaReady =
			browserNotificationsStore.serverPushEnabled && browserNotificationsStore.pushSupported;
		const requestsOn = !capabilitiesStore.loaded || capabilitiesStore.mediaRequestsEnabled;
		const issuesOn = !capabilitiesStore.loaded || capabilitiesStore.reportedIssuesEnabled;
		if (authStore.isAdmin) {
			const subjects: string[] = [];
			if (requestsOn) subjects.push('requests');
			if (issuesOn) subjects.push('reported issues');
			subjects.push('background tasks');
			const subjectText =
				subjects.length === 1
					? subjects[0]
					: subjects.length === 2
						? `${subjects[0]} and ${subjects[1]}`
						: `${subjects.slice(0, -1).join(', ')}, and ${subjects[subjects.length - 1]}`;
			return closedPwaReady
				? `Show OS alerts on this device for ${subjectText} — even when the installed PWA is closed.`
				: `Show OS alerts on this device for ${subjectText} while Miru is in a hidden tab.`;
		}
		if (requestsOn) {
			return closedPwaReady
				? 'Show OS alerts on this device when your requested titles become available — even when the installed PWA is closed.'
				: 'Show OS alerts on this device when your requested titles become available while Miru is in a hidden tab.';
		}
		return closedPwaReady
			? 'Show OS alerts on this device for enabled Miru notifications — even when the installed PWA is closed.'
			: 'Show OS alerts on this device for enabled Miru notifications while Miru is in a hidden tab.';
	});

	async function handleBrowserNotificationsToggle(next: boolean) {
		browserNotifFeedback = null;
		deviceError = null;
		const result = await browserNotificationsStore.setEnabled(next);
		if (next && result.permission === 'denied') {
			browserNotifFeedback = {
				tone: 'warning',
				message:
					'Notifications are blocked for this site. Allow them in your browser settings to enable.'
			};
		} else if (next && !result.enabled) {
			browserNotifFeedback = {
				tone: 'warning',
				message: 'Permission request was dismissed.'
			};
		} else if (browserNotificationsStore.lastPushSyncError) {
			browserNotifFeedback = {
				tone: 'warning',
				message: browserNotificationsStore.lastPushSyncError
			};
			if (next && result.enabled) {
				void browserNotificationsStore.refreshServerConfig();
			}
		} else if (next && result.enabled) {
			void browserNotificationsStore.refreshServerConfig();
		}
	}

	async function handleSendTestBrowserNotification() {
		browserNotifFeedback = null;
		const sent = await browserNotificationsStore.sendTest();
		if (sent) {
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title:
					browserNotificationsStore.lastTestVia === 'web_push'
						? 'Test Web Push sent'
						: 'Test notification sent',
				dedupeKey: TEST_TOAST_KEY,
				notifyInBackground: false
			});
		} else {
			browserNotifFeedback = {
				tone: 'error',
				message:
					browserNotificationsStore.lastTestError ??
					'Could not display a browser notification right now.'
			};
		}
	}

	async function handleRemoveDevice(subscriptionId: string, label: string, isCurrent: boolean) {
		if (removingIds[subscriptionId]) return;
		deviceError = null;
		removingIds = { ...removingIds, [subscriptionId]: true };
		try {
			const res = await browserNotificationsStore.removeSubscription(subscriptionId);
			if (!res.ok) {
				deviceError =
					res.errorDetail ??
					(res.status === 503
						? 'Push device changes are only accepted by the active leader instance.'
						: 'Could not remove this push device.');
				return;
			}
			toastsStore.push({
				variant: 'compact',
				tone: 'success',
				title: isCurrent
					? 'Removed this device from Web Push'
					: `Removed ${label} from Web Push`,
				dedupeKey: DEVICE_TOAST_KEY,
				notifyInBackground: false
			});
		} finally {
			const next = { ...removingIds };
			delete next[subscriptionId];
			removingIds = next;
		}
	}

	function clearOptimisticTopic(topic: NotificationTopic, seq: number, epoch: number) {
		if (epoch !== resetEpoch || topicWriteSeq.get(topic) !== seq) return;
		if (!(topic in optimisticModes)) return;
		const next = { ...optimisticModes };
		delete next[topic];
		optimisticModes = next;
	}

	function handleTopicModeChange(
		topic: AccountNotificationTopicPreferenceDto,
		nextMode: NotificationDeliveryMode
	) {
		if (resetting || topic.disabledByPolicy) return;
		if (NOTIFICATION_MODE_RANK[nextMode] > NOTIFICATION_MODE_RANK[topic.policyMode]) return;
		const currentDisplayed = optimisticModes[topic.topic] ?? topic.effectiveMode;
		if (nextMode === currentDisplayed) return;

		const epoch = resetEpoch;
		const seq = (topicWriteSeq.get(topic.topic) ?? 0) + 1;
		topicWriteSeq.set(topic.topic, seq);
		policyDriftNotice = null;
		optimisticModes = { ...optimisticModes, [topic.topic]: nextMode };

		writeChain = writeChain.then(async () => {
			try {
				const res = await api.PUT('/api/v1/auth/me/notifications/preferences', {
					body: { topics: { [topic.topic]: nextMode } }
				});
				if (epoch !== resetEpoch) return;
				if (res.data) {
					prefsQuery.setData(res.data);
					clearOptimisticTopic(topic.topic, seq, epoch);
					toastsStore.push({
						variant: 'compact',
						tone: 'success',
						title: 'Saved',
						dedupeKey: TOPIC_TOAST_KEY,
						notifyInBackground: false
					});
					return;
				}
				const status = res.response.status;
				const err = new MiruApiError(status, res.error);
				clearOptimisticTopic(topic.topic, seq, epoch);
				if (status === 409) {
					toastsStore.dismissByDedupeKey(TOPIC_TOAST_KEY, { onlyErrors: true });
					policyDriftNotice =
						'Server notification policy changed — your preferences have been refreshed.';
					await prefsQuery.refetch();
				} else {
					toastsStore.push({
						variant: 'default',
						tone: 'error',
						title: 'Couldn’t save notification preference',
						detail: err.detail,
						dedupeKey: TOPIC_TOAST_KEY,
						durationMs: null,
						notifyInBackground: false
					});
				}
			} catch (err) {
				if (epoch !== resetEpoch) return;
				clearOptimisticTopic(topic.topic, seq, epoch);
				if (err instanceof MiruApiError && err.status === 409) {
					toastsStore.dismissByDedupeKey(TOPIC_TOAST_KEY, { onlyErrors: true });
					policyDriftNotice =
						'Server notification policy changed — your preferences have been refreshed.';
					await prefsQuery.refetch();
				} else {
					const detail =
						err instanceof MiruApiError
							? err.detail
							: err instanceof Error
								? err.message
								: 'Failed to save notification preference.';
					toastsStore.push({
						variant: 'default',
						tone: 'error',
						title: 'Couldn’t save notification preference',
						detail,
						dedupeKey: TOPIC_TOAST_KEY,
						durationMs: null,
						notifyInBackground: false
					});
				}
			}
		});
	}

	async function handleResetPreferences() {
		if (resetting) return;
		resetting = true;
		policyDriftNotice = null;
		resetEpoch += 1;
		for (const topic of topicWriteSeq.keys()) {
			topicWriteSeq.set(topic, (topicWriteSeq.get(topic) ?? 0) + 1);
		}
		optimisticModes = {};

		const resetTask = writeChain.then(async () => {
			try {
				const updated = unwrap(await api.POST('/api/v1/auth/me/notifications/preferences/reset'));
				prefsQuery.setData(updated);
				optimisticModes = {};
				toastsStore.push({
					variant: 'compact',
					tone: 'success',
					title: 'Reset to defaults',
					dedupeKey: TOPIC_TOAST_KEY,
					notifyInBackground: false
				});
			} catch (err) {
				const detail =
					err instanceof MiruApiError
						? err.detail
						: err instanceof Error
							? err.message
							: 'Failed to reset notification preferences.';
				toastsStore.push({
					variant: 'default',
					tone: 'error',
					title: 'Couldn’t reset notification preferences',
					detail,
					dedupeKey: TOPIC_TOAST_KEY,
					durationMs: null,
					notifyInBackground: false
				});
			} finally {
				resetting = false;
			}
		});
		writeChain = resetTask;
		await resetTask;
	}
</script>

{#snippet topicRow(topic: AccountNotificationTopicPreferenceDto)}
	{@const meta = NOTIFICATION_TOPIC_META[topic.topic]}
	{@const displayedMode = optimisticModes[topic.topic] ?? topic.effectiveMode}
	{@const limitedBelowFull =
		!topic.disabledByPolicy &&
		topic.supportedModes.includes('in_app_and_push') &&
		topic.policyMode === 'in_app'}
	<div
		data-testid={`notification-topic-row-${topic.topic}`}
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
				{#if topic.savedMode != null && !topic.disabledByPolicy}
					<Tag tone="accent">Custom</Tag>
				{/if}
			</div>
			<p class="mt-0.5 text-xs text-fg-muted text-pretty">
				{meta.description}
			</p>
			{#if meta.helperHint && authStore.isAdmin}
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					{meta.helperHint}
				</p>
			{/if}
			{#if limitedBelowFull}
				<p class="mt-1 text-xs text-fg-secondary text-pretty">
					Limited to {formatDeliveryModeLabel(topic.policyMode)} by server policy.
				</p>
			{/if}
			{#if topic.clampedByPolicy && !topic.disabledByPolicy}
				<p class="mt-0.5 text-xs text-fg-muted text-pretty">
					Your saved choice is higher than the current server ceiling.
				</p>
			{/if}
		</div>

		<div class="flex shrink-0 items-center sm:justify-end">
			{#if topic.disabledByPolicy}
				<Tag tone="neutral">
					{authStore.isAdmin ? 'Off · Disabled by policy' : 'Disabled by server administrator'}
				</Tag>
			{:else}
				<SegmentedControl
					options={buildDeliveryModeOptions(topic.supportedModes, topic.policyMode).map((opt) =>
						resetting ? { ...opt, disabled: true } : opt
					)}
					value={displayedMode}
					onchange={(mode) => handleTopicModeChange(topic, mode)}
					label={meta.title}
					size="sm"
					surface="canvas"
					mobileTouchTarget
				/>
			{/if}
		</div>
	</div>
{/snippet}

<div class="grid grid-cols-1 gap-5 xl:grid-cols-12 xl:items-start">
	<!-- Card 1: This Device & Push Subscriptions -->
	<section
		aria-labelledby="settings-device-notifications-heading"
		data-testid="settings-notifications-section"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 xl:col-span-5 dark:shadow-none"
	>
		<div class="flex flex-col gap-1">
			<h2
				id="settings-device-notifications-heading"
				class="font-heading text-base font-semibold text-fg-primary text-balance"
			>
				This Device &amp; Push Subscriptions
			</h2>
			<p class="text-xs text-fg-secondary text-pretty">
				Device-local browser alerts and registered Web Push devices for your account.
			</p>
		</div>

		<div class="flex items-center justify-between gap-3">
			<label
				for="settings-browser-notifications"
				class="min-w-0 flex-1 cursor-pointer py-1 select-none"
			>
				<span class="flex flex-wrap items-center gap-2">
					<span
						id="settings-browser-notifications-label"
						class="font-heading text-xs font-semibold text-fg-primary"
					>
						Browser notifications on this device
					</span>
					{#if browserNotificationsStore.permission === 'denied'}
						<Tag tone="warning">Blocked</Tag>
					{:else if !browserNotificationsStore.supported}
						<Tag tone="neutral">Unsupported</Tag>
					{:else if browserNotificationsStore.active && browserNotificationsStore.pushSubscribed}
						<Tag tone="success">Web Push</Tag>
					{:else if effectiveDisabledReason === 'admin_policy_disabled'}
						<Tag tone="neutral">Web Push paused</Tag>
					{/if}
				</span>
				<span
					id="settings-browser-notifications-desc"
					class="mt-0.5 block text-xs text-fg-muted text-pretty"
				>
					{deviceDescription}
				</span>
			</label>
			<Switch
				id="settings-browser-notifications"
				size="md"
				checked={browserNotificationsStore.enabled}
				disabled={!browserNotificationsStore.supported ||
					browserNotificationsStore.permission === 'denied' ||
					browserNotificationsStore.requesting}
				onCheckedChange={(next) => void handleBrowserNotificationsToggle(next)}
				aria-labelledby="settings-browser-notifications-label"
				aria-describedby="settings-browser-notifications-desc"
			/>
		</div>

		{#if disabledReasonHint}
			<p
				data-testid="settings-web-push-disabled-hint"
				class="flex items-start gap-2 rounded-lg bg-elevated px-3 py-2.5 text-xs text-fg-secondary text-pretty"
			>
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-fg-muted" aria-hidden="true" />
				<span>{disabledReasonHint}</span>
			</p>
		{/if}

		{#if browserNotificationsStore.isIosNonStandalone}
			<p class="text-xs text-fg-muted text-pretty">
				On iOS, add Miru to your Home Screen first to receive background push notifications.
			</p>
		{/if}

		{#if browserNotificationsStore.active}
			<div class="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
				<span class="text-xs text-fg-muted text-pretty">
					{#if browserNotificationsStore.pushSubscribed}
						Active on this device via Web Push. In-app toasts still appear while Miru is open.
					{:else}
						Device-only setting. Alerts appear when Miru is in a hidden tab.
					{/if}
				</span>
				<Button
					variant="outline"
					size="sm"
					disabled={browserNotificationsStore.sendingTest}
					onclick={() => void handleSendTestBrowserNotification()}
					data-testid="settings-browser-notifications-test"
					class="min-h-11 shrink-0 bg-surface sm:min-h-8"
				>
					<Bell class="h-3.5 w-3.5 text-fg-secondary" aria-hidden="true" />
					{browserNotificationsStore.sendingTest ? 'Sending…' : 'Send test'}
				</Button>
			</div>
		{/if}

		{#if browserNotifFeedback}
			<div
				role={browserNotifFeedback.tone === 'error' ? 'alert' : 'status'}
				class={cn(
					'flex items-start gap-2 rounded-lg border px-3 py-2 text-xs text-pretty',
					browserNotifFeedback.tone === 'error'
						? 'border-danger/50 bg-danger-soft text-danger'
						: 'border-warning/45 bg-warning-soft text-warning'
				)}
			>
				<AlertTriangle class="mt-0.5 h-3.5 w-3.5 shrink-0" aria-hidden="true" />
				<span>{browserNotifFeedback.message}</span>
			</div>
		{/if}

		{#if browserNotificationsStore.subscriptions.length > 0}
			<div class="flex flex-col gap-2.5 border-t border-border pt-4">
				<div class="flex items-center justify-between gap-2">
					<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
						Registered push devices
					</h3>
					<Tag mono tone="neutral">{browserNotificationsStore.subscriptions.length}</Tag>
				</div>

				{#if deviceError}
					<div
						role="alert"
						class="rounded-lg border border-danger/50 bg-danger-soft px-3 py-2 text-xs text-danger text-pretty"
					>
						{deviceError}
					</div>
				{/if}

				<ul aria-label="Registered push devices" class="flex flex-col gap-2">
					{#each browserNotificationsStore.subscriptions as sub (sub.id)}
						{@const deviceLabel = formatPushDeviceLabel(sub.userAgent)}
						{@const deviceKind = detectPushDeviceKind(sub.userAgent)}
						{@const isCurrentDevice =
							browserNotificationsStore.currentEndpointHash !== null &&
							sub.endpointHash === browserNotificationsStore.currentEndpointHash}
						{@const isRemoving = Boolean(removingIds[sub.id])}
						<li
							data-testid={`push-device-row-${sub.id}`}
							data-device-kind={deviceKind}
							class="flex flex-wrap items-center justify-between gap-2 rounded-lg bg-elevated px-3 py-2.5"
						>
							<div class="flex min-w-0 flex-1 items-start gap-2.5">
								{#if deviceKind === 'mobile'}
									<Smartphone
										class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted"
										aria-hidden="true"
									/>
								{:else}
									<Monitor
										class="mt-0.5 h-4 w-4 shrink-0 text-fg-muted"
										aria-hidden="true"
									/>
								{/if}
								<div class="min-w-0">
									<div class="flex flex-wrap items-center gap-1.5">
										<span class="font-heading text-xs font-semibold text-fg-primary">
											{deviceLabel}
										</span>
										{#if isCurrentDevice}
											<Tag tone="accent">This device</Tag>
										{/if}
									</div>
									<p class="mt-0.5 text-xs text-fg-muted">
										{#if sub.lastSuccessAtMs}
											Last delivered <Timestamp at={sub.lastSuccessAtMs} />
										{:else}
											Added <Timestamp at={sub.createdAtMs} />
										{/if}
									</p>
								</div>
							</div>

							<Button
								variant="ghost"
								size="sm"
								disabled={isRemoving}
								aria-label={`Remove ${deviceLabel}${isCurrentDevice ? ' (this device)' : ''}`}
								onclick={() => void handleRemoveDevice(sub.id, deviceLabel, isCurrentDevice)}
								class="min-h-11 shrink-0 text-fg-secondary hover:bg-danger-soft hover:text-danger sm:min-h-8"
							>
								<Trash2 class="h-3.5 w-3.5" aria-hidden="true" />
								{isRemoving ? 'Removing…' : 'Remove'}
							</Button>
						</li>
					{/each}
				</ul>
			</div>
		{/if}
	</section>

	<!-- Card 2: Notification Preferences (All Devices) -->
	<section
		aria-labelledby="settings-topic-preferences-heading"
		data-testid="settings-topic-preferences-section"
		class="flex min-w-0 flex-col gap-4 rounded-xl border border-border bg-surface p-4 shadow-xs sm:p-5 xl:col-span-7 dark:shadow-none"
	>
		<div class="flex flex-wrap items-start justify-between gap-3">
			<div class="flex min-w-0 max-w-xl flex-1 flex-col gap-1">
				<h2
					id="settings-topic-preferences-heading"
					class="font-heading text-base font-semibold text-fg-primary text-balance"
				>
					Notification Preferences
				</h2>
				<p class="text-xs text-fg-secondary text-pretty">
					Choose how Miru notifies you for each event across all your devices. Changes save immediately.
				</p>
			</div>

			{#if prefs?.hasCustomizations && visibleTopics.length > 0}
				<Button
					variant="outline"
					size="sm"
					disabled={resetting}
					onclick={() => void handleResetPreferences()}
					class="min-h-11 shrink-0 bg-surface sm:min-h-8"
				>
					<RotateCcw class="h-3.5 w-3.5" aria-hidden="true" />
					{resetting ? 'Resetting…' : 'Reset to defaults'}
				</Button>
			{/if}
		</div>

		{#if authStore.isAdmin}
			<div class="flex flex-wrap items-center gap-x-4 gap-y-1 border-b border-border pb-3">
				<a
					href="/admin#notifications"
					class={cn(
						buttonVariants({ variant: 'ghost', size: 'sm' }),
						'-ml-3 min-h-11 sm:min-h-8'
					)}
				>
					Server policy
					<ArrowRight class="h-3.5 w-3.5" aria-hidden="true" />
				</a>
			</div>
		{/if}

		{#if policyDriftNotice}
			<div
				role="status"
				data-testid="notification-policy-drift-notice"
				class="flex items-start gap-2 rounded-lg bg-elevated px-3.5 py-2.5 text-xs text-fg-secondary text-pretty"
			>
				<Info class="mt-0.5 h-3.5 w-3.5 shrink-0 text-accent-hi" aria-hidden="true" />
				<span>{policyDriftNotice}</span>
			</div>
		{/if}

		{#if prefsQuery.loading && !prefs}
			<div role="status" aria-busy="true" class="flex flex-col gap-3">
				<span class="sr-only">Loading notification preferences…</span>
				<Skeleton class="h-12 w-full rounded-lg" />
				<Skeleton class="h-12 w-full rounded-lg" />
				<Skeleton tone="muted" class="h-12 w-full rounded-lg" />
			</div>
		{:else if !prefs && prefsQuery.error}
			<div role="alert">
				<EmptyState
					compact
					icon={AlertTriangle}
					title="Unable to load notification preferences"
					description={prefsQuery.error}
					action={{
						label: 'Retry',
						onclick: () => void prefsQuery.refetch()
					}}
				/>
			</div>
		{:else if visibleTopics.length === 0}
			<EmptyState
				compact
				icon={BellOff}
				title="No notification events are active on this server yet"
				description={authStore.isAdmin
					? 'Connect a media request or issue source, or configure defaults in Server policy.'
					: 'When features like media requests are enabled, you can choose how you’re notified here.'}
			/>
		{:else if authStore.isAdmin}
			<div class="flex flex-col gap-5">
				{#if alertTopics.length > 0}
					<div class="flex flex-col gap-1">
						<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
							Alerts &amp; Activity
						</h3>
						<div class="divide-y divide-border">
							{#each alertTopics as topic (topic.topic)}
								{@render topicRow(topic)}
							{/each}
						</div>
					</div>
				{/if}

				{#if actionTopics.length > 0}
					<div class="flex flex-col gap-1 border-t border-border pt-4">
						<h3 class="font-heading text-sm font-semibold text-fg-primary text-balance">
							Background Actions
						</h3>
						<div class="divide-y divide-border">
							{#each actionTopics as topic (topic.topic)}
								{@render topicRow(topic)}
							{/each}
						</div>
					</div>
				{/if}
			</div>
		{:else}
			<div class="divide-y divide-border">
				{#each visibleTopics as topic (topic.topic)}
					{@render topicRow(topic)}
				{/each}
			</div>
		{/if}
	</section>
</div>
