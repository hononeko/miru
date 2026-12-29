export type PushDeviceKind = 'mobile' | 'desktop';

/**
 * Converts a raw HTTP User-Agent string into a concise, human-friendly device label
 * for registered Web Push subscriptions (e.g. `"Safari on iOS"`, `"Chrome on Linux"`).
 */
export function formatPushDeviceLabel(userAgent: string | null | undefined): string {
	const raw = userAgent?.trim();
	if (!raw) return 'Browser device';

	const browser = detectBrowser(raw);
	const os = detectOs(raw);

	if (browser && os) return `${browser} on ${os}`;
	if (browser) return browser;
	if (os) return `Browser on ${os}`;
	return 'Browser device';
}

/** Classifies a registered push device User-Agent as mobile or desktop for icon pairing. */
export function detectPushDeviceKind(userAgent: string | null | undefined): PushDeviceKind {
	const raw = userAgent?.trim();
	if (!raw) return 'desktop';
	const os = detectOs(raw);
	if (os === 'iOS' || os === 'Android') return 'mobile';
	if (/\bMobile\b/i.test(raw)) return 'mobile';
	return 'desktop';
}

function detectBrowser(ua: string): string | null {
	if (/\bEdg(?:A|iOS)?\/|\bEdge\//i.test(ua)) return 'Edge';
	if (/\bOPR\/|\bOPiOS\/|\bOpera\b/i.test(ua)) return 'Opera';
	if (/\bSamsungBrowser\//i.test(ua)) return 'Samsung Internet';
	if (/\bVivaldi\//i.test(ua)) return 'Vivaldi';
	if (/\bFirefox\/|\bFxiOS\//i.test(ua)) return 'Firefox';
	if (/\b(?:Chrome|CriOS|Chromium)\//i.test(ua)) return 'Chrome';
	if (/\bSafari\//i.test(ua) || /\bSafari\b/i.test(ua)) return 'Safari';
	return null;
}

function detectOs(ua: string): string | null {
	if (/\b(?:iPhone|iPad|iPod)\b/i.test(ua) || /\bCPU (?:iPhone )?OS \d/i.test(ua)) return 'iOS';
	if (/\bAndroid\b/i.test(ua)) return 'Android';
	if (/\bCrOS\b/i.test(ua)) return 'ChromeOS';
	if (/\bWindows\b/i.test(ua)) return 'Windows';
	if (/\bMacintosh\b|\bMac OS X\b/i.test(ua)) return 'macOS';
	if (/\bLinux\b/i.test(ua)) return 'Linux';
	return null;
}
