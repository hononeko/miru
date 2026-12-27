import { afterEach, describe, expect, it, vi } from 'vitest';
import { smoothResize } from './smoothResize';

describe('smoothResize action', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('animates height changes synchronously with fill: both and ignores self-inflicted ResizeObserver frames', () => {
		const hooks: {
			ro: ResizeObserverCallback | null;
			finish: (() => void) | null;
			raf: FrameRequestCallback | null;
		} = {
			ro: null,
			finish: null,
			raf: null
		};
		const disconnect = vi.fn();
		const observe = vi.fn();

		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = observe;
				disconnect = disconnect;
				unobserve = vi.fn();
			}
		);
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			hooks.raf = cb;
			return 1;
		});
		vi.stubGlobal('cancelAnimationFrame', vi.fn());

		let currentHeight = 400;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight }) as DOMRect
		);

		const cancel = vi.fn();
		let setCurrentTime: number | null = null;
		const animateMock = vi.fn(() => {
			const anim = {
				cancel,
				finished: Promise.resolve(),
				set currentTime(val: number) {
					setCurrentTime = val;
				},
				set onfinish(fn: (() => void) | null) {
					hooks.finish = fn;
				},
				get onfinish() {
					return hooks.finish;
				},
				oncancel: null as (() => void) | null
			};
			return anim as unknown as Animation;
		});
		el.animate = animateMock;

		const handle = smoothResize(el, { duration: 200 });
		expect(observe).toHaveBeenCalledWith(el);

		// First observation records baseline height without animating
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).not.toHaveBeenCalled();

		// Downsize from 400 -> 160 locks keyframe 0 immediately via fill: 'both' + currentTime = 0
		// and uses the default 75% asymmetric collapse duration (150ms for duration: 200)
		currentHeight = 160;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledTimes(1);
		expect(animateMock).toHaveBeenCalledWith(
			[{ height: '400px' }, { height: '160px' }],
			expect.objectContaining({ duration: 150, fill: 'both' })
		);
		expect(setCurrentTime).toBe(0);
		expect(el.style.overflow).toBe('hidden');
		expect(el.style.contain).toBe('layout style');

		// Intermediate ResizeObserver frames during animation must not restart or double-collapse
		currentHeight = 250;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledTimes(1);

		// Finish releases fill: 'both' and ignores trailing settling frame
		currentHeight = 160;
		hooks.finish?.();
		expect(cancel).toHaveBeenCalledTimes(1);
		expect(el.style.overflow).toBe('');
		expect(el.style.contain).toBe('');

		// Trailing observer frame right after finish is ignored while settling
		currentHeight = 166;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledTimes(1);

		// Settle completes cleanly at 160 without triggering a second collapse
		currentHeight = 160;
		hooks.raf?.(0);
		expect(animateMock).toHaveBeenCalledTimes(1);

		handle?.destroy?.();
		expect(disconnect).toHaveBeenCalled();
	});

	it('skips height animation when prefers-reduced-motion is enabled', () => {
		const hooks: { ro: ResizeObserverCallback | null } = { ro: null };
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);
		vi.spyOn(window, 'matchMedia').mockReturnValue({
			matches: true
		} as MediaQueryList);

		let currentHeight = 100;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight }) as DOMRect
		);
		const animateMock = vi.fn(
			() =>
				({
					cancel: vi.fn(),
					finished: Promise.resolve(),
					currentTime: 0,
					onfinish: null,
					oncancel: null
				}) as unknown as Animation
		);
		el.animate = animateMock;

		const handle = smoothResize(el);
		hooks.ro?.([], {} as ResizeObserver);
		currentHeight = 240;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).not.toHaveBeenCalled();
		handle?.destroy?.();
	});

	it('tracks height silently without animating when enabled is false', () => {
		const hooks: { ro: ResizeObserverCallback | null } = { ro: null };
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);

		let currentHeight = 100;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight }) as DOMRect
		);
		const animateMock = vi.fn(
			() =>
				({
					cancel: vi.fn(),
					finished: Promise.resolve(),
					currentTime: 0,
					onfinish: null,
					oncancel: null
				}) as unknown as Animation
		);
		el.animate = animateMock;

		const handle = smoothResize(el, { enabled: false });
		hooks.ro?.([], {} as ResizeObserver);
		currentHeight = 260;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).not.toHaveBeenCalled();

		// Re-enabling animates from the silently tracked height (260), not the stale initial height (100)
		handle?.update?.({ enabled: true });
		currentHeight = 180;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledWith(
			[{ height: '260px' }, { height: '180px' }],
			expect.objectContaining({ fill: 'both' })
		);
		handle?.destroy?.();
	});

	it('snaps without animating when container width changes (viewport resize or mobile rotation)', () => {
		const hooks: { ro: ResizeObserverCallback | null } = { ro: null };
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);

		let currentHeight = 320;
		let currentWidth = 360;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: currentWidth }) as DOMRect
		);
		const animateMock = vi.fn(
			() =>
				({
					cancel: vi.fn(),
					finished: Promise.resolve(),
					currentTime: 0,
					onfinish: null,
					oncancel: null
				}) as unknown as Animation
		);
		el.animate = animateMock;

		const handle = smoothResize(el);
		hooks.ro?.([], {} as ResizeObserver);

		// Rotating phone changes width AND reflows height -> must snap, not animate
		currentWidth = 780;
		currentHeight = 210;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).not.toHaveBeenCalled();

		// Subsequent content-only height change at the new width animates from 210 -> 300
		currentHeight = 300;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledTimes(1);
		expect(animateMock).toHaveBeenCalledWith(
			[{ height: '210px' }, { height: '300px' }],
			expect.objectContaining({ fill: 'both' })
		);
		handle?.destroy?.();
	});

	it('animates height when width also changes if animateOnWidthChange is true', () => {
		const hooks: { ro: ResizeObserverCallback | null } = { ro: null };
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);

		let currentHeight = 170;
		let currentWidth = 67;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: currentWidth }) as DOMRect
		);
		const animateMock = vi.fn(
			() =>
				({
					cancel: vi.fn(),
					finished: Promise.resolve(),
					currentTime: 0,
					onfinish: null,
					oncancel: null
				}) as unknown as Animation
		);
		el.animate = animateMock;

		const handle = smoothResize(el, { duration: 220, animateOnWidthChange: true });
		hooks.ro?.([], {} as ResizeObserver);

		// Expanding sidebar changes both width (67 -> 239) and height (170 -> 310)
		currentWidth = 239;
		currentHeight = 310;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledTimes(1);
		expect(animateMock).toHaveBeenCalledWith(
			[{ height: '170px' }, { height: '310px' }],
			expect.objectContaining({ duration: 220, fill: 'both' })
		);
		handle?.destroy?.();
	});

	it('catches up smoothly once if content height changes mid-animation', () => {
		const hooks: { ro: ResizeObserverCallback | null; finish: (() => void) | null } = {
			ro: null,
			finish: null
		};
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);
		vi.stubGlobal('requestAnimationFrame', vi.fn(() => 1));
		vi.stubGlobal('cancelAnimationFrame', vi.fn());

		let currentHeight = 100;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: 400 }) as DOMRect
		);
		const animateMock = vi.fn(() => {
			const anim = {
				cancel: vi.fn(),
				finished: Promise.resolve(),
				currentTime: 0,
				set onfinish(fn: (() => void) | null) {
					hooks.finish = fn;
				},
				get onfinish() {
					return hooks.finish;
				},
				oncancel: null as (() => void) | null
			};
			return anim as unknown as Animation;
		});
		el.animate = animateMock;

		const handle = smoothResize(el);
		hooks.ro?.([], {} as ResizeObserver);

		// Expand 100 -> 300
		currentHeight = 300;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledTimes(1);

		// While animating, user collapses content back to 100
		currentHeight = 100;
		hooks.finish?.();
		expect(animateMock).toHaveBeenCalledTimes(2);
		expect(animateMock).toHaveBeenLastCalledWith(
			[{ height: '300px' }, { height: '100px' }],
			expect.objectContaining({ fill: 'both' })
		);
		handle?.destroy?.();
	});

	it('animates height without setting overflow: hidden when clip is false', () => {
		const hooks: { ro: ResizeObserverCallback | null } = { ro: null };
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);

		let currentHeight = 380;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: 960 }) as DOMRect
		);
		const animateMock = vi.fn(
			() =>
				({
					cancel: vi.fn(),
					finished: Promise.resolve(),
					currentTime: 0,
					onfinish: null,
					oncancel: null
				}) as unknown as Animation
		);
		el.animate = animateMock;

		const handle = smoothResize(el, { clip: false });
		hooks.ro?.([], {} as ResizeObserver);

		currentHeight = 185;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenCalledWith(
			[{ height: '380px' }, { height: '185px' }],
			expect.objectContaining({ fill: 'both' })
		);
		expect(el.style.overflow).toBe('');
		expect(el.style.contain).toBe('');
		handle?.destroy?.();
	});

	it('uses collapseDuration when shrinking and duration when expanding', () => {
		const hooks: { ro: ResizeObserverCallback | null; finish: (() => void) | null } = {
			ro: null,
			finish: null
		};
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			cb(0);
			return 1;
		});
		vi.stubGlobal('cancelAnimationFrame', vi.fn());

		let currentHeight = 160;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: 640 }) as DOMRect
		);
		const animateMock = vi.fn(() => {
			const anim = {
				cancel: vi.fn(),
				finished: Promise.resolve(),
				currentTime: 0,
				set onfinish(fn: (() => void) | null) {
					hooks.finish = fn;
				},
				get onfinish() {
					return hooks.finish;
				},
				oncancel: null as (() => void) | null
			};
			return anim as unknown as Animation;
		});
		el.animate = animateMock;

		const handle = smoothResize(el, { duration: 230, collapseDuration: 165 });
		hooks.ro?.([], {} as ResizeObserver);

		// Expand 160 -> 400 uses duration (230ms)
		currentHeight = 400;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenLastCalledWith(
			[{ height: '160px' }, { height: '400px' }],
			expect.objectContaining({ duration: 230, fill: 'both' })
		);
		hooks.finish?.();

		// Collapse 400 -> 160 uses collapseDuration (165ms)
		currentHeight = 160;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenLastCalledWith(
			[{ height: '400px' }, { height: '160px' }],
			expect.objectContaining({ duration: 165, fill: 'both' })
		);
		handle?.destroy?.();
	});

	it('defaults collapse duration to 75% of expand duration when collapseDuration is omitted', () => {
		const hooks: { ro: ResizeObserverCallback | null; finish: (() => void) | null } = {
			ro: null,
			finish: null
		};
		vi.stubGlobal(
			'ResizeObserver',
			class {
				constructor(cb: ResizeObserverCallback) {
					hooks.ro = cb;
				}
				observe = vi.fn();
				disconnect = vi.fn();
				unobserve = vi.fn();
			}
		);
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			cb(0);
			return 1;
		});
		vi.stubGlobal('cancelAnimationFrame', vi.fn());

		let currentHeight = 160;
		const el = document.createElement('div');
		vi.spyOn(el, 'getBoundingClientRect').mockImplementation(
			() => ({ height: currentHeight, width: 640 }) as DOMRect
		);
		const animateMock = vi.fn(() => {
			const anim = {
				cancel: vi.fn(),
				finished: Promise.resolve(),
				currentTime: 0,
				set onfinish(fn: (() => void) | null) {
					hooks.finish = fn;
				},
				get onfinish() {
					return hooks.finish;
				},
				oncancel: null as (() => void) | null
			};
			return anim as unknown as Animation;
		});
		el.animate = animateMock;

		const handle = smoothResize(el);
		hooks.ro?.([], {} as ResizeObserver);

		// Expand 160 -> 360 uses default duration (240ms)
		currentHeight = 360;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenLastCalledWith(
			[{ height: '160px' }, { height: '360px' }],
			expect.objectContaining({ duration: 240, fill: 'both' })
		);
		hooks.finish?.();

		// Collapse 360 -> 160 defaults to 75% of 240ms (180ms)
		currentHeight = 160;
		hooks.ro?.([], {} as ResizeObserver);
		expect(animateMock).toHaveBeenLastCalledWith(
			[{ height: '360px' }, { height: '160px' }],
			expect.objectContaining({ duration: 180, fill: 'both' })
		);
		handle?.destroy?.();
	});
});
