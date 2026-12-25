<script lang="ts">
	import { onDestroy, untrack } from 'svelte';
	import AlertTriangle from '@lucide/svelte/icons/alert-triangle';
	import Check from '@lucide/svelte/icons/check';
	import Copy from '@lucide/svelte/icons/copy';
	import ExternalLink from '@lucide/svelte/icons/external-link';
	import Loader2 from '@lucide/svelte/icons/loader-2';
	import { api, MiruApiError, unwrap } from '$api/client';
	import type {
		AdminServerStatusDto,
		DiscoveredServerLibraryDto,
		JellyfinQuickConnectPollResponse
	} from '$api/types';
	import Button, { buttonVariants } from '$components/ui/Button.svelte';
	import Tag from '$components/ui/Tag.svelte';
	import { copyTextWhenReady } from '$lib/clipboard';
	import { jellyfinQuickConnectTarget, jellyfinQuickConnectUrl } from '$lib/jellyfin';
	import { normalizeServerSlug, validateServerSlug } from '$lib/serverSlug';
	import { cn } from '$lib/utils';
	import LibraryProbeStep from './LibraryProbeStep.svelte';
	import ServerConnectedCard from './ServerConnectedCard.svelte';
	import {
		EMPTY_LIBRARY_SUMMARY,
		formatAddServerApiError,
		type JellyfinWizardStep,
		type LibraryStepSummary
	} from './types';

	type Props = {
		open: boolean;
		reconnectServer: AdminServerStatusDto | null;
		existingSlugs: ReadonlySet<string>;
		supportsHistoryExport: boolean;
		hadExistingServersOnOpen: boolean;
		onConnected: (notice: string) => void | Promise<void>;
		onClose: () => void;
		onBannerTransitionStart: () => void;
		onBannerTransitionEnd: () => void;
		step?: JellyfinWizardStep;
		error?: string | null;
		busy?: boolean;
		slugInvalid?: boolean;
		librarySummary?: LibraryStepSummary;
		doneServerRef?: string | null;
	};

	let {
		open,
		reconnectServer,
		existingSlugs,
		supportsHistoryExport,
		hadExistingServersOnOpen,
		onConnected,
		onClose,
		onBannerTransitionStart,
		onBannerTransitionEnd,
		step = $bindable<JellyfinWizardStep>('url'),
		error = $bindable<string | null>(null),
		busy = $bindable(false),
		slugInvalid = $bindable(false),
		librarySummary = $bindable<LibraryStepSummary>({ ...EMPTY_LIBRARY_SUMMARY }),
		doneServerRef = $bindable<string | null>(null)
	}: Props = $props();

	let urlInput = $state(untrack(() => reconnectServer?.baseUrl ?? ''));
	let externalUrlInput = $state(untrack(() => reconnectServer?.externalUrl ?? ''));
	let slugInput = $state('');
	let attemptedSubmit = $state(false);
	let attemptId = $state<string | null>(null);
	let code = $state('');
	let codeCopied = $state(false);
	let serverName = $state('');
	let serverVersion = $state<string | null>(null);
	let expiresAtMs = $state(0);
	let nowTickMs = $state(Date.now());
	let connectResult = $state<JellyfinQuickConnectPollResponse | null>(null);
	let quickConnectHref = $state<string | null>(null);
	let quickConnectTargetUrl = $state('');

	let probedLibraries = $state.raw<DiscoveredServerLibraryDto[]>([]);
	let probedLibrariesUnavailable = $state(false);
	let probedServerName = $state('');
	let probedServerBaseUrl = $state('');
	let excludedLibraryKeys = $state<Set<string>>(new Set());
	let libraryRescanning = $state(false);
	let lastSavedMonitoredCount = $state<number | null>(null);
	let lastSavedTotalLibraries = $state<number | null>(null);

	let flowToken = 0;
	let pollTimerId: ReturnType<typeof setInterval> | null = null;
	let countdownTimerId: ReturnType<typeof setInterval> | null = null;
	let copyResetTimerId: ReturnType<typeof setTimeout> | null = null;

	const slugError = $derived(validateServerSlug(slugInput, { existingSlugs }));

	const monitoredLibraryCount = $derived(
		probedLibraries.filter((lib) => !excludedLibraryKeys.has(lib.sectionKey)).length
	);

	const excludedLibraryCount = $derived(
		probedLibraries.filter((lib) => excludedLibraryKeys.has(lib.sectionKey)).length
	);

	const remainingCountdown = $derived.by(() => {
		const remainingSec = Math.max(0, Math.floor((expiresAtMs - nowTickMs) / 1000));
		const mins = Math.floor(remainingSec / 60);
		const secs = remainingSec % 60;
		return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
	});

	$effect(() => {
		busy = step === 'starting' || step === 'saving' || libraryRescanning;
		slugInvalid = Boolean(slugError);
		librarySummary = {
			total: probedLibraries.length,
			monitored: monitoredLibraryCount,
			excluded: excludedLibraryCount,
			unavailable: probedLibrariesUnavailable,
			rescanning: libraryRescanning
		};
		doneServerRef = connectResult?.slug ?? connectResult?.serverId ?? null;
	});

	function stopTimers() {
		if (pollTimerId !== null) {
			clearInterval(pollTimerId);
			pollTimerId = null;
		}
		if (countdownTimerId !== null) {
			clearInterval(countdownTimerId);
			countdownTimerId = null;
		}
		if (copyResetTimerId !== null) {
			clearTimeout(copyResetTimerId);
			copyResetTimerId = null;
		}
	}

	function invalidateFlow() {
		flowToken += 1;
		stopTimers();
	}

	function isActiveFlow(token: number): boolean {
		return token === flowToken && open;
	}

	function resetLibraryState() {
		probedLibraries = [];
		probedLibrariesUnavailable = false;
		probedServerName = '';
		probedServerBaseUrl = '';
		excludedLibraryKeys = new Set();
		libraryRescanning = false;
		lastSavedMonitoredCount = null;
		lastSavedTotalLibraries = null;
	}

	function cancelPendingAttempt() {
		const currentAttemptId = attemptId;
		if (!currentAttemptId || step !== 'libraries') return;
		attemptId = null;
		void api
			.DELETE('/api/v1/admin/jellyfin/quick-connect/{attemptId}', {
				params: { path: { attemptId: currentAttemptId } }
			})
			.catch(() => {
				// best-effort cleanup of pending Quick Connect attempt
			});
	}

	function selectedExclusionPayload(): { excludedSectionKeys?: string[] } {
		if (probedLibrariesUnavailable && probedLibraries.length === 0) return {};
		return { excludedSectionKeys: [...excludedLibraryKeys] };
	}

	export async function startQuickConnect(e?: SubmitEvent) {
		e?.preventDefault();
		attemptedSubmit = true;
		const url = urlInput.trim();
		const externalUrl = externalUrlInput.trim();
		const slug = normalizeServerSlug(slugInput);
		if (!url) {
			error = 'Enter your Jellyfin server URL.';
			return;
		}
		if (slugError) {
			error = slugError;
			return;
		}
		attemptedSubmit = false;
		invalidateFlow();
		const token = flowToken;
		step = 'starting';
		error = null;
		codeCopied = false;
		connectResult = null;
		quickConnectHref = null;
		quickConnectTargetUrl = '';

		let codeReady!: (value: string) => void;
		let codeFailed!: (reason: unknown) => void;
		const pendingCode = new Promise<string>((resolve, reject) => {
			codeReady = resolve;
			codeFailed = reject;
		});
		const copied = copyTextWhenReady(pendingCode);

		try {
			const started = unwrap(
				await api.POST('/api/v1/admin/jellyfin/quick-connect', {
					body: {
						baseUrl: url,
						deferSave: true,
						...(externalUrl ? { externalUrl } : {}),
						...(slug ? { slug } : {})
					}
				})
			);
			if (!isActiveFlow(token)) {
				codeFailed(new Error('Flow cancelled'));
				return;
			}
			codeReady(started.code);
			attemptId = started.attemptId;
			code = started.code;
			serverName = started.serverName;
			serverVersion = started.serverVersion ?? null;
			expiresAtMs = started.expiresAtMs;
			nowTickMs = Date.now();
			const targetUrl = jellyfinQuickConnectTarget(url, externalUrl);
			quickConnectTargetUrl = targetUrl;
			quickConnectHref = jellyfinQuickConnectUrl(targetUrl, started.code);
			step = 'waiting';

			void copied.then((ok) => {
				if (ok && isActiveFlow(token) && code === started.code) {
					codeCopied = true;
				}
			});

			countdownTimerId = setInterval(() => {
				if (!isActiveFlow(token)) {
					stopTimers();
					return;
				}
				nowTickMs = Date.now();
				if (nowTickMs >= expiresAtMs && step === 'waiting') {
					stopTimers();
					error = 'Quick Connect code expired. Start again to generate a new code.';
					step = 'expired';
				}
			}, 1000);

			pollTimerId = setInterval(() => {
				void pollOnce(token);
			}, 1500);
		} catch (err) {
			codeFailed(err);
			if (!isActiveFlow(token)) return;
			if (err instanceof MiruApiError) {
				error =
					err.status === 502 &&
					err.detail === "Upstream provider 'jellyfin' is currently unavailable"
						? 'Could not reach the Jellyfin server at that URL. Check the host, port, and network connectivity.'
						: formatAddServerApiError(err, 'Failed to start Jellyfin Quick Connect');
			} else {
				error = 'Failed to start Jellyfin Quick Connect';
			}
			step = 'url';
		}
	}

	async function pollOnce(token: number) {
		if (!isActiveFlow(token) || !attemptId || step !== 'waiting') return;
		try {
			const poll = unwrap(
				await api.GET('/api/v1/admin/jellyfin/quick-connect/{attemptId}', {
					params: { path: { attemptId } }
				})
			);
			if (!isActiveFlow(token) || step !== 'waiting') return;
			expiresAtMs = poll.expiresAtMs;
			if (poll.status === 'LIBRARIES_READY') {
				stopTimers();
				probedLibraries = poll.libraries ?? [];
				probedLibrariesUnavailable = poll.librariesFetchUnavailable ?? false;
				probedServerName = poll.serverName ?? serverName;
				probedServerBaseUrl = poll.baseUrl ?? urlInput.trim();
				excludedLibraryKeys = new Set(poll.existingExcludedSectionKeys ?? []);
				error = null;
				step = 'libraries';
			} else if (poll.status === 'AUTHORIZED') {
				stopTimers();
				attemptId = null;
				connectResult = poll;
				const name = poll.serverName ?? serverName;
				const slugSuffix = poll.slug ? ` (${poll.slug})` : '';
				await onConnected(`Connected Jellyfin server '${name}'${slugSuffix}.`);
				if (!isActiveFlow(token)) return;
				step = 'done';
			} else if (poll.status === 'EXPIRED') {
				stopTimers();
				attemptId = null;
				error = poll.message ?? 'Quick Connect code expired. Start again to generate a new code.';
				step = 'expired';
			} else if (poll.status === 'NOT_ADMIN' || poll.status === 'FAILED') {
				stopTimers();
				attemptId = null;
				error = poll.message ?? 'Failed to authorize Jellyfin Quick Connect.';
				step = 'error';
			}
		} catch (err) {
			if (!isActiveFlow(token)) return;
			stopTimers();
			error = formatAddServerApiError(err, 'Failed to poll Jellyfin Quick Connect');
			step = 'error';
		}
	}

	async function retryLibraryScan() {
		const currentAttemptId = attemptId;
		if (!currentAttemptId) return;
		const token = flowToken;
		libraryRescanning = true;
		error = null;
		try {
			const res = unwrap(
				await api.POST('/api/v1/admin/jellyfin/quick-connect/{attemptId}/libraries', {
					params: { path: { attemptId: currentAttemptId } }
				})
			);
			if (!isActiveFlow(token)) return;
			probedLibraries = res.libraries ?? [];
			probedLibrariesUnavailable = res.librariesFetchUnavailable ?? false;
			probedServerName = res.serverName ?? serverName;
			probedServerBaseUrl = res.baseUrl ?? urlInput.trim();
			excludedLibraryKeys = new Set(res.existingExcludedSectionKeys ?? []);
		} catch (err) {
			if (!isActiveFlow(token)) return;
			if (err instanceof MiruApiError && err.status === 409 && /expired/i.test(err.detail)) {
				attemptId = null;
				error = err.detail;
				step = 'expired';
			} else {
				error = formatAddServerApiError(err, 'Failed to scan Jellyfin libraries');
			}
		} finally {
			libraryRescanning = false;
		}
	}

	async function confirmConnect() {
		const currentAttemptId = attemptId;
		if (!currentAttemptId) return;
		const token = flowToken;
		const totalLibraries = !probedLibrariesUnavailable ? probedLibraries.length : null;
		const monitoredCount = totalLibraries !== null ? monitoredLibraryCount : null;
		step = 'saving';
		error = null;
		try {
			const completed = unwrap(
				await api.POST('/api/v1/admin/jellyfin/quick-connect/{attemptId}/complete', {
					params: { path: { attemptId: currentAttemptId } },
					body: selectedExclusionPayload()
				})
			);
			if (!isActiveFlow(token)) return;
			attemptId = null;
			connectResult = completed;
			lastSavedTotalLibraries = totalLibraries;
			lastSavedMonitoredCount = monitoredCount;
			const name = completed.serverName ?? serverName;
			const slugSuffix = completed.slug ? ` (${completed.slug})` : '';
			await onConnected(`Connected Jellyfin server '${name}'${slugSuffix}.`);
			if (!isActiveFlow(token)) return;
			step = 'done';
		} catch (err) {
			if (!isActiveFlow(token)) return;
			error = formatAddServerApiError(err, 'Failed to save Jellyfin server');
			if (err instanceof MiruApiError && err.status === 409 && /expired/i.test(err.detail)) {
				attemptId = null;
				step = 'expired';
			} else {
				step = 'libraries';
			}
		}
	}

	export function handleSubmit(e: SubmitEvent) {
		if (step === 'url') {
			void startQuickConnect(e);
		} else if (step === 'libraries') {
			e.preventDefault();
			void confirmConnect();
		}
	}

	export function changeUrl() {
		cancelPendingAttempt();
		invalidateFlow();
		resetLibraryState();
		error = null;
		step = 'url';
	}

	export function resetToUrl() {
		error = null;
		step = 'url';
	}

	export function getCarriedUrls(): { baseUrl: string; externalUrl: string } {
		return {
			baseUrl: urlInput.trim(),
			externalUrl: externalUrlInput.trim()
		};
	}

	async function copyCode() {
		if (!code) return;
		try {
			await navigator.clipboard.writeText(code);
			codeCopied = true;
			if (copyResetTimerId !== null) clearTimeout(copyResetTimerId);
			copyResetTimerId = setTimeout(() => {
				copyResetTimerId = null;
				codeCopied = false;
			}, 2500);
		} catch {
			// ignore clipboard permission issues
		}
	}

	$effect(() => {
		if (!open) {
			cancelPendingAttempt();
			invalidateFlow();
		}
	});

	onDestroy(() => {
		cancelPendingAttempt();
		invalidateFlow();
	});
</script>

{#if step === 'url'}
	<div class="flex flex-col gap-4">
		<label class="flex flex-col gap-1">
			<span class="font-heading text-xs font-semibold text-fg-primary">Jellyfin Server URL</span>
			<input
				id="jellyfin-server-url-input"
				type="url"
				name="jellyfin-server-url"
				autocomplete="url"
				spellcheck="false"
				required
				placeholder="http://192.168.1.50:8096"
				bind:value={urlInput}
				aria-invalid={attemptedSubmit && !urlInput.trim() ? 'true' : undefined}
				class={cn(
					'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
					attemptedSubmit && !urlInput.trim()
						? 'border-danger focus:border-danger focus:ring-danger/40'
						: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
				)}
			/>
			<span class="text-xs text-fg-muted text-pretty">
				Enter the base URL Miru should use to reach your Jellyfin server (<code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">http://</code> or <code class="rounded bg-elevated px-1 py-0.5 font-mono text-fg-secondary">https://</code>).
			</span>
		</label>

		<div class="flex flex-col gap-3.5 border-t border-border pt-4">
			<span class="font-heading text-xs font-semibold text-fg-secondary">Optional settings</span>
			{#if !reconnectServer}
				<label class="flex flex-col gap-1">
					<span class="font-heading text-xs font-semibold text-fg-primary">
						Custom Slug <span class="font-normal text-fg-muted">(optional)</span>
					</span>
					<input
						id="jellyfin-qc-slug-input"
						type="text"
						placeholder="e.g. jellyfin-studio"
						bind:value={slugInput}
						aria-invalid={slugError ? 'true' : undefined}
						aria-describedby="jellyfin-qc-slug-hint"
						class={cn(
							'rounded-lg border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:outline-none focus:ring-2',
							slugError
								? 'border-danger focus:border-danger focus:ring-danger/40'
								: 'border-input-border focus:border-focus-ring focus:ring-focus-ring'
						)}
					/>
					{#if slugError}
						<span id="jellyfin-qc-slug-hint" role="alert" class="text-xs text-danger">{slugError}</span>
					{:else}
						<span id="jellyfin-qc-slug-hint" class="text-xs text-fg-muted text-pretty">
							Persistent URL-safe identifier (auto-generated from server name if left blank).
						</span>
					{/if}
				</label>
			{/if}
			<label class="flex flex-col gap-1">
				<span class="font-heading text-xs font-semibold text-fg-primary">
					External URL <span class="font-normal text-fg-muted">(optional)</span>
				</span>
				<input
					id="jellyfin-qc-external-url-input"
					type="url"
					name="jellyfin-external-url"
					autocomplete="url"
					spellcheck="false"
					placeholder="https://jellyfin.example.com"
					bind:value={externalUrlInput}
					class="rounded-lg border border-input-border bg-canvas px-3 py-2 font-mono text-sm text-fg-primary placeholder:text-fg-muted focus:border-focus-ring focus:outline-none focus:ring-2 focus:ring-focus-ring"
				/>
				<span class="text-xs text-fg-muted text-pretty">
					Optional browser-reachable URL for Docker or Kubernetes setups where Miru connects via an internal address. Used for the Quick Connect link, &ldquo;Open in Jellyfin&rdquo; links, and webhooks.
				</span>
			</label>
		</div>
	</div>
{:else if step === 'starting'}
	<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
		<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
		<p class="font-heading text-sm font-semibold text-fg-primary">
			Connecting to Jellyfin &amp; generating Quick Connect code…
		</p>
	</div>
{:else if step === 'waiting'}
	<div class="flex flex-col gap-3.5 rounded-xl bg-elevated p-4">
		<div class="flex items-center justify-between gap-2">
			<div class="min-w-0">
				<p class="truncate font-heading text-sm font-semibold text-fg-primary">
					{serverName}
					{#if serverVersion}
						<span class="ml-1 font-mono text-xs font-normal text-fg-muted">v{serverVersion}</span>
					{/if}
				</p>
				<span class="mt-0.5 inline-flex items-center gap-1.5 text-xs text-fg-secondary">
					<Loader2 class="h-3 w-3 animate-spin text-accent-hi motion-reduce:animate-none" />
					Waiting for administrator approval…
				</span>
			</div>
			<Tag tone="accent" mono>{remainingCountdown}</Tag>
		</div>

		<div class="flex flex-col items-center gap-2.5 rounded-xl border border-border bg-canvas px-4 py-5 text-center">
			<span class="font-heading text-xs font-semibold text-fg-muted">Quick Connect code</span>
			<p
				data-testid="jellyfin-qc-code"
				class="select-all font-mono text-3xl font-bold tracking-[0.28em] tabular-nums text-accent-hi sm:text-4xl"
			>
				{code}
			</p>
			<Button variant="outline" size="sm" onclick={copyCode}>
				<span aria-hidden="true" class="miru-icon-swap h-3.5 w-3.5">
					<span class="miru-icon-swap-layer" data-active={codeCopied ? 'true' : 'false'}>
						<Check class="h-3.5 w-3.5 text-success" />
					</span>
					<span class="miru-icon-swap-layer" data-active={!codeCopied ? 'true' : 'false'}>
						<Copy class="h-3.5 w-3.5" />
					</span>
				</span>
				<span>{codeCopied ? 'Code Copied' : 'Copy Code'}</span>
			</Button>
		</div>

		{#if quickConnectHref}
			<div class="flex flex-col gap-1">
				<a
					href={quickConnectHref}
					target="_blank"
					rel="noopener noreferrer"
					class={buttonVariants({ variant: 'primary', size: 'md', class: 'w-full' })}
				>
					<ExternalLink class="h-3.5 w-3.5" />
					Open Jellyfin Quick Connect
				</a>
				<p class="truncate text-center font-mono text-xs text-fg-muted" title={quickConnectTargetUrl}>
					{quickConnectTargetUrl}
				</p>
			</div>
		{/if}

		<p class="text-xs leading-relaxed text-fg-secondary text-pretty">
			Approve the code in Jellyfin while signed in as an administrator. The Quick Connect page usually has the
			code filled in; if not, paste it{codeCopied ? ' from your clipboard' : ''}. You can also open your
			profile → Quick Connect in Jellyfin yourself.
		</p>
	</div>
{:else if step === 'expired'}
	<div class="flex flex-col items-center gap-3 rounded-xl bg-elevated px-5 py-6 text-center">
		<AlertTriangle class="h-6 w-6 text-warning" />
		<div class="max-w-sm">
			<p class="font-heading text-sm font-semibold text-fg-primary">Quick Connect Code Expired</p>
			<p role="alert" class="mt-1 text-xs text-fg-secondary text-pretty">
				{error ?? 'Quick Connect code expired. Start again to generate a new code.'}
			</p>
		</div>
	</div>
{:else if step === 'error'}
	<div
		class="animate-panel-in flex flex-col items-center gap-3 rounded-xl bg-danger-soft px-5 py-6 text-center"
	>
		<AlertTriangle class="h-6 w-6 text-danger" />
		<div class="max-w-sm">
			<p class="font-heading text-sm font-semibold text-fg-primary">Jellyfin Authorization Failed</p>
			<p role="alert" class="mt-1 text-xs text-danger text-pretty">
				{error ?? 'Failed to connect Jellyfin server.'}
			</p>
		</div>
	</div>
{:else if step === 'libraries'}
	<LibraryProbeStep
		mode="select"
		serverName={probedServerName}
		serverBaseUrl={probedServerBaseUrl}
		libraries={probedLibraries}
		excludedKeys={excludedLibraryKeys}
		librariesUnavailable={probedLibrariesUnavailable}
		rescanning={libraryRescanning}
		disabled={busy}
		onRetryScan={() => void retryLibraryScan()}
		onChangeExcludedKeys={(next) => {
			excludedLibraryKeys = next;
		}}
		{onBannerTransitionStart}
		{onBannerTransitionEnd}
	/>
{:else if step === 'saving'}
	<div class="flex flex-col items-center justify-center gap-3 py-10 text-center">
		<Loader2 class="h-6 w-6 animate-spin text-fg-secondary motion-reduce:animate-none" />
		<div class="space-y-1">
			<p class="font-heading text-sm font-semibold text-fg-primary">
				Saving encrypted credentials &amp; reloading…
			</p>
			<p class="text-xs text-fg-muted">
				Applying server configuration, library exclusions, and live telemetry.
			</p>
		</div>
	</div>
{:else if step === 'done' && connectResult}
	<ServerConnectedCard
		serverName={connectResult.serverName ?? serverName}
		baseUrl={connectResult.baseUrl ?? urlInput}
		slug={connectResult.slug ?? null}
		version={connectResult.serverVersion ?? serverVersion}
		hotReloaded={connectResult.hotReloaded ?? false}
		monitoredCount={lastSavedMonitoredCount}
		totalLibraries={lastSavedTotalLibraries}
		excludedFromServer={connectResult.excludedLibraryCount ?? undefined}
		showHistoryImportHandoff={!reconnectServer && supportsHistoryExport}
		{hadExistingServersOnOpen}
		{onClose}
	/>
{/if}
