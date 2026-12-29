<script lang="ts" module>
	import type { ClassValue } from 'clsx';
	import { cn } from '$lib/utils';

	const BUTTON_BASE =
		'inline-flex items-center justify-center gap-2 whitespace-nowrap rounded-lg font-heading text-xs font-semibold transition-[background-color,border-color,color,box-shadow,transform,translate,scale,opacity] duration-150 ease-[var(--ease-out-quart)] active:scale-[0.98] motion-reduce:transition-none motion-reduce:active:scale-100 disabled:pointer-events-none disabled:opacity-50 cursor-pointer';

	const BUTTON_VARIANTS = {
		primary:
			'btn-sheen bg-primary text-primary-fg hover:bg-primary/90 hover:-translate-y-px hover:shadow-[0_4px_14px_-3px_color-mix(in_srgb,var(--primary)_45%,transparent)] active:translate-y-0 motion-reduce:hover:translate-y-0',
		accent:
			'btn-sheen bg-accent text-accent-fg hover:bg-accent/90 hover:-translate-y-px hover:shadow-[0_4px_14px_-3px_color-mix(in_srgb,var(--accent)_40%,transparent)] active:translate-y-0 motion-reduce:hover:translate-y-0',
		secondary:
			'bg-elevated text-fg-primary border border-border hover:border-border-strong hover:bg-subtle/40',
		outline: 'bg-transparent text-fg-primary border border-input-border hover:bg-elevated',
		ghost: 'bg-transparent text-fg-secondary hover:bg-elevated hover:text-fg-primary',
		destructive:
			'bg-danger-soft text-danger border border-danger/60 hover:bg-danger hover:text-danger-fg hover:-translate-y-px active:translate-y-0 motion-reduce:hover:translate-y-0',
		destructiveSolid:
			'bg-danger text-danger-fg border border-danger hover:bg-danger/90 hover:-translate-y-px active:translate-y-0 motion-reduce:hover:translate-y-0'
	} as const;

	const BUTTON_SIZES = {
		sm: 'h-8 px-3 text-xs',
		md: 'h-9 px-3.5 text-xs',
		lg: 'h-11 px-4 text-sm',
		icon: 'h-9 w-9 p-0'
	} as const;

	export type ButtonVariant = keyof typeof BUTTON_VARIANTS;
	export type ButtonSize = keyof typeof BUTTON_SIZES;

	export type ButtonVariantsOptions = {
		variant?: ButtonVariant;
		size?: ButtonSize;
		class?: ClassValue;
		className?: ClassValue;
	};

	/** Button styles, exported so links that act as buttons can look the same */
	export function buttonVariants(options: ButtonVariantsOptions = {}): string {
		const { variant = 'primary', size = 'md', class: classProp, className } = options;
		return cn(BUTTON_BASE, BUTTON_VARIANTS[variant], BUTTON_SIZES[size], classProp, className);
	}
</script>

<script lang="ts">
	import type { Snippet } from 'svelte';
	import type { HTMLButtonAttributes } from 'svelte/elements';

	type Props = HTMLButtonAttributes & {
		variant?: ButtonVariant;
		size?: ButtonSize;
		ref?: HTMLButtonElement | null;
		class?: string;
		children?: Snippet;
	};

	let {
		variant = 'primary',
		size = 'md',
		ref = $bindable(null),
		class: className = '',
		type = 'button',
		children,
		...rest
	}: Props = $props();
</script>

<button bind:this={ref} {type} class={buttonVariants({ variant, size, class: className })} {...rest}>
	{@render children?.()}
</button>
