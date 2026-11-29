import { cleanup, fireEvent, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import PlayRow, { type PlayRowPlay } from './PlayRow.svelte';

const play: PlayRowPlay = {
	id: 'h-1',
	serverId: 'srv-1',
	serverType: 'plex',
	serverName: 'Home Plex',
	ratingKey: '201',
	mediaType: 'episode',
	title: 'Good News About Hell',
	grandparentTitle: 'Severance',
	parentIndex: 1,
	mediaIndex: 1,
	watchedDurationSec: 3_300,
	completionPercent: 97,
	isWatched: true,
	streamDecision: 'direct_stream',
	hwTranscode: false,
	playerName: 'Apple TV 4K',
	stoppedAtMs: new Date(2026, 10, 22, 21, 5, 0).getTime(),
	userId: 'u-1',
	username: 'alex',
	displayName: 'Alex'
};

describe('PlayRow', () => {
	afterEach(() => cleanup());

	it('shows what was watched, by whom and on what, how it was delivered, for how long, when, and how much', () => {
		render(PlayRow, { props: { play } });

		const row = screen.getByTestId('play-row');
		expect(screen.getByRole('button', { name: 'Severance' })).toBeTruthy();
		expect(row.textContent).toContain('Alex');
		expect(row.textContent).toContain('Apple TV 4K');
		expect(row.textContent).toContain('Direct Stream');
		expect(row.textContent).toContain('97%');
		expect(row.querySelector('time')?.getAttribute('datetime')).toBe(new Date(play.stoppedAtMs).toISOString());
		expect(screen.queryByRole('button', { name: 'Details' })).toBeNull();
	});

	it('leaves out the user where every play is theirs, and sits as a row inside a card', () => {
		render(PlayRow, { props: { play, showUser: false, inset: true } });

		const row = screen.getByTestId('play-row');
		expect(row.textContent).not.toContain('Alex');
		expect(row.className).toContain('bg-elevated');
		expect(row.className).not.toContain('border-border');
	});

	it('offers the play’s details when it can open them', async () => {
		const onopen = vi.fn();
		render(PlayRow, { props: { play, onopen } });

		await fireEvent.click(screen.getByRole('button', { name: 'Details' }));
		expect(onopen).toHaveBeenCalledOnce();
	});
});
