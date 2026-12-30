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
		'relative inline-flex shrink-0 cursor-pointer items-center rounded-full border border-border-strong bg-subtle transition-[background-color,border-color] duration-[220ms] ease-[var(--ease-in-out)] motion-reduce:transition-none focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus-ring disabled:cursor-not-allowed disabled:opacity-50 [-webkit-tap-highlight-color:transparent] before:absolute before:-inset-x-1.5 before:-inset-y-[13px] before:content-[""] sm:before:-inset-y-1',
		size === 'md' ? 'h-6 w-11' : 'h-5 w-9',
		tone === 'danger'
			? 'data-[state=checked]:border-danger data-[state=checked]:bg-danger'
			: 'data-[state=checked]:border-switch-on data-[state=checked]:bg-switch-on',
		className
	)}
>
	<BitsSwitch.Thumb
		data-size={size}
		class={cn(
			'miru-switch-thumb pointer-events-none block rounded-full bg-white motion-reduce:transition-none',
			size === 'md' ? 'shadow' : 'shadow-xs',
			tone === 'danger'
				? 'data-[state=checked]:bg-danger-fg'
				: 'data-[state=checked]:bg-switch-knob-on'
		)}
	/>
</BitsSwitch.Root>
