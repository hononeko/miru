import { describe, expect, it } from 'vitest';
import { extractHistorySearchTokens, type HistorySearchParseOptions } from './historySearchShorthand';

const BASE_OPTIONS: HistorySearchParseOptions = {
	mode: 'commit',
	allowUserFilter: true,
	users: [
		{ id: 'u-alice', username: 'alice', displayName: 'Alice Smith' },
		{ id: 'u-bob', username: 'bob', displayName: 'Bob' }
	],
	availablePlayers: ['Apple TV', 'Plex Web', 'Infuse'],
	availablePlatforms: ['iOS', 'tvOS', 'Chrome']
};

describe('extractHistorySearchTokens', () => {
	it('leaves literal movie and show titles with colons untouched', () => {
		for (const title of [
			'Star Wars: Episode IV',
			'2001: A Space Odyssey',
			'Mission: Impossible',
			'Spider-Man: No Way Home',
			'"decision: transcode"'
		]) {
			const res = extractHistorySearchTokens(title, BASE_OPTIONS);
			expect(res.hasPromotion).toBe(false);
			expect(res.remainingText).toBe(title);
		}
	});

	it('promotes multi-value decision and media type shorthand tokens', () => {
		const res = extractHistorySearchTokens(
			'decision:direct_stream,transcode type:movie,episode Dune',
			BASE_OPTIONS
		);
		expect(res.hasPromotion).toBe(true);
		expect(res.promoted.decisions).toEqual(['direct_stream', 'transcode']);
		expect(res.promoted.mediaTypes).toEqual(['movie', 'episode']);
		expect(res.remainingText).toBe('Dune');
	});

	it('supports aliases and quoted multi-word player/platform/user values', () => {
		const res = extractHistorySearchTokens(
			'is:remux,tc cause:burn_in,audio_codec player:"apple tv","Plex Web" platform:ios user:"Alice Smith"',
			BASE_OPTIONS
		);
		expect(res.hasPromotion).toBe(true);
		expect(res.promoted.decisions).toEqual(['direct_stream', 'transcode']);
		expect(res.promoted.transcodeCauses).toEqual(['subtitle_burn_in', 'audio_codec']);
		expect(res.promoted.players).toEqual(['Apple TV', 'Plex Web']);
		expect(res.promoted.platforms).toEqual(['iOS']);
		expect(res.promoted.userIds).toEqual(['u-alice']);
		expect(res.remainingText).toBe('');
	});

	it('only promotes whitespace-terminated tokens in typing mode', () => {
		const midType = extractHistorySearchTokens('decision:transcode', {
			...BASE_OPTIONS,
			mode: 'typing'
		});
		expect(midType.hasPromotion).toBe(false);
		expect(midType.remainingText).toBe('decision:transcode');

		const terminated = extractHistorySearchTokens('Dune decision:transcode ', {
			...BASE_OPTIONS,
			mode: 'typing'
		});
		expect(terminated.hasPromotion).toBe(true);
		expect(terminated.promoted.decisions).toEqual(['transcode']);
		expect(terminated.remainingText).toBe('Dune ');
	});

	it('keeps unresolved values, unclosed quotes, and admin-only user tokens for non-admins literal', () => {
		const invalidDecision = extractHistorySearchTokens('decision:direct_stream,bogus', BASE_OPTIONS);
		expect(invalidDecision.hasPromotion).toBe(false);
		expect(invalidDecision.remainingText).toBe('decision:direct_stream,bogus');

		const unclosed = extractHistorySearchTokens('player:"Apple TV ', {
			...BASE_OPTIONS,
			mode: 'typing'
		});
		expect(unclosed.hasPromotion).toBe(false);
		expect(unclosed.remainingText).toBe('player:"Apple TV ');

		const nonAdmin = extractHistorySearchTokens('user:alice decision:transcode', {
			...BASE_OPTIONS,
			allowUserFilter: false
		});
		expect(nonAdmin.hasPromotion).toBe(true);
		expect(nonAdmin.promoted.userIds).toEqual([]);
		expect(nonAdmin.promoted.decisions).toEqual(['transcode']);
		expect(nonAdmin.remainingText).toBe('user:alice');

		const unknownUser = extractHistorySearchTokens('user:nobody', BASE_OPTIONS);
		expect(unknownUser.hasPromotion).toBe(false);
		expect(unknownUser.remainingText).toBe('user:nobody');
	});

	it('resolves unambiguous prefix, word-start, and substring partial values', () => {
		const opts: HistorySearchParseOptions = {
			mode: 'commit',
			allowUserFilter: true,
			users: [
				{ id: 'u-alice', username: 'alice', displayName: 'Alice Smith' },
				{ id: 'u-bob', username: 'bob', displayName: 'Bob Jones' }
			],
			availablePlayers: ['Plex for Apple TV', 'Plex for Roku', 'Plex Web', 'Infuse'],
			availablePlatforms: ['Android', 'Android TV', 'tvOS', 'iOS']
		};

		const res = extractHistorySearchTokens(
			'decision:trans type:ep cause:burn,tone player:roku,fuse platform:tv user:ali',
			opts
		);
		expect(res.hasPromotion).toBe(true);
		expect(res.promoted.decisions).toEqual(['transcode']);
		expect(res.promoted.mediaTypes).toEqual(['episode']);
		expect(res.promoted.transcodeCauses).toEqual(['subtitle_burn_in', 'hdr_tone_mapping']);
		expect(res.promoted.players).toEqual(['Plex for Roku', 'Infuse']);
		expect(res.promoted.platforms).toEqual(['tvOS']);
		expect(res.promoted.userIds).toEqual(['u-alice']);
		expect(res.remainingText).toBe('');

		// Word-start match on user display name surname and player word
		const wordRes = extractHistorySearchTokens('user:smith player:apple', opts);
		expect(wordRes.hasPromotion).toBe(true);
		expect(wordRes.promoted.userIds).toEqual(['u-alice']);
		expect(wordRes.promoted.players).toEqual(['Plex for Apple TV']);
	});

	it('prefers exact matches over prefixes and leaves ambiguous or 1-char partials unpromoted', () => {
		const opts: HistorySearchParseOptions = {
			mode: 'commit',
			allowUserFilter: true,
			users: [
				{ id: 'u-alice', username: 'alice', displayName: 'Alice Smith' },
				{ id: 'u-alex', username: 'alex', displayName: 'Alex Mercer' }
			],
			availablePlayers: ['Plex for Roku', 'Plex Web'],
			availablePlatforms: ['Android', 'Android TV', 'iOS']
		};

		// Exact match wins even when another option shares the prefix
		const exactAndroid = extractHistorySearchTokens('platform:android', opts);
		expect(exactAndroid.hasPromotion).toBe(true);
		expect(exactAndroid.promoted.platforms).toEqual(['Android']);

		// Ambiguous partials stay unpromoted instead of guessing
		for (const ambiguous of [
			'decision:direct_',
			'cause:sub',
			'platform:and',
			'player:plex',
			'user:al'
		]) {
			const res = extractHistorySearchTokens(ambiguous, opts);
			expect(res.hasPromotion).toBe(false);
			expect(res.remainingText).toBe(ambiguous);
		}

		// 1-char values do not trigger partial matching
		for (const tooShort of ['user:b', 'decision:t', 'player:r']) {
			const res = extractHistorySearchTokens(tooShort, opts);
			expect(res.hasPromotion).toBe(false);
			expect(res.remainingText).toBe(tooShort);
		}

		// Unlisted player with 0 known matches still falls back to literal value
		const unlisted = extractHistorySearchTokens('player:VLC', opts);
		expect(unlisted.hasPromotion).toBe(true);
		expect(unlisted.promoted.players).toEqual(['VLC']);
	});

	it('filters live on unambiguous partial tokens without trailing space and omits incomplete trailing facet tokens from literal q', () => {
		const opts: HistorySearchParseOptions = {
			mode: 'live',
			allowUserFilter: true,
			users: [
				{ id: 'u-alice', username: 'alice', displayName: 'Alice Smith' },
				{ id: 'u-bob', username: 'bob', displayName: 'Bob Jones' }
			],
			availablePlayers: ['Plex for Roku', 'Plex Web'],
			availablePlatforms: ['Android', 'Android TV', 'tvOS']
		};

		// Unambiguous >=2 char partial filters immediately without needing space/Enter
		const liveMatch = extractHistorySearchTokens('Dune decision:tr', opts);
		expect(liveMatch.hasPromotion).toBe(true);
		expect(liveMatch.promoted.decisions).toEqual(['transcode']);
		expect(liveMatch.remainingText).toBe('Dune');

		// Incomplete/ambiguous trailing recognized token does not leak into literal q and is not impossible
		for (const pending of ['Dune decision:', 'Dune decision:d', 'Dune decision:di', 'Dune player:pl']) {
			const res = extractHistorySearchTokens(pending, opts);
			expect(res.hasPromotion).toBe(false);
			expect(res.impossibleMatch).toBe(false);
			expect(res.remainingText).toBe('Dune');
		}

		// Non-matching closed-set facet values (>= 2 chars) flag impossibleMatch so UI renders 0 results
		for (const impossible of ['user:blablabla', 'decision:blablabla', 'type:blablabla', 'cause:blablabla']) {
			const res = extractHistorySearchTokens(impossible, opts);
			expect(res.hasPromotion).toBe(false);
			expect(res.impossibleMatch).toBe(true);
		}

		// Movie title with unrecognized colon prefix still searches literally in live mode
		const movieTitle = extractHistorySearchTokens('Star Wars: Episode IV', opts);
		expect(movieTitle.hasPromotion).toBe(false);
		expect(movieTitle.impossibleMatch).toBe(false);
		expect(movieTitle.unrecognizedTokens).toEqual([]);
		expect(movieTitle.remainingText).toBe('Star Wars: Episode IV');
	});

	it('supports hw_transcode and sw_transcode decision aliases and reports unrecognized closed-set tokens', () => {
		const hwSw = extractHistorySearchTokens('decision:hw,sw is:hw_transcode,sw_transcode', BASE_OPTIONS);
		expect(hwSw.hasPromotion).toBe(true);
		expect(hwSw.promoted.decisions).toEqual(['hw_transcode', 'sw_transcode']);
		expect(hwSw.unrecognizedTokens).toEqual([]);
		expect(hwSw.remainingText).toBe('');

		const bogus = extractHistorySearchTokens('decision:bogus user:nobody', {
			...BASE_OPTIONS,
			mode: 'live'
		});
		expect(bogus.hasPromotion).toBe(false);
		expect(bogus.impossibleMatch).toBe(true);
		expect(bogus.unrecognizedTokens).toEqual([
			expect.objectContaining({
				token: 'decision:bogus',
				key: 'decision',
				values: ['bogus']
			}),
			expect.objectContaining({
				token: 'user:nobody',
				key: 'user',
				values: ['nobody']
			})
		]);
		expect(bogus.unrecognizedTokens[0].hint).toContain('hw_transcode');
		expect(bogus.unrecognizedTokens[0].hint).toContain('sw_transcode');

		// 1-char incomplete values are pending, not unrecognized
		const shortVal = extractHistorySearchTokens('decision:z', { ...BASE_OPTIONS, mode: 'live' });
		expect(shortVal.impossibleMatch).toBe(false);
		expect(shortVal.unrecognizedTokens).toEqual([]);
	});

	it('builds mediaType diagnostic hints dynamically from musicEnabled and liveTvEnabled options', () => {
		const bothEnabled = extractHistorySearchTokens('type:bogus', {
			...BASE_OPTIONS,
			mode: 'live'
		});
		expect(bothEnabled.unrecognizedTokens[0]?.hint).toBe('Try movie, episode, track, clip, or live_tv');

		const bothDisabled = extractHistorySearchTokens('type:bogus', {
			...BASE_OPTIONS,
			mode: 'live',
			musicEnabled: false,
			liveTvEnabled: false
		});
		expect(bothDisabled.unrecognizedTokens[0]?.hint).toBe('Try movie, episode, or clip');

		const musicOnly = extractHistorySearchTokens('type:bogus', {
			...BASE_OPTIONS,
			mode: 'live',
			musicEnabled: true,
			liveTvEnabled: false
		});
		expect(musicOnly.unrecognizedTokens[0]?.hint).toBe('Try movie, episode, track, or clip');

		const liveTvOnly = extractHistorySearchTokens('type:bogus', {
			...BASE_OPTIONS,
			mode: 'live',
			musicEnabled: false,
			liveTvEnabled: true
		});
		expect(liveTvOnly.unrecognizedTokens[0]?.hint).toBe('Try movie, episode, clip, or live_tv');
	});
});
