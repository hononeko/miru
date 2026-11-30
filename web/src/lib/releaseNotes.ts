import { safeHttpUrl } from './utils';

export type ReleaseNoteInline =
	| { type: 'text'; text: string }
	| { type: 'bold'; text: string }
	| { type: 'code'; text: string }
	| { type: 'link'; label: string; href: string };

export type ReleaseNoteBlock =
	| { type: 'heading'; level: 2 | 3 | 4; spans: ReleaseNoteInline[] }
	| { type: 'list'; items: ReleaseNoteInline[][] }
	| { type: 'paragraph'; spans: ReleaseNoteInline[] };

const HEADING_RE = /^(#{1,4})\s+(.*)$/;
const BULLET_RE = /^\s*[-*]\s+(.*)$/;
const DETAILS_OPEN_RE = /^<details(?:\s|>|$)/i;
const DETAILS_CLOSE_RE = /<\/details>/i;
const HTML_ONLY_LINE_RE = /^<\/?(?:summary|details|br|hr|img|div|span|p|ul|ol|li|table|thead|tbody|tr|th|td|a)(?:\s[^>]*)?\/?>(?:.*<\/(?:summary|details|div|span|p)>)?$/i;
const INLINE_HTML_TAG_RE = /<\/?(?:br|summary|details)(?:\s[^>]*)?\/?>/gi;
const INLINE_TOKEN_RE = /\*\*(.+?)\*\*|`([^`]+)`|\[([^\]\n]+)\]\(([^)\s]+)\)/g;

function pushTextSpan(spans: ReleaseNoteInline[], text: string): void {
	if (!text) return;
	const prev = spans[spans.length - 1];
	if (prev && prev.type === 'text') {
		prev.text += text;
	} else {
		spans.push({ type: 'text', text });
	}
}

function stripInlineHtmlTags(raw: string): string {
	let current = raw;
	while (true) {
		const next = current.replace(INLINE_HTML_TAG_RE, '');
		if (next === current) return current;
		current = next;
	}
}

function stripHtmlCommentsOnce(input: string): string {
	let result = '';
	let cursor = 0;
	while (cursor < input.length) {
		const open = input.indexOf('<!--', cursor);
		if (open === -1) {
			result += input.slice(cursor);
			break;
		}
		result += input.slice(cursor, open);
		const close = input.indexOf('-->', open + 4);
		if (close === -1) {
			break;
		}
		cursor = close + 3;
	}
	return result;
}

function stripHtmlComments(input: string): string {
	let current = input;
	while (true) {
		const next = stripHtmlCommentsOnce(current);
		if (next === current) return current;
		current = next;
	}
}

export function parseInlineSpans(raw: string): ReleaseNoteInline[] {
	const cleaned = stripInlineHtmlTags(raw);
	const spans: ReleaseNoteInline[] = [];
	let lastIndex = 0;

	for (const match of cleaned.matchAll(INLINE_TOKEN_RE)) {
		const index = match.index ?? 0;
		if (index > lastIndex) {
			pushTextSpan(spans, cleaned.slice(lastIndex, index));
		}

		if (match[1] !== undefined) {
			spans.push({ type: 'bold', text: match[1] });
		} else if (match[2] !== undefined) {
			spans.push({ type: 'code', text: match[2] });
		} else if (match[3] !== undefined && match[4] !== undefined) {
			const safeHref = safeHttpUrl(match[4]);
			if (safeHref) {
				spans.push({ type: 'link', label: match[3], href: safeHref });
			} else {
				pushTextSpan(spans, match[0]);
			}
		}

		lastIndex = index + match[0].length;
	}

	if (lastIndex < cleaned.length) {
		pushTextSpan(spans, cleaned.slice(lastIndex));
	}

	return spans;
}

function stripCommentsAndDetails(markdown: string): string[] {
	const normalized = markdown.replace(/\r\n?/g, '\n');
	const withoutComments = stripHtmlComments(normalized);
	const lines = withoutComments.split('\n');
	const filtered: string[] = [];
	let inDetails = false;

	for (const line of lines) {
		const trimmed = line.trim();
		if (inDetails) {
			if (DETAILS_CLOSE_RE.test(trimmed)) {
				inDetails = false;
			}
			continue;
		}
		if (DETAILS_OPEN_RE.test(trimmed)) {
			if (!DETAILS_CLOSE_RE.test(trimmed)) {
				inDetails = true;
			}
			continue;
		}
		if (HTML_ONLY_LINE_RE.test(trimmed)) {
			continue;
		}
		filtered.push(line);
	}

	return filtered;
}

export function parseReleaseNotes(markdown: string | null | undefined): ReleaseNoteBlock[] {
	if (!markdown || !markdown.trim()) return [];

	const lines = stripCommentsAndDetails(markdown);
	const blocks: ReleaseNoteBlock[] = [];
	let paragraphLines: string[] = [];
	let listItems: ReleaseNoteInline[][] = [];

	const flushParagraph = () => {
		if (paragraphLines.length === 0) return;
		const spans = parseInlineSpans(paragraphLines.join(' '));
		if (spans.length > 0) {
			blocks.push({ type: 'paragraph', spans });
		}
		paragraphLines = [];
	};

	const flushList = () => {
		if (listItems.length === 0) return;
		blocks.push({ type: 'list', items: listItems });
		listItems = [];
	};

	for (const line of lines) {
		const trimmed = line.trim();
		if (!trimmed) {
			flushParagraph();
			flushList();
			continue;
		}

		const headingMatch = HEADING_RE.exec(trimmed);
		if (headingMatch) {
			flushParagraph();
			flushList();
			const rawLevel = headingMatch[1].length;
			const level = (rawLevel <= 2 ? 2 : rawLevel === 3 ? 3 : 4) as 2 | 3 | 4;
			const spans = parseInlineSpans(headingMatch[2].trim());
			if (spans.length > 0) {
				blocks.push({ type: 'heading', level, spans });
			}
			continue;
		}

		const bulletMatch = BULLET_RE.exec(line);
		if (bulletMatch) {
			flushParagraph();
			const spans = parseInlineSpans(bulletMatch[1].trim());
			if (spans.length > 0) {
				listItems.push(spans);
			}
			continue;
		}

		flushList();
		paragraphLines.push(trimmed);
	}

	flushParagraph();
	flushList();
	return blocks;
}
