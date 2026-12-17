<script lang="ts">
	import { Switch as BitsSwitch } from 'bits-ui';
	import { cn } from '$lib/utils';

	type Props = {
		checked?: boolean;
		onCheckedChange?: (checked: boolean) => void;
		disabled?: boolean;
		/** Compact (`sm`, 36×20px) for dense panels/sheets or standard (`md`, 44×24px) for Settings/forms */
		size?: 'sm' | 'md';
		/** Color tone when checked (`danger` for destructive toggles like Disable Account) */
		tone?: 'default' | 'danger';
		id?: string;
		name?: string;
		value?: string;
		required?: boolean;
		'aria-label'?: string;
		'aria-labelledby'?: string;
		'aria-describedby'?: string;
		class?: string;
	};

	let {
		checked = $bindable(false),
		onCheckedChange,
		disabled = false,
		size = 'sm',
		tone = 'default',
		id,
		name,
		value,
		required,
		'aria-label': ariaLabel,
		'aria-labelledby': ariaLabelledby,
		'aria-describedby': ariaDescribedby,
		class: className = ''
	}: Props = $props();
</script>

<BitsSwitch.Root
	{id}
	{name}
	{value}
	{required}
	{checked}
	{disabled}
	onCheckedChange={(next) => {
		if (onCheckedChange) {
			onCheckedChange(next);
		} else {
			checked = next;
		}
	}}
	aria-label={ariaLabel}
	aria-labelledby={ariaLabelledby}
	aria-describedby={ariaDescribedby}
	class={cn(
		'relative inline-flex shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-subtle transition-[background-color,border-color] duration-[220ms] ease-[var(--ease-in-out)] motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 [-webkit-tap-highlight-color:transparent]',
		size === 'md' ? 'h-6 w-11' : 'h-5 w-9',
		tone === 'danger'
			? 'data-[state=checked]:border-danger data-[state=checked]:bg-danger'
			: 'data-[state=checked]:border-switch-on data-[state=checked]:bg-switch-on',
		className
	)}
>
	<BitsSwitch.Thumb
		class={cn(
			'pointer-events-none block rounded-full bg-white transition-[transform,translate,background-color] duration-[220ms] ease-[var(--ease-in-out)] motion-reduce:transition-none',
			size === 'md'
				? 'h-4 w-4 translate-x-1 shadow data-[state=checked]:translate-x-[22px]'
				: 'h-3.5 w-3.5 translate-x-0.5 shadow-xs data-[state=checked]:translate-x-[18px]',
			tone === 'danger'
				? 'data-[state=checked]:bg-danger-fg'
				: 'data-[state=checked]:bg-switch-knob-on'
		)}
	/>
</BitsSwitch.Root>
