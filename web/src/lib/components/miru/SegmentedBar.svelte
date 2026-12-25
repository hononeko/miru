<script lang="ts" module>
	export interface ShareSegment {
		name: string;
		percent: number;
		colorClass: string;
		title: string;
		/** Optional structured items bundled inside this segment (e.g. codecs under "Other"). */
		items?: Array<{ name: string; summary: string }>;
	}
</script>

<script lang="ts">
	import { Popover } from 'bits-ui';
	import { createPointerAxisAnchor, type PopoverAnchorTarget } from '$lib/popoverAnchor';
	import { formatStatPercent, statBarWidth } from '$lib/format/numbers';
	import { cn } from '$lib/utils';

	type Props = {
		segments: ShareSegment[];
		/** Render segment names in monospace (for codec/format codes, not prose labels). */
		monoLabels?: boolean;
		/** Show interactive legend buttons beneath the bar (set false when an adjacent list acts as the legend). */
		showLegend?: boolean;
		/** Optional segment name to highlight externally (e.g. from a linked cause list). */
		highlightedName?: string | null;
	};

	let {
		segments,
		monoLabels = false,
		showLegend = true,
		highlightedName = null
	}: Props = $props();

	let hoveredName = $state<string | null>(null);
	let openSegment = $state<ShareSegment | null>(null);
	let popoverAnchor = $state<PopoverAnchorTarget | null>(null);
	let popoverTriggerEl: HTMLElement | null = null;
	let refocusAnchor: HTMLElement | null = null;

	const focusedName = $derived(openSegment?.name ?? hoveredName ?? highlightedName);

	$effect(() => {
		void segments;
		openSegment = null;
		popoverAnchor = null;
		popoverTriggerEl = null;
		hoveredName = null;
	});

	function toggleSegment(segment: ShareSegment, anchor: HTMLElement, event: MouseEvent) {
		if (openSegment?.name === segment.name) {
			openSegment = null;
			popoverAnchor = null;
			popoverTriggerEl = null;
			return;
		}
		openSegment = segment;
		popoverTriggerEl = anchor;
		popoverAnchor = createPointerAxisAnchor(anchor, event);
	}
</script>

<div class="flex h-2 w-full gap-1 overflow-hidden rounded-full bg-subtle">
	{#each segments as segment (segment.name)}
		{@const isDimmed = focusedName !== null && focusedName !== segment.name}
		<div
			role="presentation"
			data-segment-bar={segment.name}
			onmouseenter={() => (hoveredName = segment.name)}
			onmouseleave={() => {
				if (hoveredName === segment.name) hoveredName = null;
			}}
			class={cn(
				'h-full rounded-full transition-[width,opacity] duration-300 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
				segment.colorClass,
				segment.percent > 0 && 'min-w-0.5',
				isDimmed && 'opacity-30'
			)}
			style:width={statBarWidth(segment.percent)}
		></div>
	{/each}
</div>

{#if showLegend}
	<div class="flex flex-wrap gap-x-2 gap-y-1">
		{#each segments as segment (segment.name)}
			{@const isOpen = openSegment?.name === segment.name}
			{@const isDimmed = focusedName !== null && focusedName !== segment.name}
			<button
				type="button"
				data-segment-legend={segment.name}
				aria-expanded={isOpen}
				aria-haspopup="dialog"
				onmouseenter={() => (hoveredName = segment.name)}
				onmouseleave={() => {
					if (hoveredName === segment.name) hoveredName = null;
				}}
				onclick={(e) => toggleSegment(segment, e.currentTarget, e)}
				class={cn(
					'inline-flex min-h-6 cursor-pointer items-center gap-1.5 rounded-md border px-1.5 py-0.5 text-xs transition-[background-color,border-color,color,opacity,transform,translate,scale] duration-150 ease-[var(--ease-out-quart)] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring active:scale-[0.97] motion-reduce:active:scale-100',
					isOpen
						? 'border-accent/60 bg-accent-soft font-semibold text-accent-hi'
						: 'border-transparent text-fg-secondary hover:border-border hover:bg-elevated hover:text-fg-primary',
					isDimmed && !isOpen && 'opacity-55'
				)}
			>
				<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', segment.colorClass)}></span>
				{#if monoLabels}
					<span class="font-mono tabular-nums">{segment.name} {formatStatPercent(segment.percent, 0)}</span>
				{:else}
					<span>{segment.name}</span>
					<span class="font-mono tabular-nums">{formatStatPercent(segment.percent, 0)}</span>
				{/if}
			</button>
		{/each}
	</div>
{/if}

<Popover.Root
	open={openSegment !== null}
	onOpenChange={(next) => {
		if (!next) {
			openSegment = null;
			popoverAnchor = null;
			popoverTriggerEl = null;
		}
	}}
>
	<Popover.Portal>
		<Popover.Content
			customAnchor={popoverAnchor}
			side="top"
			sideOffset={8}
			collisionPadding={12}
			aria-label={openSegment ? `${openSegment.name} share details` : undefined}
			onInteractOutside={(e) => {
				if (popoverTriggerEl && e.target instanceof Node && popoverTriggerEl.contains(e.target)) {
					e.preventDefault();
				}
			}}
			onEscapeKeydown={() => (refocusAnchor = popoverTriggerEl)}
			onCloseAutoFocus={(e) => {
				e.preventDefault();
				refocusAnchor?.focus();
				refocusAnchor = null;
			}}
			class="miru-popover z-50 w-64 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none"
		>
			<Popover.Arrow class="text-border-strong" width={10} height={5} />
			{#if openSegment}
				<div class="flex flex-col gap-2 text-xs" data-testid="segmented-bar-popover">
					<div class="flex items-center justify-between gap-2">
						<span class="inline-flex items-center gap-1.5 font-heading font-semibold text-fg-primary">
							<span aria-hidden="true" class={cn('h-2 w-2 shrink-0 rounded-full', openSegment.colorClass)}></span>
							{openSegment.name}
						</span>
						<span class="font-mono font-semibold text-accent-hi tabular-nums">
							{formatStatPercent(openSegment.percent)}
						</span>
					</div>
					<p class="font-mono text-xs text-fg-secondary tabular-nums">{openSegment.title}</p>
					{#if openSegment.items && openSegment.items.length > 0}
						<ul class="flex flex-col gap-1 border-t border-border pt-2">
							{#each openSegment.items as item (item.name)}
								<li class="flex items-center justify-between gap-2 text-xs">
									<span class="truncate font-medium text-fg-primary">{item.name}</span>
									<span class="shrink-0 font-mono text-fg-secondary tabular-nums">{item.summary}</span>
								</li>
							{/each}
						</ul>
					{/if}
				</div>
			{/if}
		</Popover.Content>
	</Popover.Portal>
</Popover.Root>
