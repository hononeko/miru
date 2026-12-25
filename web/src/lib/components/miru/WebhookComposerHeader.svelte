<script lang="ts">
	import Check from '@lucide/svelte/icons/check';
	import SegmentedControl, { type SegmentOption } from '$components/ui/SegmentedControl.svelte';
	import { cn } from '$lib/utils';

	type CreateStep = 1 | 2 | 3;
	type EditTab = 'events' | 'destination' | 'delivery';

	const CREATE_STEPS: ReadonlyArray<{ step: CreateStep; label: string; shortLabel: string }> = [
		{ step: 1, label: 'Destination', shortLabel: 'Destination' },
		{ step: 2, label: 'Events', shortLabel: 'Events' },
		{ step: 3, label: 'Delivery & Auth', shortLabel: 'Delivery' }
	];

	type Props = {
		isEdit: boolean;
		editTab: EditTab;
		createStep: CreateStep;
		eventCount: number;
		onEditTabChange: (tab: EditTab) => void;
		onGoToStep: (step: CreateStep) => void;
	};

	let { isEdit, editTab, createStep, eventCount, onEditTabChange, onGoToStep }: Props = $props();

	const editTabOptions = $derived<ReadonlyArray<SegmentOption<EditTab>>>([
		{ value: 'events', label: `Events (${eventCount})` },
		{ value: 'destination', label: 'Destination' },
		{ value: 'delivery', label: 'Delivery & Auth' }
	]);
</script>

{#if isEdit}
	<SegmentedControl
		options={editTabOptions}
		value={editTab}
		onchange={onEditTabChange}
		label="Edit webhook sections"
	/>
{:else}
	<nav aria-label="Webhook setup steps" class="flex items-center gap-1.5 sm:gap-2">
		{#each CREATE_STEPS as item, idx (item.step)}
			{@const active = createStep === item.step}
			{@const completed = createStep > item.step}
			<button
				type="button"
				aria-current={active ? 'step' : undefined}
				onclick={() => onGoToStep(item.step)}
				class={cn(
					'inline-flex min-h-11 shrink-0 cursor-pointer items-center gap-1.5 whitespace-nowrap rounded-lg px-2.5 py-1 font-heading text-xs font-semibold transition-colors focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring sm:min-h-9',
					active
						? 'bg-elevated text-fg-primary ring-1 ring-border-strong'
						: completed
							? 'text-fg-primary hover:bg-elevated/70'
							: 'text-fg-muted hover:bg-elevated/50 hover:text-fg-secondary'
				)}
			>
				<span
					class={cn(
						'inline-flex h-5 w-5 shrink-0 items-center justify-center rounded-full font-mono text-xs tabular-nums transition-colors duration-200 ease-[var(--ease-out-quart)] motion-reduce:transition-none',
						active
							? 'bg-primary text-primary-fg'
							: completed
								? 'bg-success-soft text-success'
								: 'bg-elevated text-fg-muted'
					)}
				>
					{#if completed}
						<Check class="h-3 w-3" />
					{:else}
						{item.step}
					{/if}
				</span>
				<span class="sm:hidden">{item.shortLabel}</span>
				<span class="hidden sm:inline">{item.label}</span>
				{#if item.step === 2}
					<span class="font-mono text-xs tabular-nums text-fg-muted">
						({eventCount})
					</span>
				{/if}
			</button>
			{#if idx < CREATE_STEPS.length - 1}
				<span aria-hidden="true" class="relative h-0.5 flex-1 overflow-hidden rounded-full bg-border">
					<span
						data-step-connector={item.step}
						data-completed={completed ? 'true' : 'false'}
						class={cn(
							'block h-full w-full origin-left rounded-full bg-success/75 transition-transform duration-[220ms] ease-[var(--ease-out-quart)] motion-reduce:transition-none',
							completed ? 'scale-x-100' : 'scale-x-0'
						)}
					></span>
				</span>
			{/if}
		{/each}
	</nav>
{/if}
