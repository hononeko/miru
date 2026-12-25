import { describe, expect, it, vi } from 'vitest';
import { lockPageScroll } from './scrollLock';

const isLocked = () => document.body.hasAttribute('data-scroll-locked');

describe('lockPageScroll', () => {
	it('stays locked until every lock is released, ignoring repeated releases', () => {
		const releaseFirst = lockPageScroll();
		const releaseSecond = lockPageScroll();
		releaseFirst();
		releaseFirst();
		expect(isLocked()).toBe(true);
		releaseSecond();
		expect(isLocked()).toBe(false);
	});

	it('keeps the gutter of a scrollbar that a closing bits-ui dialog has already hidden', () => {
		vi.spyOn(document.documentElement, 'clientWidth', 'get').mockReturnValue(window.innerWidth);
		document.body.style.setProperty('--scrollbar-width', '15px');
		const release = lockPageScroll();
		expect(document.body.style.getPropertyValue('--scroll-lock-gutter')).toBe('15px');
		release();
		expect(document.body.style.getPropertyValue('--scroll-lock-gutter')).toBe('');
		document.body.style.removeProperty('--scrollbar-width');
		vi.restoreAllMocks();
	});
});
