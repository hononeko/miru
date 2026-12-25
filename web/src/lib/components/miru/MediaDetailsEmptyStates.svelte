<script lang="ts">
	import AlertCircle from '@lucide/svelte/icons/alert-circle';
	import ArrowLeft from '@lucide/svelte/icons/arrow-left';
	import BarChart3 from '@lucide/svelte/icons/bar-chart-3';
	import Button from '$components/ui/Button.svelte';
	import Skeleton from '$components/ui/Skeleton.svelte';
	import { mediaDetailsModal } from '$stores/mediaDetails.svelte';

	type Props = {
		mode: 'loading' | 'error';
		titleId: string;
	};

	let { mode, titleId }: Props = $props();

	const modalHeading = $derived(mediaDetailsModal.pendingTitle || 'Loading media details');

	const errorDisplay = $derived.by(() => {
		const status = mediaDetailsModal.errorStatus;
		const raw = mediaDetailsModal.error?.trim() || 'Unable to load media details.';
		if (status === 403) {
			return {
				heading: 'Library access restricted',
				body: "You don't have access to this library section. Ask your server administrator if this library should be shared with your account.",
				detail: raw
			};
		}
		if (status === 401) {
			return {
				heading: 'Session expired',
				body: 'Sign in again to view media details.',
				detail: null
			};
		}
		if (status != null && (status >= 500 || status === 408)) {
			return {
				heading: 'Media server unreachable',
				body: 'Live metadata could not be loaded right now. You can retry or view Miru’s recorded playback stats instead.',
				detail: raw
			};
		}
		if (status === 429) {
			return {
				heading: 'Too many requests',
				body: 'Wait a moment and try again.',
				detail: raw
			};
		}
		return {
			heading: 'Unable to load media details',
			body: raw,
			detail: null
		};
	});
</script>

{#if mode === 'loading'}
	<div class="flex min-h-0 flex-auto flex-col overflow-hidden" aria-busy="true">
		<div class="relative border-b border-border bg-elevated">
			<div
				data-sheet-drag-handle
				class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
			>
				<div class="h-1 w-10 rounded-full bg-input-border"></div>
			</div>
			<div class="relative flex flex-row items-start gap-3.5 p-4 pt-7 sm:items-end sm:gap-5 sm:p-6 sm:pt-7 md:pt-6">
				<Skeleton rounded="lg" class="h-[114px] w-[76px] shrink-0 sm:h-[152px] sm:w-[102px]" />
				<div class="flex min-w-0 flex-1 flex-col gap-2.5">
					{#if mediaDetailsModal.pendingTitle}
						<h2
							id={titleId}
							class="font-display text-xl font-bold leading-tight tracking-wide text-balance wrap-anywhere text-fg-primary sm:text-[1.75rem]"
						>
							{mediaDetailsModal.pendingTitle}
						</h2>
					{:else}
						<h2 id={titleId} class="sr-only">{modalHeading}</h2>
						<Skeleton rounded="lg" class="h-7 w-2/3 max-w-xs" />
					{/if}
					<Skeleton rounded="md" class="h-4 w-1/2 max-w-[14rem] opacity-80" />
					<div class="flex flex-wrap gap-1.5 pt-0.5">
						<Skeleton rounded="md" class="h-6 w-16" />
						<Skeleton rounded="md" class="h-6 w-24" />
						<Skeleton rounded="md" class="h-6 w-14" />
					</div>
					<Skeleton class="h-3.5 w-44 opacity-75" />
				</div>
			</div>
		</div>

		<div class="flex min-h-0 flex-1 flex-col gap-4 overflow-hidden p-4 sm:p-6">
			<div class="flex flex-col gap-2">
				<Skeleton class="h-3.5 w-16" />
				<Skeleton class="h-3.5 w-full max-w-[68ch] opacity-80" />
				<Skeleton class="h-3.5 w-5/6 max-w-[56ch] opacity-80" />
			</div>
			<div class="grid grid-cols-1 gap-3.5 md:grid-cols-2">
				<div class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
					<Skeleton class="h-4 w-28" />
					<div class="grid grid-cols-2 gap-3 pt-1">
						<Skeleton rounded="md" class="h-10 opacity-70" />
						<Skeleton rounded="md" class="h-10 opacity-70" />
						<Skeleton rounded="md" class="h-10 opacity-70" />
						<Skeleton rounded="md" class="h-10 opacity-70" />
					</div>
				</div>
				<div class="flex flex-col gap-3 rounded-xl bg-elevated p-4">
					<Skeleton class="h-4 w-32" />
					<div class="grid grid-cols-3 gap-2 pt-1">
						<Skeleton rounded="md" class="h-12 opacity-70" />
						<Skeleton rounded="md" class="h-12 opacity-70" />
						<Skeleton rounded="md" class="h-12 opacity-70" />
					</div>
					<div class="flex gap-1.5 pt-1">
						<Skeleton rounded="md" class="h-6 w-24 opacity-75" />
						<Skeleton rounded="md" class="h-6 w-24 opacity-75" />
					</div>
				</div>
			</div>
			<p class="sr-only" role="status">Loading media details…</p>
		</div>

		<footer class="flex shrink-0 items-center justify-end border-t border-border bg-surface px-4 py-3 safe-pb sm:px-5 sm:py-3.5">
			<Button variant="ghost" size="sm" class="h-11 sm:h-9" onclick={() => mediaDetailsModal.close()}>Close</Button>
		</footer>
	</div>
{:else}
	<div class="relative flex items-center justify-between gap-3 border-b border-border px-5 pt-7 pb-3.5 md:pt-4">
		<div
			data-sheet-drag-handle
			class="absolute inset-x-0 top-0 z-10 flex cursor-grab touch-none justify-center pt-2.5 pb-2 active:cursor-grabbing md:hidden"
		>
			<div class="h-1 w-10 rounded-full bg-input-border"></div>
		</div>
		<div class="flex min-w-0 items-center gap-2">
			{#if mediaDetailsModal.canGoBack}
				<button
					type="button"
					onclick={() => void mediaDetailsModal.back()}
					class="inline-flex min-h-10 shrink-0 cursor-pointer items-center gap-1 rounded-md border border-border/80 bg-surface px-2.5 font-heading text-xs font-semibold text-fg-secondary transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-8"
				>
					<ArrowLeft class="h-3.5 w-3.5" aria-hidden="true" />
					Back
				</button>
			{/if}
			<h2 id={titleId} class="truncate font-heading text-base font-semibold text-fg-primary">
				{errorDisplay.heading}
			</h2>
		</div>
	</div>
	<div
		role="alert"
		class="flex flex-1 flex-col items-center justify-center gap-3.5 px-6 py-10 text-center safe-pb sm:py-12"
	>
		<div class="flex h-11 w-11 items-center justify-center rounded-full bg-danger-soft text-danger">
			<AlertCircle class="h-5 w-5" aria-hidden="true" />
		</div>
		<div class="max-w-md">
			<p class="font-heading text-sm font-semibold text-fg-primary">{errorDisplay.heading}</p>
			<p class="mt-1.5 text-xs leading-relaxed text-fg-secondary">{errorDisplay.body}</p>
			{#if errorDisplay.detail && errorDisplay.detail !== errorDisplay.body}
				<p class="mt-1 text-xs text-fg-muted">{errorDisplay.detail}</p>
			{/if}
		</div>
		<div class="flex flex-wrap items-center justify-center gap-2 pt-1">
			{#if mediaDetailsModal.ratingKey && mediaDetailsModal.errorCanViewRecordedStats}
				<Button
					variant="secondary"
					size="sm"
					class="h-11 sm:h-9"
					onclick={() => {
						if (mediaDetailsModal.ratingKey) {
							const sid = mediaDetailsModal.serverId?.trim();
							void mediaDetailsModal.open(mediaDetailsModal.ratingKey, {
								...(sid ? { serverId: sid } : {}),
								forceFetch: true,
								archivedOnly: true,
								skipHistoryPush: true
							});
						}
					}}
				>
					<BarChart3 class="h-3.5 w-3.5 text-accent-hi" aria-hidden="true" />
					View Recorded Stats
				</Button>
			{/if}
			{#if mediaDetailsModal.ratingKey && mediaDetailsModal.errorRetryable}
				<Button
					variant={mediaDetailsModal.errorCanViewRecordedStats ? 'outline' : 'secondary'}
					size="sm"
					class="h-11 sm:h-9"
					onclick={() => {
						if (mediaDetailsModal.ratingKey) {
							const sid = mediaDetailsModal.serverId?.trim();
							void mediaDetailsModal.open(
								mediaDetailsModal.ratingKey,
								sid ? { serverId: sid, skipHistoryPush: true } : { skipHistoryPush: true }
							);
						}
					}}
				>
					Retry
				</Button>
			{/if}
			<Button
				variant={mediaDetailsModal.errorRetryable ? 'ghost' : 'secondary'}
				size="sm"
				class="h-11 sm:h-9"
				onclick={() => mediaDetailsModal.close()}
			>
				Close
			</Button>
		</div>
	</div>
{/if}
