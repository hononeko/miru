import { describe, expect, it } from 'vitest';
import { parseInlineSpans, parseReleaseNotes } from './releaseNotes';

describe('parseReleaseNotes', () => {
	it('returns empty array for blank or missing input', () => {
		expect(parseReleaseNotes('')).toEqual([]);
		expect(parseReleaseNotes('   \n  ')).toEqual([]);
		expect(parseReleaseNotes(null)).toEqual([]);
		expect(parseReleaseNotes(undefined)).toEqual([]);
	});

	it('parses headings, bullet lists, and paragraphs into structured blocks', () => {
		const md = [
			'## Highlights',
			'',
			'A short summary across',
			'two lines.',
			'',
			'### Features',
			'- Added **release check** endpoint',
			'* Support `UPDATE_CHECK_ENABLED` config',
			'',
			'#### Notes',
			'See [changelog](https://github.com/hononeko/miru/releases/tag/v1.7.0) for details.'
		].join('\n');

		expect(parseReleaseNotes(md)).toEqual([
			{ type: 'heading', level: 2, spans: [{ type: 'text', text: 'Highlights' }] },
			{ type: 'paragraph', spans: [{ type: 'text', text: 'A short summary across two lines.' }] },
			{ type: 'heading', level: 3, spans: [{ type: 'text', text: 'Features' }] },
			{
				type: 'list',
				items: [
					[
						{ type: 'text', text: 'Added ' },
						{ type: 'bold', text: 'release check' },
						{ type: 'text', text: ' endpoint' }
					],
					[
						{ type: 'text', text: 'Support ' },
						{ type: 'code', text: 'UPDATE_CHECK_ENABLED' },
						{ type: 'text', text: ' config' }
					]
				]
			},
			{ type: 'heading', level: 4, spans: [{ type: 'text', text: 'Notes' }] },
			{
				type: 'paragraph',
				spans: [
					{ type: 'text', text: 'See ' },
					{
						type: 'link',
						label: 'changelog',
						href: 'https://github.com/hononeko/miru/releases/tag/v1.7.0'
					},
					{ type: 'text', text: ' for details.' }
				]
			}
		]);
	});

	it('strips <details>/<summary> blocks, HTML comments, and standalone HTML tags', () => {
		const md = [
			'<!-- auto-generated -->',
			'## Changes',
			'- Improved startup speed',
			'',
			'<details>',
			'<summary>Container image digests</summary>',
			'',
			'ghcr.io/hononeko/miru@sha256:deadbeef',
			'</details>'
		].join('\n');

		expect(parseReleaseNotes(md)).toEqual([
			{ type: 'heading', level: 2, spans: [{ type: 'text', text: 'Changes' }] },
			{ type: 'list', items: [[{ type: 'text', text: 'Improved startup speed' }]] }
		]);
	});

	it('strips nested, crafted, and unclosed HTML comments and nested inline HTML tags', () => {
		expect(parseReleaseNotes('<!<!-- -->-- hidden -->Visible note')).toEqual([
			{ type: 'paragraph', spans: [{ type: 'text', text: 'Visible note' }] }
		]);
		expect(parseReleaseNotes('Keep this <!-- unclosed comment')).toEqual([
			{ type: 'paragraph', spans: [{ type: 'text', text: 'Keep this' }] }
		]);
		expect(parseInlineSpans('Hello <b<br>r>World')).toEqual([{ type: 'text', text: 'Hello World' }]);
	});

	it('allows only http:// and https:// links and keeps unsafe schemes as plain text', () => {
		expect(
			parseInlineSpans(
				'Try [http](http://example.com) and [https](https://github.com/hononeko/miru) but block [xss](javascript:alert(1)) and [data](data:text/html,hi) and [rel](/local)'
			)
		).toEqual([
			{ type: 'text', text: 'Try ' },
			{ type: 'link', label: 'http', href: 'http://example.com/' },
			{ type: 'text', text: ' and ' },
			{ type: 'link', label: 'https', href: 'https://github.com/hononeko/miru' },
			{
				type: 'text',
				text: ' but block [xss](javascript:alert(1)) and [data](data:text/html,hi) and [rel](/local)'
			}
		]);
	});
});
