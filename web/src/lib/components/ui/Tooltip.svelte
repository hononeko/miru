<script lang="ts" module>
	export type TooltipSide = 'top' | 'bottom' | 'left' | 'right';
	export type TooltipAlign = 'start' | 'center' | 'end';
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Tooltip as BitsTooltip } from 'bits-ui';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		/** Delay in milliseconds before opening on hover (default 180). */
		delayDuration?: number;
		/** Allow tapping/clicking the trigger to toggle visibility for touch users (default true). */
		toggleOnClick?: boolean;
		side?: TooltipSide;
		align?: TooltipAlign;
		sideOffset?: number;
		alignOffset?: number;
		collisionPadding?: number;
		avoidCollisions?: boolean;
		/** Render the directional tooltip arrow (default true). */
		showArrow?: boolean;
		arrowClass?: string;
		testId?: string;
		/** Additional classes merged onto the tooltip surface. */
		class?: string;
		/** Delegated trigger snippet receiving Bits UI trigger `props`. */
		trigger: Snippet<[{ props: Record<string, unknown> }]>;
		children?: Snippet;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		delayDuration = 180,
		toggleOnClick = true,
		side = 'top',
		align = 'center',
		sideOffset = 8,
		alignOffset = 0,
		collisionPadding = 12,
		avoidCollisions = true,
		showArrow = true,
		arrowClass = 'text-border-strong',
		testId,
		class: className,
		trigger,
		children
	}: Props = $props();

	function handleOpenChange(next: boolean) {
		if (onOpenChange) {
			onOpenChange(next);
		} else {
			open = next;
		}
	}

	function enhanceTriggerProps(rawProps: Record<string, unknown>): Record<string, unknown> {
		if (!toggleOnClick) return rawProps;
		const existingClick = rawProps.onclick as ((e: MouseEvent) => void) | undefined;
		return {
			...rawProps,
			onclick: (e: MouseEvent) => {
				existingClick?.(e);
				if (e.defaultPrevented) return;
				handleOpenChange(!open);
			}
		};
	}
</script>

<BitsTooltip.Provider {delayDuration} disableCloseOnTriggerClick={toggleOnClick}>
	<BitsTooltip.Root
		bind:open={() => open, handleOpenChange}
		{delayDuration}
		disableCloseOnTriggerClick={toggleOnClick}
	>
		<BitsTooltip.Trigger>
			{#snippet child({ props })}
				{@render trigger({ props: enhanceTriggerProps(props) })}
			{/snippet}
		</BitsTooltip.Trigger>
		<BitsTooltip.Portal>
			<BitsTooltip.Content
				forceMount
				{side}
				{align}
				{sideOffset}
				{alignOffset}
				{collisionPadding}
				{avoidCollisions}
				data-testid={testId}
				class={cn(
					'miru-popover z-[60] max-w-[min(19rem,calc(100vw-1.5rem))] rounded-xl border border-border-strong bg-surface px-3 py-2 text-xs leading-relaxed text-fg-secondary shadow-xl outline-none',
					className
				)}
			>
				{#snippet child({ wrapperProps, props, open: isOpen })}
					{#if isOpen}
						<div {...wrapperProps}>
							<div
								{...props}
								data-miru-transition="js"
								in:popoverIn={{ duration: 150 }}
								out:popoverOut={{ duration: 100 }}
							>
								{#if showArrow}
									<BitsTooltip.Arrow class={arrowClass} width={10} height={5} />
								{/if}
								{@render children?.()}
							</div>
						</div>
					{/if}
				{/snippet}
			</BitsTooltip.Content>
		</BitsTooltip.Portal>
	</BitsTooltip.Root>
</BitsTooltip.Provider>
