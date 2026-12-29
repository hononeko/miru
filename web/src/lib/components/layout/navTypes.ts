import type { Component } from 'svelte';
import type { BadgeTone } from '$components/ui/badgeTones';

export interface AppShellNavItem {
	href: string;
	label: string;
	icon: Component<{ class?: string; 'aria-hidden'?: boolean | 'true' | 'false' }>;
	badge: string | null;
	badgeLabel?: string;
	badgeTone?: 'accent' | 'quiet';
	updateAvailable?: boolean;
	seasonalYear?: number;
}

export interface LiveUpdatesDisplay {
	label: string;
	shortLabel: string;
	tone: BadgeTone;
	dotClass: string;
	textClass: string;
	pulse: boolean;
	title: string;
}

export interface SingleServerDisplay {
	name: string;
	label: string;
	dotClass: string;
	textClass: string;
	title: string;
	srDescription: string | null;
	tone: BadgeTone;
	pulse: boolean;
	mobileLabel: string;
}

export interface CollapsedStatusDisplay {
	compactCount: string | null;
	degraded: boolean;
	dotClass: string;
	ariaLabel: string;
	title: string;
}

export function isNavRouteActive(href: string, pathname: string): boolean {
	if (href === '/') return pathname === '/';
	return pathname === href || pathname.startsWith(`${href}/`);
}
