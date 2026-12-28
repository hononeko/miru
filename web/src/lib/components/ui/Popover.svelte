<script lang="ts" module>
	export type PopoverSide = 'top' | 'bottom' | 'left' | 'right';
	export type PopoverAlign = 'start' | 'center' | 'end';
	export type PopoverDismissBehavior =
		| 'close'
		| 'ignore'
		| 'defer-otherwise-close'
		| 'defer-otherwise-ignore';
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import { Popover as BitsPopover } from 'bits-ui';
	import type { PopoverAnchorTarget } from '$lib/popoverAnchor';
	import { popoverIn, popoverOut } from '$lib/motion';
	import { cn } from '$lib/utils';

	type Props = {
		open?: boolean;
		onOpenChange?: (open: boolean) => void;
		/** Optional delegated trigger snippet receiving Bits UI trigger `props`. Omit when using `customAnchor`. */
		trigger?: Snippet<[{ props: Record<string, unknown> }]>;
		triggerDisabled?: boolean;
		/** External element or virtual anchor used when no inline `trigger` snippet is rendered. */
		customAnchor?: PopoverAnchorTarget | null;
		side?: PopoverSide;
		align?: PopoverAlign;
		sideOffset?: number;
		collisionPadding?: number;
		avoidCollisions?: boolean;
		/** Render the directional popover arrow (default true). */
		showArrow?: boolean;
		arrowClass?: string;
		escapeKeydownBehavior?: PopoverDismissBehavior;
		interactOutsideBehavior?: PopoverDismissBehavior;
		onOpenAutoFocus?: (e: Event) => void;
		onCloseAutoFocus?: (e: Event) => void;
		onInteractOutside?: (e: Event) => void;
		onEscapeKeydown?: (e: KeyboardEvent) => void;
		onkeydown?: (e: KeyboardEvent) => void;
		ariaLabel?: string;
		ariaLabelledby?: string;
		ariaDescribedby?: string;
		testId?: string;
		/** Bindable ref to `Popover.Content`. */
		contentRef?: HTMLDivElement | null;
		/** Additional classes merged onto the popover surface. */
		class?: string;
		children?: Snippet;
	};

	let {
		open = $bindable(false),
		onOpenChange,
		trigger,
		triggerDisabled = false,
		customAnchor = null,
		side = 'bottom',
		align = 'center',
		sideOffset = 8,
		collisionPadding = 12,
		avoidCollisions = true,
		showArrow = true,
		arrowClass = 'text-border-strong',
		escapeKeydownBehavior,
		interactOutsideBehavior,
		onOpenAutoFocus,
		onCloseAutoFocus,
		onInteractOutside,
		onEscapeKeydown,
		onkeydown,
		ariaLabel,
		ariaLabelledby,
		ariaDescribedby,
		testId,
		contentRef = $bindable<HTMLDivElement | null>(null),
		class: className,
		children
	}: Props = $props();

	function handleOpenChange(next: boolean) {
		if (onOpenChange) {
			onOpenChange(next);
		} else {
			open = next;
		}
	}
</script>

<BitsPopover.Root bind:open={() => open, handleOpenChange}>
	{#if trigger}
		<BitsPopover.Trigger disabled={triggerDisabled}>
			{#snippet child({ props })}
				{@render trigger({ props })}
			{/snippet}
		</BitsPopover.Trigger>
	{/if}
	<BitsPopover.Portal>
		<BitsPopover.Content
			forceMount
			bind:ref={contentRef}
			customAnchor={trigger ? undefined : customAnchor}
			{side}
			{align}
			{sideOffset}
			{collisionPadding}
			{avoidCollisions}
			{escapeKeydownBehavior}
			{interactOutsideBehavior}
			{onOpenAutoFocus}
			{onCloseAutoFocus}
			{onInteractOutside}
			{onEscapeKeydown}
			{onkeydown}
			aria-label={ariaLabel}
			aria-labelledby={ariaLabelledby}
			aria-describedby={ariaDescribedby}
			data-testid={testId}
			class={cn(
				'miru-popover z-50 max-w-[calc(100vw-1.5rem)] rounded-xl border border-border-strong bg-surface p-3 text-fg-primary shadow-xl outline-none',
				className
			)}
		>
			{#snippet child({ wrapperProps, props, open: isOpen })}
				{#if isOpen}
					<div {...wrapperProps}>
						<div {...props} data-miru-transition="js" in:popoverIn out:popoverOut>
							{#if showArrow}
								<BitsPopover.Arrow class={arrowClass} width={10} height={5} />
							{/if}
							{@render children?.()}
						</div>
					</div>
				{/if}
			{/snippet}
		</BitsPopover.Content>
	</BitsPopover.Portal>
</BitsPopover.Root>
