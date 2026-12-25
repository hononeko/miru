import { clsx, type ClassValue } from 'clsx';
import { twMerge } from 'tailwind-merge';

export function cn(...inputs: ClassValue[]): string {
	return twMerge(clsx(inputs));
}

export function safeHttpUrl(raw: string | null | undefined): string | null {
	const trimmed = raw?.trim();
	if (!trimmed) return null;
	let parsed: URL;
	try {
		parsed = new URL(trimmed);
	} catch {
		return null;
	}
	if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
	if (!parsed.host || parsed.username || parsed.password) return null;
	return parsed.toString();
}

export function safeInitial(name: string | null | undefined): string {
	const trimmed = (name ?? '').trim();
	return trimmed ? trimmed[0].toUpperCase() : '?';
}

/** Returns up to two uppercase initials for avatar fallbacks (e.g. "Yuki Tanaka" -> "YT", "diana" -> "D"). */
export function safeInitials(name: string | null | undefined): string {
	const trimmed = (name ?? '').trim();
	if (!trimmed) return '?';
	const parts = trimmed.split(/[\s._-]+/).filter(Boolean);
	if (parts.length >= 2) {
		return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
	}
	return trimmed[0].toUpperCase();
}

export const MIN_PASSWORD_LENGTH = 12;

export function validatePassword(password: string): string | null {
	const missing: string[] = [];
	if (password.length < MIN_PASSWORD_LENGTH) {
		missing.push(`at least ${MIN_PASSWORD_LENGTH} characters`);
	}
	if (!/[a-z]/.test(password)) {
		missing.push('at least 1 lowercase letter');
	}
	if (!/[A-Z]/.test(password)) {
		missing.push('at least 1 uppercase letter');
	}
	if (!/[0-9]/.test(password)) {
		missing.push('at least 1 digit');
	}
	return missing.length === 0 ? null : `Password must contain ${missing.join(', ')}.`;
}

export type PaginationItem = number | 'ellipsis';

/** Builds a compact, bounded sequence of 1-based page numbers with `'ellipsis'` markers. */
export function buildPaginationItems(currentPage: number, totalPages: number): PaginationItem[] {
	const total = Math.floor(totalPages);
	if (total <= 0) return [];
	if (total <= 7) {
		return Array.from({ length: total }, (_, idx) => idx + 1);
	}
	const current = Math.min(Math.max(1, Math.floor(currentPage)), total);
	if (current <= 4) {
		return [1, 2, 3, 4, 5, 'ellipsis', total];
	}
	if (current >= total - 3) {
		return [1, 'ellipsis', total - 4, total - 3, total - 2, total - 1, total];
	}
	return [1, 'ellipsis', current - 1, current, current + 1, 'ellipsis', total];
}

/**
 * Returns false on coarse-pointer (touch) primary inputs so opening a modal or
 * advancing a wizard step doesn't immediately pop the mobile virtual keyboard.
 */
export function shouldAutoFocusInput(): boolean {
	if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return true;
	return !window.matchMedia('(pointer: coarse)').matches;
}
