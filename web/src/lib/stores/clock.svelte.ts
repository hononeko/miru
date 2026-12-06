import { browser } from '$app/env';

const TICK_MS = 30_000;

/**
 * One shared "now" for relative times ("12m ago"), so they stay true on a page left open without every timestamp
 * running its own timer. It only ticks while something on the page uses it.
 */
class Clock {
	now = $state(Date.now());

	private timer: ReturnType<typeof setInterval> | null = null;
	private users = 0;

	/** Starts ticking for one more user; call the returned function when that user goes away */
	use(): () => void {
		if (this.users++ === 0) {
			this.now = Date.now();
			if (browser) {
				this.timer = setInterval(() => (this.now = Date.now()), TICK_MS);
			}
		} else if (Date.now() - this.now >= TICK_MS) {
			this.now = Date.now();
		}
		let released = false;
		return () => {
			if (released) return;
			released = true;
			this.users = Math.max(0, this.users - 1);
			if (this.users === 0 && this.timer !== null) {
				clearInterval(this.timer);
				this.timer = null;
			}
		};
	}
}

export const clock = new Clock();
