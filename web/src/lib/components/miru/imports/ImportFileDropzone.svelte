<script lang="ts">
	import type { Snippet } from 'svelte';
	import Upload from '@lucide/svelte/icons/upload';
	import X from '@lucide/svelte/icons/x';
	import MiddleTruncate from '$components/ui/MiddleTruncate.svelte';
	import { formatBytes } from '$lib/format/numbers';
	import { cn } from '$lib/utils';

	type Props = {
		ariaLabel: string;
		accept: string;
		buttonLabel: string;
		file: File | null;
		invalid?: boolean;
		disabled?: boolean;
		onFileChange: (file: File | null) => void;
		emptyPrompt: Snippet;
		fileMeta?: Snippet;
		actions?: Snippet;
	};

	let {
		ariaLabel,
		accept,
		buttonLabel,
		file,
		invalid = false,
		disabled = false,
		onFileChange,
		emptyPrompt,
		fileMeta,
		actions
	}: Props = $props();

	let dropZoneActive = $state(false);
	let fileInputEl = $state<HTMLInputElement | null>(null);

	function handleInputChange(e: Event) {
		const input = e.currentTarget as HTMLInputElement;
		const nextFile = input.files?.[0] ?? null;
		// Clear input value so re-selecting the same filename (e.g. after editing or clearing) fires change again.
		input.value = '';
		onFileChange(nextFile);
	}

	function handleDragOver(e: DragEvent) {
		if (disabled) return;
		e.preventDefault();
		dropZoneActive = true;
	}

	function handleDragLeave(e: DragEvent) {
		e.preventDefault();
		const related = e.relatedTarget as Node | null;
		if (related && (e.currentTarget as HTMLElement).contains(related)) {
			return;
		}
		dropZoneActive = false;
	}

	function handleDrop(e: DragEvent) {
		e.preventDefault();
		dropZoneActive = false;
		if (disabled) return;
		const dropped = e.dataTransfer?.files?.[0] ?? null;
		if (dropped) {
			if (fileInputEl) fileInputEl.value = '';
			onFileChange(dropped);
		}
	}

	function handleClearFile() {
		if (disabled) return;
		if (fileInputEl) fileInputEl.value = '';
		onFileChange(null);
	}
</script>

<svelte:window
	onblur={() => {
		dropZoneActive = false;
	}}
	ondragend={() => {
		dropZoneActive = false;
	}}
/>

<div class="px-4 py-4">
	<div
		role="region"
		aria-label={ariaLabel}
		ondragover={handleDragOver}
		ondragleave={handleDragLeave}
		ondrop={handleDrop}
		class={cn(
			'flex flex-col items-stretch justify-between gap-3 rounded-lg border border-dashed px-3.5 py-3 transition-colors sm:flex-row sm:items-center',
			dropZoneActive
				? 'border-accent bg-accent-soft/45'
				: invalid
					? 'border-danger bg-danger-soft/20'
					: 'border-input-border bg-canvas/60'
		)}
	>
		<div class="flex min-w-0 flex-1 flex-wrap items-center gap-3 sm:flex-nowrap">
			<label
				class={cn(
					'inline-flex min-h-11 shrink-0 items-center gap-2 rounded-lg border border-input-border bg-surface px-3 font-heading text-xs font-semibold text-fg-primary sm:h-9 sm:min-h-9',
					disabled
						? 'cursor-not-allowed opacity-50'
						: 'cursor-pointer transition-colors hover:border-accent focus-within:outline-2 focus-within:outline-offset-2 focus-within:outline-focus-ring'
				)}
			>
				<Upload class="h-3.5 w-3.5 shrink-0 text-accent-hi" aria-hidden="true" />
				<span>{buttonLabel}</span>
				<input
					bind:this={fileInputEl}
					type="file"
					{accept}
					{disabled}
					aria-invalid={invalid ? 'true' : undefined}
					onchange={handleInputChange}
					class="sr-only"
				/>
			</label>

			{#if file}
				<div class="flex min-w-0 flex-1 items-center justify-between gap-2">
					<div class="min-w-0 flex-1">
						<p class="font-mono text-xs font-semibold text-fg-primary">
							<MiddleTruncate text={file.name} />
						</p>
						<p class="text-xs text-fg-muted">
							<span class="font-mono tabular-nums">{formatBytes(file.size)}</span>
							{#if fileMeta}
								{@render fileMeta()}
							{/if}
						</p>
					</div>
					<button
						type="button"
						{disabled}
						aria-label="Clear selected file"
						title="Clear selected file"
						onclick={handleClearFile}
						class="inline-flex h-11 w-11 shrink-0 cursor-pointer items-center justify-center rounded-lg text-fg-muted transition-colors hover:bg-elevated hover:text-fg-primary focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 sm:h-7 sm:w-7"
					>
						<X class="h-3.5 w-3.5" aria-hidden="true" />
					</button>
				</div>
			{:else}
				<span class="min-w-0 text-xs text-fg-muted text-pretty">
					{@render emptyPrompt()}
				</span>
			{/if}
		</div>

		{#if actions}
			<div class="flex shrink-0 items-center gap-2">
				{@render actions()}
			</div>
		{/if}
	</div>
</div>
