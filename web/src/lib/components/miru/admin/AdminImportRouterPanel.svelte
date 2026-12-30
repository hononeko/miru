<script lang="ts" module>
	export {
		buildAdminImportUrl,
		parseAdminImportSource,
		readAdminImportServerFromUrl,
		readAdminImportSourceFromUrl,
		type AdminImportSource
	} from '$lib/admin/importSource';

	const loadServerHistoryImportPanel = () =>
		import('$components/miru/ServerHistoryImportPanel.svelte');
	const loadTautulliImportPanel = () => import('$components/miru/TautulliImportPanel.svelte');
	const loadJellystatImportPanel = () => import('$components/miru/JellystatImportPanel.svelte');
	const loadTracearrImportPanel = () => import('$components/miru/TracearrImportPanel.svelte');
	const loadPlaybackReportingImportPanel = () =>
		import('$components/miru/PlaybackReportingImportPanel.svelte');
	const loadStreamystatsImportPanel = () =>
		import('$components/miru/StreamystatsImportPanel.svelte');
	const loadDuplicateReconciliationPanel = () =>
		import('$components/miru/DuplicateReconciliationPanel.svelte');
</script>

<script lang="ts">
	import { tick, untrack } from 'svelte';
	import { pushState, replaceState } from '$app/navigation';
	import { page } from '$app/state';
	import Layers from '@lucide/svelte/icons/layers';
	import type { AdminServerStatusDto } from '$api/types';
	import LazyLoadFallback from '$components/ui/LazyLoadFallback.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { buildAdminImportUrl, type AdminImportSource } from '$lib/admin/importSource';
	import { createLazyComponent } from '$lib/lazyComponent.svelte';
	import { prefersReducedMotion } from '$lib/motion';

	const IMPORT_SOURCE_TABS: ReadonlyArray<{ value: AdminImportSource; label: string }> = [
		{ value: 'server', label: 'Media Server' },
		{ value: 'tautulli', label: 'Tautulli' },
		{ value: 'jellystat', label: 'Jellystat' },
		{ value: 'tracearr', label: 'Tracearr' },
		{ value: 'playback-reporting', label: 'Playback Reporting' },
		{ value: 'streamystats', label: 'Streamystats' }
	];
	const ALL_IMPORT_TABS: ReadonlyArray<AdminImportSource> = [
		'server',
		'tautulli',
		'jellystat',
		'tracearr',
		'playback-reporting',
		'streamystats',
		'reconcile'
	];

	type Props = {
		active: boolean;
		animateTabPanel: boolean;
		mobilePicker?: boolean;
		servers: ReadonlyArray<AdminServerStatusDto>;
		importDefaultResolved: boolean;
		importSource: AdminImportSource;
		importSourceExplicit: boolean;
		importServerRef: string | null;
		onActivityChange: (active: boolean) => void;
		onNavigateToBackups: () => void;
		onImportCompleted: () => Promise<void>;
	};

	let {
		active,
		animateTabPanel,
		mobilePicker = false,
		servers,
		importDefaultResolved,
		importSource = $bindable<AdminImportSource>('server'),
		importSourceExplicit = $bindable(false),
		importServerRef = $bindable<string | null>(null),
		onActivityChange,
		onNavigateToBackups,
		onImportCompleted
	}: Props = $props();

	const serverHistoryImportPanel = createLazyComponent(loadServerHistoryImportPanel);
	const tautulliImportPanel = createLazyComponent(loadTautulliImportPanel);
	const jellystatImportPanel = createLazyComponent(loadJellystatImportPanel);
	const tracearrImportPanel = createLazyComponent(loadTracearrImportPanel);
	const playbackReportingImportPanel = createLazyComponent(loadPlaybackReportingImportPanel);
	const streamystatsImportPanel = createLazyComponent(loadStreamystatsImportPanel);
	const duplicateReconciliationPanel = createLazyComponent(loadDuplicateReconciliationPanel);

	let importTablistEl = $state<HTMLDivElement | null>(null);
	let importTabButtons = $state<(HTMLButtonElement | null)[]>([]);
	let visitedImportSources = $state<Record<AdminImportSource, boolean>>(
		untrack(() => ({
			server: importDefaultResolved && importSource === 'server',
			tautulli: importDefaultResolved && importSource === 'tautulli',
			jellystat: importDefaultResolved && importSource === 'jellystat',
			tracearr: importDefaultResolved && importSource === 'tracearr',
			'playback-reporting': importDefaultResolved && importSource === 'playback-reporting',
			streamystats: importDefaultResolved && importSource === 'streamystats',
			reconcile: importDefaultResolved && importSource === 'reconcile'
		}))
	);
	let importActivityBySource = $state<Record<AdminImportSource, boolean>>({
		server: false,
		tautulli: false,
		jellystat: false,
		tracearr: false,
		'playback-reporting': false,
		streamystats: false,
		reconcile: false
	});

	function revealTabInTablist(btn: HTMLButtonElement | null | undefined) {
		const list = importTablistEl;
		if (!list || !btn || typeof list.scrollTo !== 'function') return;
		const fadePad = 24;
		const listRect = list.getBoundingClientRect();
		const btnRect = btn.getBoundingClientRect();
		if (listRect.width <= 0 || btnRect.width <= 0) return;
		let nextScrollLeft: number | null = null;
		if (btnRect.left < listRect.left + fadePad) {
			nextScrollLeft = Math.max(0, list.scrollLeft - (listRect.left + fadePad - btnRect.left));
		} else if (btnRect.right > listRect.right - fadePad) {
			nextScrollLeft = list.scrollLeft + (btnRect.right - (listRect.right - fadePad));
		}
		if (nextScrollLeft !== null) {
			list.scrollTo({
				left: nextScrollLeft,
				behavior: prefersReducedMotion() ? 'auto' : 'smooth'
			});
		}
	}

	$effect(() => {
		if (!active) return;
		const idx = ALL_IMPORT_TABS.indexOf(importSource);
		if (idx < 0) return;
		void tick().then(() => {
			revealTabInTablist(importTabButtons[idx]);
		});
	});

	$effect(() => {
		if (importDefaultResolved && !visitedImportSources[importSource]) {
			visitedImportSources = { ...visitedImportSources, [importSource]: true };
		}
	});

	$effect(() => {
		if (visitedImportSources.server) {
			void serverHistoryImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.tautulli) {
			void tautulliImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.jellystat) {
			void jellystatImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.tracearr) {
			void tracearrImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources['playback-reporting']) {
			void playbackReportingImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.streamystats) {
			void streamystatsImportPanel.load();
		}
	});

	$effect(() => {
		if (visitedImportSources.reconcile) {
			void duplicateReconciliationPanel.load();
		}
	});

	function setImportSourceActivity(source: AdminImportSource, sourceActive: boolean) {
		if (importActivityBySource[source] === sourceActive) return;
		const next = { ...importActivityBySource, [source]: sourceActive };
		importActivityBySource = next;
		onActivityChange(
			next.server ||
				next.tautulli ||
				next.jellystat ||
				next.tracearr ||
				next['playback-reporting'] ||
				next.streamystats ||
				next.reconcile
		);
	}

	function syncImportUrl(targetUrl: string) {
		let state: App.PageState = {};
		try {
			state = page.state ?? {};
		} catch {
			// Router may be inactive in isolated unit tests
		}
		try {
			if (typeof replaceState === 'function') {
				void Promise.resolve(replaceState(targetUrl, state)).catch(() => {});
			}
		} catch {
			// Router may be inactive in isolated unit tests
		}
	}

	function selectImportSource(next: AdminImportSource) {
		const changed = next !== importSource;
		importSourceExplicit = true;
		importSource = next;
		if (!visitedImportSources[next]) {
			visitedImportSources = { ...visitedImportSources, [next]: true };
		}
		if (typeof window !== 'undefined' && active) {
			const targetUrl = buildAdminImportUrl(next, next === 'server' ? importServerRef : null);
			if (changed) {
				if (typeof pushState === 'function') {
					void Promise.resolve(pushState(targetUrl, {})).catch(() => {});
				}
			} else {
				syncImportUrl(targetUrl);
			}
		}
	}

	function handleImportTabKeydown(event: KeyboardEvent, current: AdminImportSource) {
		const index = ALL_IMPORT_TABS.indexOf(current);
		if (index < 0) return;
		const last = ALL_IMPORT_TABS.length - 1;
		const nextIndex =
			event.key === 'ArrowRight' || event.key === 'ArrowDown'
				? (index + 1) % ALL_IMPORT_TABS.length
				: event.key === 'ArrowLeft' || event.key === 'ArrowUp'
					? (index - 1 + ALL_IMPORT_TABS.length) % ALL_IMPORT_TABS.length
					: event.key === 'Home'
						? 0
						: event.key === 'End'
							? last
							: -1;
		if (nextIndex < 0) return;
		event.preventDefault();
		const target = ALL_IMPORT_TABS[nextIndex];
		selectImportSource(target);
		importTabButtons[nextIndex]?.focus();
	}

	function handleImportServerRefChange(nextRef: string) {
		const trimmed = nextRef.trim() || null;
		if (trimmed === importServerRef) return;
		importServerRef = trimmed;
		if (typeof window !== 'undefined' && active && importSource === 'server') {
			syncImportUrl(buildAdminImportUrl('server', trimmed));
		}
	}
</script>

<div
	role={mobilePicker ? undefined : 'tabpanel'}
	id="admin-panel-import"
	aria-labelledby={mobilePicker ? undefined : 'admin-tab-import'}
	hidden={!active}
	class={active
		? animateTabPanel
			? 'animate-panel-in flex flex-col gap-4'
			: 'flex flex-col gap-4'
		: 'hidden'}
>
	<div class="flex flex-col gap-2">
		<div
			bind:this={importTablistEl}
			role="tablist"
			aria-label="History import and cleanup"
			class="miru-no-scrollbar miru-scroll-fade-x flex scroll-px-6 items-center gap-1 overflow-x-auto border-b border-border"
		>
			{#each IMPORT_SOURCE_TABS as tab, idx (tab.value)}
				{@const isTabActive = importSource === tab.value}
				{@const hasActivity = importActivityBySource[tab.value]}
				<button
					bind:this={importTabButtons[idx]}
					type="button"
					id={`import-tab-${tab.value}`}
					role="tab"
					aria-selected={isTabActive}
					aria-controls={`import-panel-${tab.value}`}
					tabindex={isTabActive ? 0 : -1}
					onclick={() => selectImportSource(tab.value)}
					onkeydown={(e) => handleImportTabKeydown(e, tab.value)}
					class={isTabActive
						? 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-accent px-3 py-2 font-heading text-xs font-semibold whitespace-nowrap text-accent-hi transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'
						: 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-transparent px-3 py-2 font-heading text-xs font-medium whitespace-nowrap text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'}
				>
					<span class="miru-reserve-bold" data-text={tab.label}><span>{tab.label}</span></span>
					{#if hasActivity}
						<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
						<span class="sr-only">(active job)</span>
					{/if}
				</button>
			{/each}

			<span aria-hidden="true" class="mx-1.5 h-5 w-px shrink-0 bg-border"></span>

			<button
				bind:this={importTabButtons[IMPORT_SOURCE_TABS.length]}
				type="button"
				id="import-tab-reconcile"
				role="tab"
				aria-selected={importSource === 'reconcile'}
				aria-controls="import-panel-reconcile"
				tabindex={importSource === 'reconcile' ? 0 : -1}
				onclick={() => selectImportSource('reconcile')}
				onkeydown={(e) => handleImportTabKeydown(e, 'reconcile')}
				class={importSource === 'reconcile'
					? 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-accent px-3 py-2 font-heading text-xs font-semibold whitespace-nowrap text-accent-hi transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'
					: 'relative inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 border-b-2 border-transparent px-3 py-2 font-heading text-xs font-medium whitespace-nowrap text-fg-secondary transition-colors hover:border-border-strong hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus-ring sm:min-h-9'}
			>
				<Layers aria-hidden="true" class="h-3.5 w-3.5 shrink-0" />
				<span class="miru-reserve-bold" data-text="Deduplicate"><span>Deduplicate</span></span>
				{#if importActivityBySource.reconcile}
					<span aria-hidden="true" class="h-1.5 w-1.5 shrink-0 rounded-full bg-primary"></span>
					<span class="sr-only">(active preview or cleanup)</span>
				{/if}
			</button>
		</div>

		<p class="max-w-2xl text-xs text-fg-muted text-pretty">
			Recommended order: import third-party history (Tautulli, Jellystat, Tracearr, Playback Reporting, or Streamystats) first for full telemetry, backfill missing plays from Media Server, then run Deduplicate.
		</p>
	</div>

	{#if !importDefaultResolved}
		<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
			<span class="sr-only">Loading import options…</span>
			<Skeleton class="h-4 w-44" />
			<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
			<Skeleton tone="muted" class="h-9 w-64" />
		</div>
	{/if}

	<div
		role="tabpanel"
		id="import-panel-server"
		aria-labelledby="import-tab-server"
		hidden={!visitedImportSources.server || importSource !== 'server'}
		class={visitedImportSources.server && importSource === 'server' ? '' : 'hidden'}
	>
		{#if visitedImportSources.server}
			{#if serverHistoryImportPanel.Component}
				{@const ServerHistoryImportPanel = serverHistoryImportPanel.Component}
				<ServerHistoryImportPanel
					{servers}
					initialServerRef={importServerRef}
					onServerRefChange={handleImportServerRefChange}
					onSwitchSource={(next) => selectImportSource(next)}
					onImportCompleted={onImportCompleted}
					onActivityChange={(sourceActive) => setImportSourceActivity('server', sourceActive)}
				/>
			{:else if serverHistoryImportPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Media Server history import"
					error={serverHistoryImportPanel.error}
					onretry={() => void serverHistoryImportPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Media Server import…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>

	<div
		role="tabpanel"
		id="import-panel-tautulli"
		aria-labelledby="import-tab-tautulli"
		hidden={!visitedImportSources.tautulli || importSource !== 'tautulli'}
		class={visitedImportSources.tautulli && importSource === 'tautulli' ? '' : 'hidden'}
	>
		{#if visitedImportSources.tautulli}
			{#if tautulliImportPanel.Component}
				{@const TautulliImportPanel = tautulliImportPanel.Component}
				<TautulliImportPanel
					{servers}
					onImportCompleted={onImportCompleted}
					onActivityChange={(sourceActive) => setImportSourceActivity('tautulli', sourceActive)}
				/>
			{:else if tautulliImportPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Tautulli import"
					error={tautulliImportPanel.error}
					onretry={() => void tautulliImportPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Tautulli import…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>

	<div
		role="tabpanel"
		id="import-panel-jellystat"
		aria-labelledby="import-tab-jellystat"
		hidden={!visitedImportSources.jellystat || importSource !== 'jellystat'}
		class={visitedImportSources.jellystat && importSource === 'jellystat' ? '' : 'hidden'}
	>
		{#if visitedImportSources.jellystat}
			{#if jellystatImportPanel.Component}
				{@const JellystatImportPanel = jellystatImportPanel.Component}
				<JellystatImportPanel
					{servers}
					onImportCompleted={onImportCompleted}
					onActivityChange={(sourceActive) => setImportSourceActivity('jellystat', sourceActive)}
				/>
			{:else if jellystatImportPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Jellystat import"
					error={jellystatImportPanel.error}
					onretry={() => void jellystatImportPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Jellystat import…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>

	<div
		role="tabpanel"
		id="import-panel-tracearr"
		aria-labelledby="import-tab-tracearr"
		hidden={!visitedImportSources.tracearr || importSource !== 'tracearr'}
		class={visitedImportSources.tracearr && importSource === 'tracearr' ? '' : 'hidden'}
	>
		{#if visitedImportSources.tracearr}
			{#if tracearrImportPanel.Component}
				{@const TracearrImportPanel = tracearrImportPanel.Component}
				<TracearrImportPanel
					onImportCompleted={async (report) => {
						if (
							!report ||
							report.historyImported > 0 ||
							(report.historyUpgraded ?? 0) > 0 ||
							report.servers.some((srv) => srv.createdPlaceholder)
						) {
							await onImportCompleted();
						}
					}}
					onActivityChange={(sourceActive) => setImportSourceActivity('tracearr', sourceActive)}
				/>
			{:else if tracearrImportPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Tracearr import"
					error={tracearrImportPanel.error}
					onretry={() => void tracearrImportPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Tracearr import…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>

	<div
		role="tabpanel"
		id="import-panel-playback-reporting"
		aria-labelledby="import-tab-playback-reporting"
		hidden={!visitedImportSources['playback-reporting'] || importSource !== 'playback-reporting'}
		class={visitedImportSources['playback-reporting'] && importSource === 'playback-reporting' ? '' : 'hidden'}
	>
		{#if visitedImportSources['playback-reporting']}
			{#if playbackReportingImportPanel.Component}
				{@const PlaybackReportingImportPanel = playbackReportingImportPanel.Component}
				<PlaybackReportingImportPanel
					{servers}
					onImportCompleted={onImportCompleted}
					onActivityChange={(sourceActive) =>
						setImportSourceActivity('playback-reporting', sourceActive)}
				/>
			{:else if playbackReportingImportPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Playback Reporting import"
					error={playbackReportingImportPanel.error}
					onretry={() => void playbackReportingImportPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Playback Reporting import…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>

	<div
		role="tabpanel"
		id="import-panel-streamystats"
		aria-labelledby="import-tab-streamystats"
		hidden={!visitedImportSources.streamystats || importSource !== 'streamystats'}
		class={visitedImportSources.streamystats && importSource === 'streamystats' ? '' : 'hidden'}
	>
		{#if visitedImportSources.streamystats}
			{#if streamystatsImportPanel.Component}
				{@const StreamystatsImportPanel = streamystatsImportPanel.Component}
				<StreamystatsImportPanel
					{servers}
					onImportCompleted={onImportCompleted}
					onActivityChange={(sourceActive) => setImportSourceActivity('streamystats', sourceActive)}
				/>
			{:else if streamystatsImportPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Streamystats import"
					error={streamystatsImportPanel.error}
					onretry={() => void streamystatsImportPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Streamystats import…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>

	<div
		role="tabpanel"
		id="import-panel-reconcile"
		aria-labelledby="import-tab-reconcile"
		hidden={!visitedImportSources.reconcile || importSource !== 'reconcile'}
		class={visitedImportSources.reconcile && importSource === 'reconcile' ? '' : 'hidden'}
	>
		{#if visitedImportSources.reconcile}
			{#if duplicateReconciliationPanel.Component}
				{@const DuplicateReconciliationPanel = duplicateReconciliationPanel.Component}
				<DuplicateReconciliationPanel
					{servers}
					onReconcileCompleted={onImportCompleted}
					{onNavigateToBackups}
					onActivityChange={(sourceActive) => setImportSourceActivity('reconcile', sourceActive)}
				/>
			{:else if duplicateReconciliationPanel.error}
				<LazyLoadFallback
					variant="panel"
					label="Duplicate Reconciliation"
					error={duplicateReconciliationPanel.error}
					onretry={() => void duplicateReconciliationPanel.retry()}
				/>
			{:else}
				<div role="status" aria-busy="true" class="flex flex-col gap-3 rounded-xl border border-border bg-surface p-4">
					<span class="sr-only">Loading Duplicate Reconciliation…</span>
					<Skeleton class="h-4 w-44" />
					<Skeleton tone="muted" class="h-3.5 w-full max-w-lg" />
					<Skeleton tone="muted" class="h-9 w-64" />
				</div>
			{/if}
		{/if}
	</div>
</div>
