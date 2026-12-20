import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '$api/client';
import type { ActiveStreamDto } from '$api/types';
import TerminateStreamSheet from './TerminateStreamSheet.svelte';

function makeStream(overrides: Partial<ActiveStreamDto> = {}): ActiveStreamDto {
	return {
		serverId: 'srv-1',
		sessionKey: 'sess-1',
		sessionId: 'guid-1234-5678',
		state: 'playing',
		progressPercent: 73,
		viewOffsetMs: 2_541_000,
		startedAtMs: 1_700_000_000_000,
		lastSeenAtMs: 1_700_000_060_000,
		pausedDurationSec: 0,
		media: {
			ratingKey: '101',
			mediaType: 'movie',
			title: 'Dune: Part Two',
			year: 2024,
			durationMs: 3_480_000
		},
		user: {
			id: 'u-1',
			username: 'alice',
			displayName: 'Alice',
			avatarUrl: '/api/v1/users/u-1/avatar'
		},
		player: {
			name: 'Chrome',
			product: 'Plex Web',
			platform: 'Chrome',
			location: 'wan'
		},
		technical: {
			streamDecision: 'direct_play',
			hwTranscode: false,
			throttled: false,
			bandwidthKbps: 18_400,
			videoResolution: '1080',
			videoCodec: 'hevc',
			audioCodec: 'truehd'
		},
		...overrides
	};
}

describe('TerminateStreamSheet', () => {
	afterEach(() => {
		vi.restoreAllMocks();
		cleanup();
	});

	it('deduplicates player label, normalizes resolution, shows playback progress instead of raw session GUID, and filters contextual presets', () => {
		render(TerminateStreamSheet, {
			props: {
				stream: makeStream(),
				open: true,
				onOpenChange: vi.fn(),
				stale: true
			}
		});

		const dialog = screen.getByRole('dialog');
		expect(screen.getByTestId('terminate-stream-stale').textContent).toContain('Live updates are paused');
		expect(dialog.textContent).not.toContain('Chrome · Chrome');
		expect(dialog.textContent).toContain('1080P');
		expect(dialog.textContent).toContain('42:21 / 58:00 (73%)');
		expect(dialog.textContent).toContain('18.4 Mbps');
		expect(dialog.textContent).not.toContain('guid-1234-5678');

		// 4K Transcode and Paused Too Long presets are hidden for an actively playing 1080p Direct Play stream
		expect(screen.queryByRole('button', { name: '4K Transcode' })).toBeNull();
		expect(screen.queryByRole('button', { name: 'Paused Too Long' })).toBeNull();
		expect(screen.getByRole('button', { name: 'Maintenance' })).toBeTruthy();
		expect(screen.getByRole('button', { name: 'Bandwidth Limit' })).toBeTruthy();

		// Avatar is decorative (empty alt)
		const avatarImg = dialog.querySelector('img');
		expect(avatarImg?.getAttribute('alt')).toBe('');
	});

	it('shows 4K Transcode preset only for 4K video transcodes and promotes Paused Too Long when paused', () => {
		const stream = makeStream({
			state: 'paused',
			technical: {
				streamDecision: 'transcode',
				hwTranscode: true,
				throttled: false,
				bandwidthKbps: 14_000,
				videoResolution: '4k',
				videoCodec: 'hevc',
				audioCodec: 'aac'
			}
		});
		render(TerminateStreamSheet, {
			props: { stream, open: true, onOpenChange: vi.fn() }
		});

		const presetButtons = screen
			.getAllByRole('button')
			.filter((btn) => btn.hasAttribute('aria-pressed'));
		expect(presetButtons.map((btn) => btn.textContent?.trim())).toEqual([
			'Paused Too Long',
			'4K Transcode',
			'Maintenance',
			'Bandwidth Limit'
		]);
	});

	it('offers undo when a preset overwrites custom text, supports Cmd/Ctrl+Enter submit, and disables inputs when streamEnded', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			data: {
				sessionId: 'guid-1234-5678',
				sessionKey: 'sess-1',
				reason: 'Custom note',
				auditEventId: 'aud-1',
				terminatedAtMs: Date.now()
			},
			response: new Response(null, { status: 200 })
		} as never);
		const onOpenChange = vi.fn();
		const { rerender } = render(TerminateStreamSheet, {
			props: { stream: makeStream(), open: true, onOpenChange }
		});

		const textarea = screen.getByPlaceholderText(/Optional message shown/i) as HTMLTextAreaElement;
		await fireEvent.input(textarea, { target: { value: 'Custom note' } });

		await fireEvent.click(screen.getByRole('button', { name: 'Maintenance' }));
		expect(textarea.value).toContain('maintenance');
		expect(screen.getByTestId('terminate-preset-undo')).toBeTruthy();

		await fireEvent.click(screen.getByRole('button', { name: 'Undo overwrite' }));
		expect(textarea.value).toBe('Custom note');
		expect(screen.queryByTestId('terminate-preset-undo')).toBeNull();

		// Shortcut hint is visible while active
		const shortcutHint = screen.getByTestId('terminate-shortcut-hint');
		expect(shortcutHint.textContent).toMatch(/⌘↵|Ctrl\+Enter/);

		// Cmd/Ctrl+Enter submits the form
		await fireEvent.keyDown(textarea, { key: 'Enter', ctrlKey: true });
		await waitFor(() => {
			expect(postSpy).toHaveBeenCalledWith('/api/v1/streams/{sessionId}/terminate', {
				params: { path: { sessionId: 'guid-1234-5678' }, query: { serverId: 'srv-1' } },
				body: { reason: 'Custom note' }
			});
		});

		// When streamEnded becomes true, presets and textarea disable and shortcut hint hides
		await rerender({ stream: makeStream(), open: true, onOpenChange, streamEnded: true });
		expect(textarea.disabled).toBe(true);
		expect(screen.getByRole('button', { name: 'Maintenance' })).toHaveProperty('disabled', true);
		expect(screen.getByRole('button', { name: 'Stream Stopped' })).toHaveProperty('disabled', true);
		expect(screen.queryByTestId('terminate-shortcut-hint')).toBeNull();
	});

	it('disables submit when offline, uses first-class destructiveSolid button styling, and appends a recovery hint on API failure', async () => {
		const postSpy = vi.spyOn(api, 'POST').mockResolvedValueOnce({
			error: {
				type: 'https://miru.hononeko.app/errors/upstream-unavailable',
				title: 'Upstream Unavailable',
				status: 502,
				detail: 'Plex server is unreachable'
			},
			response: new Response(null, { status: 502 })
		} as never);

		const { rerender } = render(TerminateStreamSheet, {
			props: { stream: makeStream(), open: true, onOpenChange: vi.fn(), offline: false }
		});

		const submitBtn = screen.getByRole('button', { name: 'Terminate Stream' });
		expect(submitBtn.className).toContain('bg-danger');
		expect(submitBtn.className).toContain('text-danger-fg');
		expect(submitBtn.className).not.toContain('!bg-danger');

		// API error includes both detail and recovery hint
		await fireEvent.click(submitBtn);
		const errorAlert = await screen.findByTestId('terminate-stream-error');
		expect(errorAlert.getAttribute('role')).toBe('alert');
		expect(errorAlert.textContent).toContain('Plex server is unreachable');
		expect(errorAlert.textContent).toContain('Check that the media server is reachable');

		// Going offline mid-sheet blocks submit & Cmd/Ctrl+Enter
		await rerender({ stream: makeStream(), open: true, onOpenChange: vi.fn(), offline: true });
		expect(screen.getByTestId('terminate-stream-offline').textContent).toContain('offline');
		expect(screen.getByRole('button', { name: 'Offline' })).toHaveProperty('disabled', true);
		expect(screen.queryByTestId('terminate-shortcut-hint')).toBeNull();

		const textarea = screen.getByPlaceholderText(/Optional message shown/i);
		await fireEvent.keyDown(textarea, { key: 'Enter', ctrlKey: true });
		expect(postSpy).toHaveBeenCalledTimes(1);
	});
});
