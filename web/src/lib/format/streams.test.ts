import { describe, expect, it } from 'vitest';
import {
	filterStreamsByCapabilities,
	formatActiveStreamBadge,
	formatMediaTitle,
	formatPlayerNetwork,
	formatStreamDecision,
	formatSubtitleDecision,
	formatViewerPlayerSuffix,
	getDecisionMeta,
	hasHistoricalCompletion,
	isLiveTvMedia,
	isTrackMedia,
	mediaUserLabel,
	sortActiveStreams,
	streamAttentionRank
} from './streams';

describe('stream decisions and technical formatters', () => {
	it('formats subtitle decisions without leaking raw none/ignore values', () => {
		expect(formatSubtitleDecision('none', null)).toBeNull();
		expect(formatSubtitleDecision('ignore', null)).toBeNull();
		expect(formatSubtitleDecision('none', 'srt')).toBe('SRT');
		expect(formatSubtitleDecision('burn', 'pgs')).toBe('Burn-in (PGS)');
		expect(formatSubtitleDecision('copy', 'ass')).toBe('Copy (ASS)');
		expect(formatSubtitleDecision('transcode', 'srt')).toBe('Transcode (SRT)');
		expect(formatSubtitleDecision('custom', null)).toBe('Custom');
	});

	it('maps stream decisions and HW transcode flags cleanly with consistent long and short labels', () => {
		expect(getDecisionMeta('direct_play', false)).toEqual({
			label: 'Direct Play',
			shortLabel: 'Direct Play',
			tone: 'direct-play',
			kind: 'direct_play'
		});
		expect(getDecisionMeta('direct_stream', false)).toEqual({
			label: 'Direct Stream',
			shortLabel: 'Direct Stream',
			tone: 'direct-stream',
			kind: 'direct_stream'
		});
		expect(getDecisionMeta('transcode', true)).toEqual({
			label: 'HW Transcode',
			shortLabel: 'HW Transcode',
			tone: 'hw-transcode',
			kind: 'hw_transcode'
		});
		expect(getDecisionMeta('transcode', false)).toEqual({
			label: 'SW Transcode',
			shortLabel: 'SW Transcode',
			tone: 'sw-transcode',
			kind: 'sw_transcode'
		});
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: 'direct_stream',
				audioDecision: 'transcode',
				mediaType: 'movie'
			})
		).toEqual({
			label: 'Direct Stream',
			shortLabel: 'Direct Stream',
			tone: 'direct-stream',
			kind: 'direct_stream'
		});
		expect(
			getDecisionMeta('transcode', true, {
				videoDecision: 'copy',
				audioDecision: 'transcode',
				mediaType: 'episode'
			})
		).toEqual({
			label: 'Direct Stream',
			shortLabel: 'Direct Stream',
			tone: 'direct-stream',
			kind: 'direct_stream'
		});
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: null,
				audioDecision: 'transcode',
				mediaType: 'track'
			})
		).toEqual({
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		});
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: null,
				audioDecision: null,
				mediaType: 'track'
			})
		).toEqual({
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		});
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: 'transcode',
				audioDecision: 'copy',
				mediaType: 'movie'
			})
		).toEqual({
			label: 'SW Transcode',
			shortLabel: 'SW Transcode',
			tone: 'sw-transcode',
			kind: 'sw_transcode'
		});

		expect(formatStreamDecision('direct_play')).toBe('Direct Play');
		expect(formatStreamDecision('direct_stream')).toBe('Direct Stream');
		expect(formatStreamDecision('copy')).toBe('Direct Stream');
		expect(formatStreamDecision('transcode')).toBe('Transcode');
		expect(formatStreamDecision('transcode', true)).toBe('HW Transcode');
		expect(formatStreamDecision('transcode', false)).toBe('SW Transcode');
		expect(formatStreamDecision(null)).toBeNull();
		expect(getDecisionMeta('audio_transcode')).toEqual({
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		});
		expect(formatStreamDecision('audio_transcode')).toBe('Audio Transcode');
	});

	it('sorts active streams by triage urgency in attention mode and chronologically in started mode', () => {
		const mk = (
			id: string,
			startedAtMs: number,
			state: string,
			technical: {
				streamDecision: string;
				hwTranscode?: boolean;
				throttled?: boolean;
				transcodeSpeed?: number | null;
			}
		) => ({
			id,
			state,
			startedAtMs,
			media: { mediaType: 'movie' },
			technical: {
				hwTranscode: false,
				throttled: false,
				...technical
			}
		});

		const paused = mk('paused', 100, 'paused', { streamDecision: 'direct_play' });
		const directPlay = mk('dp', 200, 'playing', { streamDecision: 'direct_play' });
		const hwTranscode = mk('hw', 300, 'playing', {
			streamDecision: 'transcode',
			hwTranscode: true,
			transcodeSpeed: 2.1
		});
		const swTranscode = mk('sw', 400, 'playing', {
			streamDecision: 'transcode',
			hwTranscode: false,
			transcodeSpeed: 1.4
		});
		const slowTranscode = mk('slow', 500, 'playing', {
			streamDecision: 'transcode',
			hwTranscode: true,
			transcodeSpeed: 0.7
		});
		const buffering = mk('buf', 600, 'buffering', { streamDecision: 'direct_play' });

		expect(streamAttentionRank(buffering)).toBe(0);
		expect(streamAttentionRank(slowTranscode)).toBe(1);
		expect(streamAttentionRank(swTranscode)).toBe(2);
		expect(streamAttentionRank(hwTranscode)).toBe(2);
		expect(streamAttentionRank(directPlay)).toBe(2);
		expect(streamAttentionRank(paused)).toBe(3);

		const input = [paused, directPlay, hwTranscode, swTranscode, slowTranscode, buffering];
		expect(sortActiveStreams(input, 'attention').map((s) => s.id)).toEqual([
			'buf',
			'slow',
			'dp',
			'hw',
			'sw',
			'paused'
		]);
		expect(sortActiveStreams(input, 'started').map((s) => s.id)).toEqual([
			'paused',
			'dp',
			'hw',
			'sw',
			'slow',
			'buf'
		]);

		const a = mk('a', 100, 'playing', {
			streamDecision: 'transcode',
			hwTranscode: true,
			transcodeSpeed: 12.5
		});
		const b = mk('b', 200, 'playing', { streamDecision: 'direct_play' });
		const resumedOrder = new Map([['a', 201]]);
		expect(sortActiveStreams([a, b], 'attention', resumedOrder, (s) => s.id).map((s) => s.id)).toEqual([
			'b',
			'a'
		]);
		expect(sortActiveStreams([a, b], 'started', resumedOrder, (s) => s.id).map((s) => s.id)).toEqual([
			'a',
			'b'
		]);
	});
});

describe('media titles, stream badges, and player formatters', () => {
	it('formats episode, movie, track, and live_tv titles and active badges', () => {
		const episode = {
			ratingKey: 'rk-1',
			mediaType: 'episode',
			title: 'Tomorrow',
			grandparentTitle: 'The Bear',
			parentIndex: 3,
			mediaIndex: 1,
			durationMs: 1_800_000
		};
		expect(formatActiveStreamBadge({ state: 'paused', serverName: 'Home Plex', media: episode }, false)).toEqual({
			label: 'Paused · The Bear S03E01',
			tone: 'neutral',
			pulse: false
		});
		expect(formatActiveStreamBadge({ state: 'playing', serverName: 'Home Plex', media: episode }, true)).toEqual({
			label: 'Playing · The Bear S03E01 · Home Plex',
			tone: 'success',
			pulse: true
		});
		expect(
			formatActiveStreamBadge(
				{ state: 'buffering', serverName: null, media: { ...episode, mediaType: 'movie', title: 'Dune' } },
				false
			)
		).toEqual({
			label: 'Buffering · Dune',
			tone: 'warning',
			pulse: true
		});

		expect(
			formatMediaTitle({
				mediaType: 'episode',
				title: "Trojan's Horse",
				grandparentTitle: 'Severance',
				parentIndex: 2,
				mediaIndex: 5
			})
		).toEqual({
			primary: 'Severance',
			secondary: "S02 · E05 — Trojan's Horse"
		});
		expect(
			formatMediaTitle({
				mediaType: 'episode',
				title: 'Futurama - S01E03 - I, Roommate',
				grandparentTitle: 'Futurama',
				parentIndex: 1,
				mediaIndex: 3
			})
		).toEqual({
			primary: 'Futurama',
			secondary: 'S01 · E03 — I, Roommate'
		});
		expect(
			formatMediaTitle({
				mediaType: 'episode',
				title: 'Futurama - S01E03',
				grandparentTitle: 'Futurama',
				parentIndex: 1,
				mediaIndex: 3
			})
		).toEqual({
			primary: 'Futurama',
			secondary: 'S01 · E03'
		});
		expect(
			formatMediaTitle({
				mediaType: 'episode',
				title: 'S01E03 — Space Pilot 3000',
				grandparentTitle: 'Futurama',
				parentIndex: 1,
				mediaIndex: 3
			})
		).toEqual({
			primary: 'Futurama',
			secondary: 'S01 · E03 — Space Pilot 3000'
		});
		expect(formatMediaTitle({ mediaType: 'movie', title: 'Dune: Part Two', year: 2024 })).toEqual({
			primary: 'Dune: Part Two',
			secondary: '2024 · Movie'
		});
		expect(
			formatMediaTitle({
				mediaType: 'TRACK',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: null
			})
		).toEqual({
			primary: 'Feather',
			secondary: 'Modal Soul'
		});
		expect(
			formatActiveStreamBadge(
				{
					state: 'playing',
					serverName: null,
					media: {
						ratingKey: 'trk-1',
						mediaType: 'TRACK',
						title: 'Feather',
						parentTitle: 'Modal Soul',
						grandparentTitle: null,
						durationMs: 180_000
					}
				},
				false
			)
		).toEqual({
			label: 'Playing · Modal Soul · Feather',
			tone: 'success',
			pulse: true
		});
	});

	it('classifies Live TV and music tracks and filters streams by feature capabilities', () => {
		expect(isLiveTvMedia('live_tv')).toBe(true);
		expect(isLiveTvMedia('LIVE_TV')).toBe(true);
		expect(isLiveTvMedia('movie')).toBe(false);
		expect(isTrackMedia('track')).toBe(true);
		expect(hasHistoricalCompletion('live_tv')).toBe(false);
		expect(hasHistoricalCompletion('movie')).toBe(true);

		const streams = [
			{ id: 'm', media: { mediaType: 'movie' } },
			{ id: 't', media: { mediaType: 'track' } },
			{ id: 'l', media: { mediaType: 'live_tv' } }
		];
		expect(filterStreamsByCapabilities(streams, { musicEnabled: false, liveTvEnabled: false }).map((s) => s.id)).toEqual(['m']);
		expect(filterStreamsByCapabilities(streams, { musicEnabled: true, liveTvEnabled: false }).map((s) => s.id)).toEqual(['m', 't']);
		expect(filterStreamsByCapabilities(streams, { musicEnabled: true, liveTvEnabled: true }).map((s) => s.id)).toEqual(['m', 't', 'l']);

		expect(formatMediaTitle({ mediaType: 'live_tv', title: 'SportsCenter', grandparentTitle: 'ESPN HD' })).toEqual({
			primary: 'ESPN HD',
			secondary: 'SportsCenter'
		});
		expect(formatMediaTitle({ mediaType: 'live_tv', title: 'ESPN HD', grandparentTitle: 'ESPN HD' })).toEqual({
			primary: 'ESPN HD',
			secondary: 'Live TV'
		});
		expect(formatMediaTitle({ mediaType: 'live_tv', title: 'BBC News', grandparentTitle: null })).toEqual({
			primary: 'BBC News',
			secondary: 'Live TV'
		});

		const badge = formatActiveStreamBadge({
			state: 'playing',
			serverName: 'Dispatcharr',
			media: {
				ratingKey: 'ch-1',
				mediaType: 'live_tv',
				title: 'SportsCenter',
				grandparentTitle: 'ESPN HD',
				durationMs: 0
			}
		});
		expect(badge.label).toBe('Live · ESPN HD · SportsCenter');
		expect(badge.tone).toBe('accent');
		expect(badge.pulse).toBe(true);
	});

	it('formats player network labels, viewer suffixes, and deactivated user labels', () => {
		expect(formatPlayerNetwork({ location: 'lan', ipAddress: '192.168.1.50' })).toBe('LAN · 192.168.1.50');
		expect(
			formatPlayerNetwork({
				location: 'wan',
				ipAddress: '2001:0db8:85a3:0000:0000:8a2e:0370:7334'
			})
		).toBe('WAN · 2001:0db8:85a3:0000:0000:8a2e:0370:7334');
		expect(formatPlayerNetwork({ location: 'lan', ipAddress: 'fe80::1ff:fe23:4567:890a%eth0' })).toBe(
			'LAN · fe80::1ff:fe23:4567:890a%eth0'
		);
		expect(formatPlayerNetwork({ location: null, ipAddress: '::1' })).toBe('::1');
		expect(formatPlayerNetwork({ location: 'wan', ipAddress: null })).toBe('WAN');
		expect(formatPlayerNetwork({})).toBe('—');

		expect(formatViewerPlayerSuffix('TiviMate', 'TiviMate (192.168.1.42) · Android TV')).toBe(
			'192.168.1.42 · Android TV'
		);
		expect(formatViewerPlayerSuffix('VLC', 'VLC (203.0.113.19)')).toBe('203.0.113.19');
		expect(formatViewerPlayerSuffix('TiviMate', 'TiviMate · Android TV')).toBe('Android TV');
		expect(formatViewerPlayerSuffix('TiviMate', 'TiviMate')).toBeNull();
		expect(formatViewerPlayerSuffix('Alice', "Alice's iPad · iOS")).toBe("Alice's iPad · iOS");
		expect(formatViewerPlayerSuffix('Alice', 'Apple TV · tvOS')).toBe('Apple TV · tvOS');
		expect(formatViewerPlayerSuffix(null, 'Infuse (192.168.1.88)')).toBe('Infuse (192.168.1.88)');

		expect(mediaUserLabel('Alice', false)).toBe('Alice');
		expect(mediaUserLabel('Alice', undefined)).toBe('Alice');
		expect(mediaUserLabel('Alice', null)).toBe('Alice');
		expect(mediaUserLabel('Alice', true)).toBe('Alice (deactivated)');
	});
});
