// happy-dom eagerly rejects Animation.finished inside Animation.cancel() even when never observed,
// causing spurious AbortError unhandled rejections when Svelte 5 aborts transitions during test cleanup.
if (typeof Element !== 'undefined' && typeof Element.prototype.animate === 'function') {
	const nativeAnimate = Element.prototype.animate;
	Element.prototype.animate = function (...args) {
		const anim = nativeAnimate.apply(this, args);
		anim?.finished?.catch(() => {});
		return anim;
	};
}
