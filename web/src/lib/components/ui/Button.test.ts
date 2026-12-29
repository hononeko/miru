import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it } from 'vitest';
import Button, { buttonVariants, type ButtonSize, type ButtonVariant } from './Button.svelte';

describe('Button & buttonVariants', () => {
	afterEach(() => {
		cleanup();
	});

	it('applies primary/md defaults when called with no options', () => {
		const classes = buttonVariants();
		expect(classes).toContain('bg-primary');
		expect(classes).toContain('h-9');
		expect(classes).toContain('px-3.5');
		expect(classes).toContain('text-xs');
	});

	it('resolves all variants and sizes and merges conflicting utility classes', () => {
		const variants: ButtonVariant[] = [
			'primary',
			'accent',
			'secondary',
			'outline',
			'ghost',
			'destructive',
			'destructiveSolid'
		];
		for (const variant of variants) {
			expect(buttonVariants({ variant })).toContain('inline-flex');
		}

		const sizes: ButtonSize[] = ['sm', 'md', 'lg', 'icon'];
		for (const size of sizes) {
			expect(buttonVariants({ size })).toContain('inline-flex');
		}

		// size='lg' should override base text-xs with text-sm in a single twMerge pass
		const lgClasses = buttonVariants({ variant: 'outline', size: 'lg', class: 'h-12 px-6' });
		expect(lgClasses).toContain('text-sm');
		expect(lgClasses).not.toContain('text-xs');
		expect(lgClasses).toContain('h-12');
		expect(lgClasses).not.toContain('h-11');
		expect(lgClasses).toContain('px-6');
		expect(lgClasses).not.toContain('px-4');
	});

	it('renders <Button> with merged caller classes and default type="button"', () => {
		render(Button, {
			props: {
				variant: 'secondary',
				size: 'sm',
				class: 'min-h-11 px-5',
				'aria-label': 'Save'
			}
		});
		const btn = screen.getByRole('button', { name: 'Save' });
		expect(btn.getAttribute('type')).toBe('button');
		expect(btn.className).toContain('bg-elevated');
		expect(btn.className).toContain('min-h-11');
		expect(btn.className).toContain('px-5');
		expect(btn.className).not.toContain('px-3');
	});
});
