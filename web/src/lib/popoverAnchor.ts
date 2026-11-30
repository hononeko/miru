export type VirtualAnchor = {
	getBoundingClientRect: () => DOMRect;
	contextElement?: Element;
};

export type PopoverAnchorTarget = HTMLElement | VirtualAnchor;

export type PointerAxisAnchorOptions = {
	wideThreshold?: number;
	tallThreshold?: number;
	edgePadding?: number;
};

const DEFAULT_WIDE_THRESHOLD = 80;
const DEFAULT_TALL_THRESHOLD = 72;
const DEFAULT_EDGE_PADDING = 12;

function clamp(value: number, min: number, max: number): number {
	return Math.min(max, Math.max(min, value));
}

function makeDomRect(left: number, top: number, width: number, height: number): DOMRect {
	if (typeof DOMRect === 'function') {
		return new DOMRect(left, top, width, height);
	}
	const rect = {
		x: left,
		y: top,
		width,
		height,
		top,
		left,
		right: left + width,
		bottom: top + height,
		toJSON() {
			return {
				x: left,
				y: top,
				width,
				height,
				top,
				left,
				right: left + width,
				bottom: top + height
			};
		}
	};
	return rect as DOMRect;
}

/**
 * Anchors a popover at the clicked/tapped coordinate along any axis where the trigger is large
 * enough that centering feels disconnected (wide rows, tall bars), while keeping compact axes
 * centered on the element and falling back to `el` for keyboard or synthetic clicks without coords.
 */
export function createPointerAxisAnchor(
	el: HTMLElement,
	event?: { clientX?: number; clientY?: number; detail?: number } | null,
	options?: PointerAxisAnchorOptions
): PopoverAnchorTarget {
	const wideThreshold = options?.wideThreshold ?? DEFAULT_WIDE_THRESHOLD;
	const tallThreshold = options?.tallThreshold ?? DEFAULT_TALL_THRESHOLD;
	const edgePadding = options?.edgePadding ?? DEFAULT_EDGE_PADDING;

	const rect = el.getBoundingClientRect();
	if (rect.width <= 0 || rect.height <= 0 || !event) {
		return el;
	}

	const clientX = event.clientX ?? 0;
	const clientY = event.clientY ?? 0;
	if (clientX === 0 && clientY === 0) {
		return el;
	}

	const trackX = rect.width >= wideThreshold;
	const trackY = rect.height >= tallThreshold;
	if (!trackX && !trackY) {
		return el;
	}

	const padX = Math.min(edgePadding, rect.width / 2);
	const offsetX = trackX ? clamp(clientX - rect.left, padX, rect.width - padX) : null;

	const padY = Math.min(edgePadding, rect.height / 2);
	const offsetY = trackY ? clamp(clientY - rect.top, padY, rect.height - padY) : null;

	return {
		contextElement: el,
		getBoundingClientRect() {
			const r = el.getBoundingClientRect();
			const left = offsetX !== null ? r.left + Math.min(offsetX, r.width) : r.left;
			const width = offsetX !== null ? 0 : r.width;
			const top = offsetY !== null ? r.top + Math.min(offsetY, r.height) : r.top;
			const height = offsetY !== null ? 0 : r.height;
			return makeDomRect(left, top, width, height);
		}
	};
}

export function resolveTriggerElement(target: PopoverAnchorTarget | null): HTMLElement | null {
	if (!target) return null;
	if (typeof HTMLElement !== 'undefined' && target instanceof HTMLElement) {
		return target;
	}
	if (
		'contextElement' in target &&
		typeof HTMLElement !== 'undefined' &&
		target.contextElement instanceof HTMLElement
	) {
		return target.contextElement;
	}
	return null;
}
