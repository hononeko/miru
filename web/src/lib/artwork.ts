/**
 * Canonical artwork width buckets matching the server-side dimension ladder in
 * `ArtworkProxyService.CANONICAL_DIMENSION_BUCKETS`. Keeping every frontend `w=` request
 * aligned with this ladder prevents L1/L2 cache fragmentation across DPRs and viewports.
 */
export const ARTWORK_WIDTH_BUCKETS = [160, 320, 640, 960, 1280] as const;

export type ArtworkWidthBucket = (typeof ARTWORK_WIDTH_BUCKETS)[number];

export const POSTER_SRCSET_BUCKETS: readonly ArtworkWidthBucket[] = [160, 320, 640, 960];
export const BACKDROP_SRCSET_BUCKETS: readonly ArtworkWidthBucket[] = [640, 960, 1280];

export const DEFAULT_POSTER_WIDTH: ArtworkWidthBucket = 320;
export const DEFAULT_BACKDROP_WIDTH: ArtworkWidthBucket = 960;
export const DEFAULT_AVATAR_SIZE = 40;

export type ArtworkAspect = 'poster' | 'square' | 'backdrop';

const EXPLICIT_DIMENSION_PARAM_RE = /[?&][wh]=/;
const SERVER_ID_PARAM_RE = /[?&]serverId=/;

/**
 * Snaps a requested display width upward to the nearest canonical server bucket in
 * {@link ARTWORK_WIDTH_BUCKETS}, clamping above the largest bucket.
 */
export function quantizeArtworkWidth(requested: number): ArtworkWidthBucket {
	if (!Number.isFinite(requested) || requested <= ARTWORK_WIDTH_BUCKETS[0]) {
		return ARTWORK_WIDTH_BUCKETS[0];
	}
	for (const bucket of ARTWORK_WIDTH_BUCKETS) {
		if (bucket >= requested) return bucket;
	}
	return ARTWORK_WIDTH_BUCKETS[ARTWORK_WIDTH_BUCKETS.length - 1];
}

const SAFE_API_IMAGE_PATH_RE = /^\/api\/v1\/(?:media\/|users\/|auth\/accounts\/|admin\/requests\/[^/?#]+\/poster(?:[?#]|$))/;
const REQUEST_POSTER_PATH_RE = /^\/api\/v1\/admin\/requests\/[^/?#]+\/poster(?:[?#]|$)/;
// eslint-disable-next-line no-control-regex
const UNSAFE_IMAGE_URL_CHAR_RE = /[\u0000-\u001f\u007f\s\\]/;

/**
 * Returns true when a URL is a safe same-origin Miru artwork or avatar proxy path.
 */
export function isSafeApiImageUrl(src: string | null | undefined): src is string {
	if (typeof src !== 'string') return false;
	if (!SAFE_API_IMAGE_PATH_RE.test(src) || UNSAFE_IMAGE_URL_CHAR_RE.test(src)) return false;
	const pathOnly = src.split(/[?#]/, 1)[0];
	return !pathOnly.split('/').some((seg) => seg === '..');
}

function appendQueryParam(url: string, key: string, value: string): string {
	const sep = url.includes('?') ? '&' : '?';
	return `${url}${sep}${key}=${encodeURIComponent(value)}`;
}

/**
 * Resolves a same-origin Miru media/avatar proxy URL, attaching `serverId` and a quantized `w=`
 * parameter for `/api/v1/media/*` URLs unless explicit dimensions are already present.
 */
export function buildProxiedImageUrl(
	src: string | null | undefined,
	options: {
		serverId?: string | null;
		width?: number;
		quantizeWidth?: boolean;
	} = {}
): string | null {
	if (!isSafeApiImageUrl(src)) return null;
	const isMediaPath = src.startsWith('/api/v1/media/');
	const isRequestPosterPath = REQUEST_POSTER_PATH_RE.test(src);
	if (!isMediaPath && !isRequestPosterPath) return src;

	let url = src;
	if (isMediaPath) {
		const sid = options.serverId?.trim();
		if (sid && !SERVER_ID_PARAM_RE.test(url)) {
			url = appendQueryParam(url, 'serverId', sid);
		}
	}
	if (options.quantizeWidth && !EXPLICIT_DIMENSION_PARAM_RE.test(url)) {
		const targetWidth = quantizeArtworkWidth(options.width ?? DEFAULT_POSTER_WIDTH);
		url = appendQueryParam(url, 'w', String(targetWidth));
	}
	return url;
}

/**
 * Builds a DPR-aware `srcset` string strictly from canonical server width buckets for
 * `/api/v1/media/*` and `/api/v1/admin/requests/{id}/poster` URLs that do not already encode
 * explicit `w=` or `h=` parameters.
 */
export function buildMediaArtworkSrcSet(
	src: string | null | undefined,
	options: {
		serverId?: string | null;
		buckets?: readonly ArtworkWidthBucket[];
	} = {}
): string | undefined {
	if (!isSafeApiImageUrl(src)) return undefined;
	const isMediaPath = src.startsWith('/api/v1/media/');
	const isRequestPosterPath = REQUEST_POSTER_PATH_RE.test(src);
	if (!isMediaPath && !isRequestPosterPath) return undefined;
	if (EXPLICIT_DIMENSION_PARAM_RE.test(src)) return undefined;

	let baseUrl = src;
	if (isMediaPath) {
		const sid = options.serverId?.trim();
		if (sid && !SERVER_ID_PARAM_RE.test(baseUrl)) {
			baseUrl = appendQueryParam(baseUrl, 'serverId', sid);
		}
	}

	const buckets = options.buckets ?? POSTER_SRCSET_BUCKETS;
	if (buckets.length === 0) return undefined;

	return buckets.map((bucket) => `${appendQueryParam(baseUrl, 'w', String(bucket))} ${bucket}w`).join(', ');
}

/**
 * Computes integer intrinsic `width` and `height` HTML attributes from an aspect preset and
 * optional explicit dimensions so the browser reserves the exact box ratio before bytes arrive.
 */
export function resolveIntrinsicDimensions(options: {
	variant: 'poster' | 'avatar';
	aspect?: ArtworkAspect;
	width?: number;
	height?: number;
}): { width: number; height: number } {
	const rawWidth =
		options.width !== undefined && Number.isFinite(options.width) && options.width > 0
			? Math.round(options.width)
			: undefined;
	const rawHeight =
		options.height !== undefined && Number.isFinite(options.height) && options.height > 0
			? Math.round(options.height)
			: undefined;

	if (options.variant === 'avatar') {
		const size = rawWidth ?? rawHeight ?? DEFAULT_AVATAR_SIZE;
		return {
			width: rawWidth ?? size,
			height: rawHeight ?? size
		};
	}

	const aspect = options.aspect ?? 'poster';
	const width = rawWidth ?? (aspect === 'backdrop' ? DEFAULT_BACKDROP_WIDTH : DEFAULT_POSTER_WIDTH);
	if (rawHeight !== undefined) {
		return { width, height: rawHeight };
	}
	if (aspect === 'square') {
		return { width, height: width };
	}
	if (aspect === 'backdrop') {
		return { width, height: Math.round((width * 9) / 16) };
	}
	return { width, height: Math.round((width * 3) / 2) };
}
