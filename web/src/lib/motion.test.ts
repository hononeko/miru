import { afterEach, describe, expect, it, vi } from 'vitest';
import {
	applyMotionPreference,
	blurCrossfade,
	easeInQuad,
	easeOutCubic,
	easeOutQuad,
	easeOutQuart,
	logEventIn,
	logEventInOptions,
	logEventOut,
	logEventOutOptions,
	miruFlip,
	modalBanner,
	modeCrossfadeIn,
	modeCrossfadeOut,
	motionDuration,
	popoverIn,
	popoverOut,
	prefersReducedMotion,
	quickScrollToElement,
	requestCardOut,
	requestListIn,
	requestListOut,
	runThemeTransition,
	streamCardIn,
	streamCardOut,
	sweepIn,
	sweepOut
} from './motion';

describe('motion helpers', () => {
	afterEach(() => {
		delete document.documentElement.dataset.motion;
		delete document.documentElement.dataset.themeTransition;
		Reflect.deleteProperty(document, 'startViewTransition');
		vi.restoreAllMocks();
	});

	it('produces compositor-friendly opacity + transform CSS under normal motion and opacity-only under reduced motion', () => {
		const el = document.createElement('div');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);

		const enter = streamCardIn(el);
		expect(enter.duration).toBe(220);
		expect(enter.easing).toBe(easeOutQuart);
		expect(enter.css?.(0, 1)).toContain('opacity: 0');
		expect(enter.css?.(0, 1)).toContain('translateY(6.00px)');
		expect(enter.css?.(1, 0)).toContain('scale(1.0000)');

		const exit = streamCardOut(el);
		expect(exit.duration).toBe(150);
		expect(exit.easing).toBe(easeInQuad);
		expect(exit.css?.(0, 1)).toContain('opacity: 0');
		expect(exit.css?.(0, 1)).toContain('pointer-events: none');
		expect(exit.css?.(0, 1)).toContain('translateY(-4.00px)');
		expect(motionDuration(220)).toBe(220);

		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);
		const reducedEnter = streamCardIn(el, { delay: 40 });
		expect(reducedEnter.delay).toBe(0);
		expect(reducedEnter.duration).toBe(100);
		expect(reducedEnter.css?.(0.5, 0.5)).toBe('opacity: 0.5;');

		const reducedExit = streamCardOut(el);
		expect(reducedExit.duration).toBe(80);
		expect(reducedExit.css?.(0.5, 0.5)).toBe('opacity: 0.5; pointer-events: none;');
		expect(motionDuration(220)).toBe(0);
	});

	it('requestListIn, requestListOut, and requestCardOut front-load exits cleanly and degrade under reduced motion', () => {
		const el = document.createElement('div');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);

		const exit = requestListOut(el);
		expect(exit.duration).toBe(95);
		expect(exit.easing).toBe(easeOutQuad);
		expect(el.style.position).toBe('absolute');
		expect(el.style.pointerEvents).toBe('none');
		expect(el.style.transformOrigin).toBe('50% 0');
		expect(exit.css?.(0, 1)).toContain('translateY(-6.00px)');
		expect(exit.css?.(0, 1)).not.toContain('scale(');

		const enter = requestListIn(el);
		expect(enter.delay).toBe(35);
		expect(enter.duration).toBe(180);
		expect(enter.easing).toBe(easeOutQuart);
		expect(enter.css?.(0, 1)).toContain('translateY(6.00px)');

		const cardExit = requestCardOut(el);
		expect(cardExit.duration).toBe(100);
		expect(cardExit.easing).toBe(easeOutCubic);
		expect(cardExit.css?.(0, 1)).toContain('transform-origin: 50% 0');
		expect(cardExit.css?.(0, 1)).toContain('pointer-events: none');
		expect(cardExit.css?.(0, 1)).toContain('translateY(-4.00px)');

		const delayedFlip = miruFlip(220, true, 40);
		expect(delayedFlip.delay).toBe(40);

		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);
		expect(requestListOut(el).duration).toBe(0);
		expect(requestCardOut(el).duration).toBe(0);
		expect(miruFlip(220, true, 40).delay).toBe(0);
		const reducedEnter = requestListIn(el);
		expect(reducedEnter.delay).toBe(0);
		expect(reducedEnter.duration).toBe(90);
		expect(reducedEnter.css?.(0.5, 0.5)).toBe('opacity: 0.9000;');
	});

	it('quickScrollToElement animates with easeOutQuart honoring scroll-margin-top, yields on wheel, and snaps under reduced motion', () => {
		const target = document.createElement('section');
		document.body.appendChild(target);
		vi.spyOn(target, 'getBoundingClientRect').mockReturnValue({ top: 640 } as DOMRect);
		vi.spyOn(window, 'getComputedStyle').mockReturnValue({ scrollMarginTop: '40px' } as CSSStyleDeclaration);
		Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 2000 });
		Object.defineProperty(window, 'innerHeight', { configurable: true, value: 800 });
		Object.defineProperty(window, 'scrollY', { configurable: true, value: 0 });
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});

		// Normal motion: animates via rAF and cancels cleanly on user wheel input
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);
		let rafCb: FrameRequestCallback | null = null;
		vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => {
			rafCb = cb;
			return 42;
		});
		const cancelRaf = vi.fn();
		vi.stubGlobal('cancelAnimationFrame', cancelRaf);
		const startNow = 1000;
		vi.spyOn(performance, 'now').mockReturnValue(startNow);

		const stop = quickScrollToElement(target, { duration: 300 });
		expect(rafCb).toBeTruthy();

		// Halfway (150ms): targetY is 640 - 40 = 600; easeOutQuart(0.5) = 0.9375 -> 562.5
		rafCb!(startNow + 150);
		expect(scrollToSpy).toHaveBeenLastCalledWith(0, 600 * easeOutQuart(0.5));

		// If the document shrinks mid-scroll (e.g. filtered log has fewer rows), target clamps live to new maxScroll
		Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 1100 });
		rafCb!(startNow + 225);
		expect(scrollToSpy).toHaveBeenLastCalledWith(0, 300 * easeOutQuart(0.75));
		Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 2000 });

		// Manual wheel input immediately yields control
		window.dispatchEvent(new Event('wheel'));
		expect(cancelRaf).toHaveBeenCalledWith(42);
		stop();

		// Reduced motion: jumps straight to targetY without scheduling rAF
		scrollToSpy.mockClear();
		rafCb = null;
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);
		quickScrollToElement(target, { duration: 300 });
		expect(scrollToSpy).toHaveBeenCalledWith(0, 600);
		expect(rafCb).toBeNull();

		target.remove();
	});

	it('quickScrollToElement supports block=nearest with anchorTop preservation, viewport clamping, and no-op when already anchored', () => {
		const target = document.createElement('div');
		document.body.appendChild(target);
		Object.defineProperty(document.documentElement, 'scrollHeight', { configurable: true, value: 4000 });
		Object.defineProperty(window, 'innerHeight', { configurable: true, value: 900 });
		Object.defineProperty(window, 'scrollY', { configurable: true, value: 1200 });
		const scrollToSpy = vi.spyOn(window, 'scrollTo').mockImplementation(() => {});
		const scrollIntoViewSpy = vi.spyOn(target, 'scrollIntoView').mockImplementation(() => {});
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);

		// Element pushed down to top=2186 after content above grew; anchorTop=820 fits within [16, 900-24-32=844]
		const rectSpy = vi.spyOn(target, 'getBoundingClientRect').mockReturnValue({
			top: 2186,
			height: 32
		} as DOMRect);

		quickScrollToElement(target, {
			block: 'nearest',
			anchorTop: 820,
			topInset: 16,
			bottomInset: 24
		});
		// targetY = 2186 + 1200 - 820 = 2566
		expect(scrollToSpy).toHaveBeenCalledWith(0, 2566);

		// anchorTop below bottom inset is clamped to maxTop (900 - 96 - 76 = 728)
		scrollToSpy.mockClear();
		rectSpy.mockReturnValue({ top: 2000, height: 76 } as DOMRect);
		quickScrollToElement(target, {
			block: 'nearest',
			anchorTop: 860,
			topInset: 80,
			bottomInset: 96
		});
		// targetY = 2000 + 1200 - 728 = 2472
		expect(scrollToSpy).toHaveBeenCalledWith(0, 2472);

		// Already at anchorTop (delta === 0): does not scroll or fall back to scrollIntoView
		scrollToSpy.mockClear();
		scrollIntoViewSpy.mockClear();
		rectSpy.mockReturnValue({ top: 820, height: 32 } as DOMRect);
		quickScrollToElement(target, {
			block: 'nearest',
			anchorTop: 820,
			topInset: 16,
			bottomInset: 24
		});
		expect(scrollToSpy).not.toHaveBeenCalled();
		expect(scrollIntoViewSpy).not.toHaveBeenCalled();

		// Without anchorTop: already in view -> no-op; below viewport -> aligns bottom edge with bottomInset
		rectSpy.mockReturnValue({ top: 400, height: 32 } as DOMRect);
		quickScrollToElement(target, { block: 'nearest', topInset: 16, bottomInset: 24 });
		expect(scrollToSpy).not.toHaveBeenCalled();

		rectSpy.mockReturnValue({ top: 1500, height: 32 } as DOMRect);
		quickScrollToElement(target, { block: 'nearest', topInset: 16, bottomInset: 24 });
		// maxTop = 900 - 24 - 32 = 844 -> targetY = 1500 + 1200 - 844 = 1856
		expect(scrollToSpy).toHaveBeenCalledWith(0, 1856);

		target.remove();
	});

	it('honors explicit data-motion overrides and generates compositor-friendly sweepIn/sweepOut CSS', () => {
		const el = document.createElement('div');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);

		applyMotionPreference('reduced');
		expect(document.documentElement.dataset.motion).toBe('reduced');
		expect(prefersReducedMotion()).toBe(true);
		const reducedSweep = sweepIn(el, { delay: 70 });
		expect(reducedSweep.delay).toBe(0);
		expect(reducedSweep.duration).toBe(100);
		expect(reducedSweep.css?.(0.5, 0.5)).toBe('opacity: 0.5;');
		expect(sweepIn(el, { duration: 0 }).duration).toBe(0);
		expect(sweepOut(el, { duration: 0 }).duration).toBe(0);
		expect(streamCardIn(el, { duration: 0 }).duration).toBe(0);
		expect(streamCardOut(el, { duration: 0 }).duration).toBe(0);

		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);
		applyMotionPreference('full');
		expect(document.documentElement.dataset.motion).toBe('full');
		expect(prefersReducedMotion()).toBe(false);
		const fullSweep = sweepIn(el, { delay: 35 });
		expect(fullSweep.delay).toBe(35);
		expect(fullSweep.duration).toBe(260);
		expect(fullSweep.css?.(0, 1)).toContain('translateY(-10.00px)');

		const fullSweepExit = sweepOut(el);
		expect(fullSweepExit.duration).toBe(150);
		expect(fullSweepExit.css?.(0, 1)).toContain('pointer-events: none');

		applyMotionPreference('system');
		expect(document.documentElement.dataset.motion).toBeUndefined();
		expect(prefersReducedMotion()).toBe(true);
	});

	it('generates calm downward logEventIn/logEventOut CSS and honors reduced motion and duration: 0', () => {
		const el = document.createElement('div');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);

		const enter = logEventIn(el, { delay: 60 });
		expect(enter.duration).toBe(220);
		expect(enter.delay).toBe(60);
		expect(enter.easing).toBe(easeOutQuart);
		expect(enter.css?.(0, 1)).toBe('opacity: 0; transform: translateY(-8.00px);');
		expect(enter.css?.(1, 0)).toBe('opacity: 1; transform: translateY(0.00px);');

		const exit = logEventOut(el);
		expect(exit.duration).toBe(140);
		expect(exit.delay).toBe(0);
		expect(exit.easing).toBe(easeInQuad);
		expect(exit.css?.(1, 0)).toBe('opacity: 1; pointer-events: none; transform: translateY(0.00px);');
		expect(exit.css?.(0, 1)).toBe('opacity: 0; pointer-events: none; transform: translateY(6.00px);');

		// Explicit duration: 0 is honored immediately under full motion
		expect(logEventIn(el, { duration: 0 }).duration).toBe(0);
		expect(logEventOut(el, { duration: 0 }).duration).toBe(0);

		// Reduced motion via matchMedia: opacity-only, 100ms / 80ms, delay: 0, duration: 0 preserved
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: true } as MediaQueryList);
		const reducedEnter = logEventIn(el, { delay: 90 });
		expect(reducedEnter.delay).toBe(0);
		expect(reducedEnter.duration).toBe(100);
		expect(reducedEnter.css?.(0.5, 0.5)).toBe('opacity: 0.5;');
		expect(logEventIn(el, { duration: 0 }).duration).toBe(0);

		const reducedExit = logEventOut(el);
		expect(reducedExit.duration).toBe(80);
		expect(reducedExit.css?.(0.5, 0.5)).toBe('opacity: 0.5; pointer-events: none;');
		expect(logEventOut(el, { duration: 0 }).duration).toBe(0);
	});

	it('scales vertical margins alongside height, padding, and borders in modalBanner to prevent first/last-frame snaps', () => {
		const el = document.createElement('div');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);
		vi.spyOn(el, 'getBoundingClientRect').mockReturnValue({ height: 200 } as DOMRect);
		vi.spyOn(window, 'getComputedStyle').mockReturnValue({
			height: '200px',
			paddingTop: '14px',
			paddingBottom: '8px',
			marginTop: '14px',
			marginBottom: '6px',
			borderTopWidth: '1px',
			borderBottomWidth: '0px'
		} as CSSStyleDeclaration);

		const anim = modalBanner(el, { duration: 220, slideY: 0 });
		expect(anim.duration).toBe(220);
		expect(anim.css?.(0, 1)).toBe(
			'overflow: hidden; min-height: 0; height: 0.00px; padding-top: 0.00px; padding-bottom: 0.00px; margin-top: 0.00px; margin-bottom: 0.00px; border-top-width: 0.00px; border-bottom-width: 0.00px; opacity: 0;'
		);
		expect(anim.css?.(1, 0)).toContain('height: 200.00px;');
		expect(anim.css?.(1, 0)).toContain('margin-top: 14.00px;');
		expect(anim.css?.(1, 0)).toContain('margin-bottom: 6.00px;');

		const withSlide = modalBanner(el);
		expect(withSlide.css?.(0, 1)).toContain('transform: translateY(-6.00px);');

		const customEase = (t: number) => t * t;
		const withCustomEase = modalBanner(el, { duration: 160, slideY: 0, easing: customEase });
		expect(withCustomEase.easing).toBe(customEase);

		// Direction-aware exit collapses at 75% duration with easeOutCubic + anti-guillotine opacity lead,
		// and direction: 'both' caches resting height across mid-flight interruptions
		const exitOnly = modalBanner(el, { duration: 200, slideY: 4 }, { direction: 'out' });
		expect(typeof exitOnly).toBe('object');
		if (typeof exitOnly !== 'function') {
			expect(exitOnly.duration).toBe(150);
			expect(exitOnly.easing).toBe(easeOutCubic);
			expect(exitOnly.css?.(0.15, 0.85)).toContain('opacity: 0.0000;');
			expect(exitOnly.css?.(0.59, 0.41)).toContain('opacity: 0.5000;');
		}

		const deferred = modalBanner(el, { duration: 220, slideY: 4 }, { direction: 'both' });
		expect(typeof deferred).toBe('function');
		if (typeof deferred === 'function') {
			const enterCfg = deferred({ direction: 'in' });
			expect(enterCfg.duration).toBe(220);
			expect(enterCfg.easing).toBe(easeOutQuart);

			// Simulate mid-flight interruption where getBoundingClientRect reports partial height (120px)
			vi.spyOn(el, 'getBoundingClientRect').mockReturnValue({ height: 120 } as DOMRect);
			el.getAnimations = vi.fn(() => [{} as Animation]);
			const exitCfg = deferred({ direction: 'out' });
			expect(exitCfg.duration).toBe(165);
			expect(exitCfg.easing).toBe(easeOutCubic);
			// Reuses cached resting 200px height so reversal starts seamlessly from current height
			expect(exitCfg.css?.(1, 0)).toContain('height: 200.00px;');
		}

		// Reduced motion keeps calm fade-in on enter and unmounts immediately on exit (zero blank void)
		applyMotionPreference('reduced');
		const reducedEnter = modalBanner(el, { duration: 210, slideY: 0 }, { direction: 'in' });
		expect(typeof reducedEnter === 'object' && reducedEnter.duration).toBe(90);
		const reducedExit = modalBanner(el, { duration: 210, slideY: 0 }, { direction: 'out' });
		expect(typeof reducedExit === 'object' && reducedExit.duration).toBe(0);
	});

	it('provides unified miruFlip, logEvent*Options, modeCrossfade, and direction-aware blurCrossfade defaults', () => {
		const el = document.createElement('span');
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);

		const flip = miruFlip(240);
		expect(flip.easing).toBe(easeOutQuart);
		expect(typeof flip.duration === 'function' ? flip.duration(100) : flip.duration).toBe(240);

		const disabledFlip = miruFlip(220, false);
		expect(
			typeof disabledFlip.duration === 'function' ? disabledFlip.duration(100) : disabledFlip.duration
		).toBe(0);

		expect(logEventInOptions(false, 0)).toEqual({ duration: 0 });
		expect(logEventInOptions(true, 2)).toEqual({ duration: 220, delay: 60 });
		expect(logEventInOptions(true, 10)).toEqual({ duration: 220, delay: 120 });
		expect(logEventOutOptions(false)).toEqual({ duration: 0 });
		expect(logEventOutOptions(true)).toEqual({ duration: 140 });

		const modeOut = modeCrossfadeOut(el);
		expect(modeOut.duration).toBe(45);
		expect(modeOut.easing).toBe(easeOutQuart);
		const modeIn = modeCrossfadeIn(el);
		expect(modeIn.duration).toBe(150);
		expect(modeIn.delay).toBe(75);
		expect(modeIn.easing).toBe(easeOutCubic);

		const badgeIn = blurCrossfade(el, {}, { direction: 'in' });
		expect(badgeIn.duration).toBe(215);
		expect(badgeIn.delay).toBe(45);
		expect(badgeIn.easing).toBe(easeOutCubic);
		expect(badgeIn.css?.(0, 1)).not.toContain('position: absolute');

		const badgeOut = blurCrossfade(el, {}, { direction: 'out' });
		expect(badgeOut.duration).toBe(120);
		expect(badgeOut.delay).toBe(0);
		expect(badgeOut.easing).toBe(easeOutCubic);
		expect(badgeOut.css?.(0, 1)).toContain('position: absolute; pointer-events: none;');

		applyMotionPreference('reduced');
		expect(typeof flip.duration === 'function' ? flip.duration(100) : flip.duration).toBe(0);
		expect(blurCrossfade(el, {}, { direction: 'out' }).duration).toBe(0);
		expect(blurCrossfade(el, {}, { direction: 'in' }).duration).toBe(90);
	});

	it('preserves Svelte animate:flip fix() transforms in streamCardOut, sweepOut, and logEventOut so exiting grid cards fade in place', () => {
		const el = document.createElement('div');
		el.style.transform = 'translate(350px, 195px)';
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);
		vi.spyOn(window, 'getComputedStyle').mockReturnValue({
			transform: 'matrix(1, 0, 0, 1, 350, 195)'
		} as CSSStyleDeclaration);

		const cardOut = streamCardOut(el);
		expect(cardOut.css?.(0, 1)).toBe(
			'opacity: 0; pointer-events: none; transform: matrix(1, 0, 0, 1, 350, 195) translateY(-4.00px) scale(0.9700);'
		);

		const recentOut = sweepOut(el);
		expect(recentOut.css?.(0, 1)).toBe(
			'opacity: 0; pointer-events: none; transform: matrix(1, 0, 0, 1, 350, 195) translateY(4.00px) scale(0.9750);'
		);

		const rowOut = logEventOut(el);
		expect(rowOut.css?.(0, 1)).toBe(
			'opacity: 0; pointer-events: none; transform: matrix(1, 0, 0, 1, 350, 195) translateY(6.00px);'
		);
	});

	it('runThemeTransition uses radial clip-path View Transition from origin center and falls back under reduced motion', async () => {
		vi.spyOn(window, 'matchMedia').mockReturnValue({ matches: false } as MediaQueryList);
		Object.defineProperty(window, 'innerWidth', { configurable: true, value: 1000 });
		Object.defineProperty(window, 'innerHeight', { configurable: true, value: 800 });

		const trigger = document.createElement('button');
		vi.spyOn(trigger, 'getBoundingClientRect').mockReturnValue({
			left: 100,
			top: 200,
			width: 40,
			height: 40
		} as DOMRect);

		const animateSpy = vi.fn().mockReturnValue({} as Animation);
		Object.defineProperty(document.documentElement, 'animate', {
			configurable: true,
			value: animateSpy
		});

		let resolveReady!: () => void;
		let resolveFinished!: () => void;
		const startViewTransition = vi.fn((cb: () => void) => {
			cb();
			return {
				ready: new Promise<void>((r) => {
					resolveReady = r;
				}),
				finished: new Promise<void>((r) => {
					resolveFinished = r;
				})
			};
		});
		Object.defineProperty(document, 'startViewTransition', {
			configurable: true,
			value: startViewTransition
		});

		const apply = vi.fn();
		runThemeTransition(apply, { origin: trigger, duration: 360 });
		expect(apply).toHaveBeenCalledTimes(1);
		expect(startViewTransition).toHaveBeenCalledTimes(1);
		expect(document.documentElement.dataset.themeTransition).toBe('true');

		resolveReady();
		await Promise.resolve();
		expect(animateSpy).toHaveBeenCalledTimes(1);
		const [keyframes, timing] = animateSpy.mock.calls[0];
		expect(keyframes.clipPath[0]).toBe('circle(0px at 120.0px 220.0px)');
		// Farthest corner from (120, 220) in 1000x800 is (1000, 800): hypot(880, 580) = 1053.9px
		expect(keyframes.clipPath[1]).toBe('circle(1053.9px at 120.0px 220.0px)');
		expect(timing).toMatchObject({
			duration: 360,
			pseudoElement: '::view-transition-new(root)'
		});

		resolveFinished();
		await Promise.resolve();
		await Promise.resolve();
		expect(document.documentElement.dataset.themeTransition).toBeUndefined();

		// Reduced motion override bypasses startViewTransition and runs apply synchronously
		startViewTransition.mockClear();
		apply.mockClear();
		applyMotionPreference('reduced');
		runThemeTransition(apply, { origin: trigger });
		expect(apply).toHaveBeenCalledTimes(1);
		expect(startViewTransition).not.toHaveBeenCalled();
	});

	it('popoverIn and popoverOut shift along data-side, disable exit pointer events, and degrade to opacity-only under reduced motion', () => {
		const el = document.createElement('div');
		el.setAttribute('data-side', 'bottom');
		const bottomIn = popoverIn(el);
		const bottomOut = popoverOut(el);
		expect(bottomIn.duration).toBe(180);
		expect(bottomOut.duration).toBe(120);
		expect(bottomIn.css?.(0, 1)).toContain('translate3d(0.00px, -8.00px, 0)');
		expect(bottomIn.css?.(0, 1)).toContain('scale(0.9500)');
		expect(bottomOut.css?.(0, 1)).toContain('pointer-events: none;');
		expect(bottomOut.css?.(0, 1)).toContain('translate3d(0.00px, -5.00px, 0)');

		el.setAttribute('data-side', 'top');
		expect(popoverIn(el).css?.(0, 1)).toContain('translate3d(0.00px, 8.00px, 0)');

		el.setAttribute('data-side', 'left');
		expect(popoverIn(el).css?.(0, 1)).toContain('translate3d(8.00px, 0.00px, 0)');

		el.setAttribute('data-side', 'right');
		expect(popoverIn(el).css?.(0, 1)).toContain('translate3d(-8.00px, 0.00px, 0)');

		applyMotionPreference('reduced');
		const reducedIn = popoverIn(el);
		const reducedOut = popoverOut(el);
		expect(reducedIn.duration).toBe(100);
		expect(reducedOut.duration).toBe(80);
		expect(reducedIn.css?.(0.5, 0.5)).toBe('opacity: 0.5;');
		expect(reducedOut.css?.(0.5, 0.5)).toBe('opacity: 0.5; pointer-events: none;');
	});
});
