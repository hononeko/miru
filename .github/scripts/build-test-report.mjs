#!/usr/bin/env node
// Generates a static GitHub Pages quality report, Shields.io badge JSONs,
// summary.json, and optional GitHub Step Summary Markdown from Miru's CI test
// and coverage outputs. Zero external dependencies (runs on Node 20+ or Bun).

import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

const FONT_ASSETS = [
	{
		family: 'Josefin Sans',
		weight: '100 700',
		src: 'node_modules/@fontsource-variable/josefin-sans/files/josefin-sans-latin-wght-normal.woff2',
		dest: 'josefin-sans.woff2'
	},
	{
		family: 'Montserrat',
		weight: '100 900',
		src: 'node_modules/@fontsource-variable/montserrat/files/montserrat-latin-wght-normal.woff2',
		dest: 'montserrat.woff2'
	},
	{
		family: 'Inter',
		weight: '100 900',
		src: 'node_modules/@fontsource-variable/inter/files/inter-latin-wght-normal.woff2',
		dest: 'inter.woff2'
	},
	{
		family: 'JetBrains Mono',
		weight: '100 800',
		src: 'node_modules/@fontsource-variable/jetbrains-mono/files/jetbrains-mono-latin-wght-normal.woff2',
		dest: 'jetbrains-mono.woff2'
	}
];

function round1(value) {
	const rounded = Math.round(Math.abs(value) * 10) / 10;
	return rounded === 0 ? 0 : Math.sign(value) * rounded;
}

function escapeHtml(value) {
	return String(value)
		.replaceAll('&', '&amp;')
		.replaceAll('<', '&lt;')
		.replaceAll('>', '&gt;')
		.replaceAll('"', '&quot;')
		.replaceAll("'", '&#39;');
}

function formatNumber(n) {
	return new Intl.NumberFormat('en-US').format(n);
}

export function formatDeltaInt(delta) {
	if (!Number.isFinite(delta) || delta === 0) return '';
	return delta > 0 ? `(+${formatNumber(delta)})` : `(-${formatNumber(Math.abs(delta))})`;
}

export function formatDeltaPercent(delta) {
	if (!Number.isFinite(delta)) return '';
	const rounded = round1(delta);
	if (rounded === 0) return '';
	return rounded > 0 ? `(+${rounded.toFixed(1)}%)` : `(-${Math.abs(rounded).toFixed(1)}%)`;
}

function withDeltaInt(value, delta) {
	const d = formatDeltaInt(delta);
	return d ? `${value} ${d}` : value;
}

function boldWithDeltaInt(value, delta) {
	const d = formatDeltaInt(delta);
	return d ? `**${value}** ${d}` : `**${value}**`;
}

function boldWithDeltaPct(value, delta) {
	const d = formatDeltaPercent(delta);
	return d ? `**${value}** ${d}` : `**${value}**`;
}

function extractCoverageCounter(counter) {
	if (!counter || typeof counter !== 'object') return null;
	return {
		covered: Number(counter.covered ?? 0),
		total: Number(counter.total ?? 0),
		percent: Number(counter.percent ?? 0)
	};
}

function formatShortDate(iso) {
	if (!iso || typeof iso !== 'string') return '—';
	const d = new Date(iso);
	if (Number.isNaN(d.getTime())) return iso.slice(0, 10);
	return d.toISOString().slice(0, 10);
}

export function compareSemverDesc(a, b) {
	const parse = (tag) => {
		const match = String(tag ?? '')
			.trim()
			.match(/^v?(\d+)\.(\d+)\.(\d+)(?:-(.+))?$/);
		if (!match) return null;
		return {
			major: Number.parseInt(match[1], 10),
			minor: Number.parseInt(match[2], 10),
			patch: Number.parseInt(match[3], 10),
			pre: match[4] ?? ''
		};
	};
	const pa = parse(a);
	const pb = parse(b);
	if (pa && pb) {
		if (pa.major !== pb.major) return pb.major - pa.major;
		if (pa.minor !== pb.minor) return pb.minor - pa.minor;
		if (pa.patch !== pb.patch) return pb.patch - pa.patch;
		if (pa.pre !== pb.pre) {
			if (!pa.pre) return -1;
			if (!pb.pre) return 1;
			return pb.pre.localeCompare(pa.pre);
		}
		return 0;
	}
	if (pa) return -1;
	if (pb) return 1;
	return String(b ?? '').localeCompare(String(a ?? ''));
}

function extractBaseline(raw, releaseTagOverride = '') {
	if (!raw || typeof raw !== 'object' || !raw.totals || typeof raw.totals !== 'object') {
		return null;
	}
	const releaseTag =
		(typeof releaseTagOverride === 'string' && releaseTagOverride.trim()) ||
		(typeof raw.releaseTag === 'string' ? raw.releaseTag.trim() : '') ||
		(typeof raw.tag === 'string' ? raw.tag.trim() : '');
	const commit = typeof raw.commit === 'string' ? raw.commit : '';
	const shortCommit =
		typeof raw.shortCommit === 'string' && raw.shortCommit ? raw.shortCommit : commit ? commit.slice(0, 7) : '';

	const suites = Array.isArray(raw.suites)
		? raw.suites
				.filter((s) => s && typeof s === 'object' && typeof s.id === 'string')
				.map((s) => ({
					id: s.id,
					tests: Number(s.tests ?? 0),
					passed: Number(s.passed ?? 0),
					failed: Number(s.failed ?? 0),
					skipped: Number(s.skipped ?? 0),
					suitesCount: Number(s.suitesCount ?? 0)
				}))
		: [];

	let coverage = null;
	if (raw.coverage && typeof raw.coverage === 'object') {
		coverage = {
			line: extractCoverageCounter(raw.coverage.line),
			branch: extractCoverageCounter(raw.coverage.branch),
			instruction: extractCoverageCounter(raw.coverage.instruction),
			method: extractCoverageCounter(raw.coverage.method),
			class: extractCoverageCounter(raw.coverage.class)
		};
	}

	const scanTotals =
		raw.scanTotals && typeof raw.scanTotals === 'object'
			? {
					checks: Number(raw.scanTotals.checks ?? 0),
					passed: Number(raw.scanTotals.passed ?? 0),
					failed: Number(raw.scanTotals.failed ?? 0),
					findings: Number(raw.scanTotals.findings ?? 0)
				}
			: null;

	const scans = Array.isArray(raw.scans)
		? raw.scans
				.filter((s) => s && typeof s === 'object' && typeof s.id === 'string')
				.map((s) => ({
					id: s.id,
					findings: Number(s.findings ?? 0)
				}))
		: [];

	const releasedAt = typeof raw.releasedAt === 'string' ? raw.releasedAt : '';

	return {
		...(releaseTag ? { releaseTag } : {}),
		...(releasedAt ? { releasedAt } : {}),
		commit,
		shortCommit,
		generatedAt: typeof raw.generatedAt === 'string' ? raw.generatedAt : '',
		totals: {
			tests: Number(raw.totals.tests ?? 0),
			passed: Number(raw.totals.passed ?? 0),
			failed: Number(raw.totals.failed ?? 0),
			skipped: Number(raw.totals.skipped ?? 0),
			suites: Number(raw.totals.suites ?? 0)
		},
		suites,
		coverage,
		scanTotals,
		scans
	};
}

export function extractReleaseEntry(raw, { tag = '', releasedAt = '' } = {}) {
	const resolvedTag = (typeof tag === 'string' && tag.trim()) || (typeof raw?.tag === 'string' ? raw.tag.trim() : '');
	if (!resolvedTag) return null;
	const base = extractBaseline(raw, resolvedTag);
	if (!base) return null;
	const resolvedDate =
		(typeof releasedAt === 'string' && releasedAt.trim()) ||
		base.releasedAt ||
		base.generatedAt ||
		'';
	return {
		tag: resolvedTag,
		commit: base.commit,
		shortCommit: base.shortCommit,
		releasedAt: resolvedDate,
		generatedAt: base.generatedAt,
		totals: base.totals,
		suites: base.suites,
		coverage: base.coverage,
		scanTotals: base.scanTotals,
		scans: base.scans,
		previousTag: null,
		deltas: null
	};
}

export function mergeReleaseHistory(existingHistory, additions = [], { repository = 'hononeko/miru', updatedAt = '' } = {}) {
	const byTag = new Map();

	const existingReleases = Array.isArray(existingHistory?.releases) ? existingHistory.releases : [];
	for (const item of existingReleases) {
		const normalized = extractReleaseEntry(item);
		if (normalized) byTag.set(normalized.tag, normalized);
	}

	for (const item of additions) {
		if (!item || typeof item !== 'object') continue;
		const source = item.summary && typeof item.summary === 'object' ? item.summary : item;
		const normalized = extractReleaseEntry(source, {
			tag: item.tag ?? source.tag ?? '',
			releasedAt: item.releasedAt ?? source.releasedAt ?? ''
		});
		if (normalized) byTag.set(normalized.tag, normalized);
	}

	const releases = Array.from(byTag.values()).sort((a, b) => compareSemverDesc(a.tag, b.tag));
	for (let i = 0; i < releases.length; i += 1) {
		const curr = releases[i];
		const prev = releases[i + 1] ?? null;
		curr.previousTag = prev ? prev.tag : null;
		curr.deltas = prev ? computeDeltas(curr, prev) : null;
	}

	return {
		schemaVersion: 1,
		updatedAt: updatedAt || new Date().toISOString(),
		repository,
		releases
	};
}

export function resolveReleaseBaseline(releaseHistory, baselineTag = '', currentCommit = '', fallbackSummary = null) {
	const tag = typeof baselineTag === 'string' ? baselineTag.trim() : '';
	const releases = Array.isArray(releaseHistory?.releases) ? releaseHistory.releases : [];

	if (tag) {
		const matched = releases.find((r) => r && r.tag === tag);
		if (matched && (!currentCommit || !matched.commit || matched.commit !== currentCommit)) {
			return extractBaseline(matched, matched.tag);
		}
		if (
			fallbackSummary?.previousRelease &&
			typeof fallbackSummary.previousRelease === 'object' &&
			fallbackSummary.previousRelease.releaseTag === tag
		) {
			if (
				!currentCommit ||
				!fallbackSummary.previousRelease.commit ||
				fallbackSummary.previousRelease.commit !== currentCommit
			) {
				return extractBaseline(fallbackSummary.previousRelease, tag);
			}
		}
		if (
			fallbackSummary?.previous &&
			typeof fallbackSummary.previous === 'object' &&
			fallbackSummary.previous.releaseTag === tag
		) {
			if (
				!currentCommit ||
				!fallbackSummary.previous.commit ||
				fallbackSummary.previous.commit !== currentCommit
			) {
				return extractBaseline(fallbackSummary.previous, tag);
			}
		}
		return null;
	}

	for (const entry of releases) {
		if (!entry || !entry.tag) continue;
		if (currentCommit && entry.commit && entry.commit === currentCommit) continue;
		return extractBaseline(entry, entry.tag);
	}
	return null;
}

export function resolveBaseline(previousData, currentCommit = '', options = {}) {
	if (!previousData || typeof previousData !== 'object') return null;
	const baselineTag = typeof options.baselineTag === 'string' ? options.baselineTag.trim() : '';

	if (baselineTag) {
		if (
			previousData.previous &&
			typeof previousData.previous === 'object' &&
			previousData.previous.releaseTag === baselineTag
		) {
			if (!currentCommit || !previousData.previous.commit || previousData.previous.commit !== currentCommit) {
				return extractBaseline(previousData.previous, baselineTag);
			}
			return null;
		}
		if (currentCommit && previousData.commit && previousData.commit === currentCommit) {
			return null;
		}
		return extractBaseline(previousData, baselineTag);
	}

	if (currentCommit && previousData.commit && previousData.commit === currentCommit) {
		if (previousData.previous && typeof previousData.previous === 'object') {
			if (!previousData.previous.commit || previousData.previous.commit !== currentCommit) {
				const extracted = extractBaseline(previousData.previous);
				if (extracted) delete extracted.releaseTag;
				return extracted;
			}
		}
		return null;
	}
	// Strip any legacy releaseTag when resolving pure commit-over-commit baseline
	const extracted = extractBaseline(previousData);
	if (extracted) delete extracted.releaseTag;
	return extracted;
}

export function computeDeltas(current, baseline) {
	if (!baseline) return null;

	const totals = {
		tests: current.totals.tests - baseline.totals.tests,
		passed: current.totals.passed - baseline.totals.passed,
		failed: current.totals.failed - baseline.totals.failed,
		skipped: current.totals.skipped - baseline.totals.skipped,
		suites: current.totals.suites - baseline.totals.suites
	};

	const prevSuitesById = new Map(baseline.suites.map((s) => [s.id, s]));
	const suites = {};
	for (const suite of current.suites) {
		const prev = prevSuitesById.get(suite.id);
		if (!prev) continue;
		suites[suite.id] = {
			tests: suite.tests - prev.tests,
			passed: suite.passed - prev.passed,
			failed: suite.failed - prev.failed,
			skipped: suite.skipped - prev.skipped,
			suitesCount: suite.suitesCount - prev.suitesCount
		};
	}

	let coverage = null;
	if (current.coverage && baseline.coverage) {
		coverage = {};
		for (const key of ['line', 'branch', 'instruction', 'method', 'class']) {
			const currM = current.coverage[key];
			const prevM = baseline.coverage[key];
			if (currM && prevM) {
				coverage[key] = {
					percent: round1(currM.percent - prevM.percent),
					covered: currM.covered - prevM.covered,
					total: currM.total - prevM.total
				};
			}
		}
	}

	let scanTotals = null;
	if (
		current.scanTotals &&
		baseline.scanTotals &&
		current.scans.length > 0 &&
		baseline.scanTotals.checks > 0
	) {
		scanTotals = {
			findings: current.scanTotals.findings - baseline.scanTotals.findings,
			failed: current.scanTotals.failed - baseline.scanTotals.failed
		};
	}

	const prevScansById = new Map((baseline.scans ?? []).map((s) => [s.id, s]));
	const scans = {};
	for (const scan of current.scans ?? []) {
		const prevScan = prevScansById.get(scan.id);
		if (!prevScan) continue;
		scans[scan.id] = {
			findings: scan.findings - prevScan.findings
		};
	}

	return { totals, suites, coverage, scanTotals, scans };
}

export function formatDuration(ms) {
	if (!Number.isFinite(ms) || ms <= 0) return '—';
	if (ms < 1000) return `${Math.round(ms)}ms`;
	const totalSeconds = ms / 1000;
	if (totalSeconds < 60) return `${totalSeconds.toFixed(1)}s`;
	const minutes = Math.floor(totalSeconds / 60);
	const seconds = Math.round(totalSeconds % 60);
	if (seconds === 60) return `${minutes + 1}m 0s`;
	return `${minutes}m ${seconds}s`;
}

function parseXmlAttributes(tag) {
	const attrs = {};
	const re = /([A-Za-z_][\w:.-]*)\s*=\s*"([^"]*)"/g;
	for (const match of tag.matchAll(re)) {
		attrs[match[1]] = match[2];
	}
	return attrs;
}

function walkFiles(dir, predicate) {
	if (!dir || !fs.existsSync(dir)) return [];
	const results = [];
	const stack = [dir];
	while (stack.length > 0) {
		const current = stack.pop();
		const entries = fs.readdirSync(current, { withFileTypes: true });
		for (const entry of entries) {
			const full = path.join(current, entry.name);
			if (entry.isDirectory()) {
				stack.push(full);
			} else if (entry.isFile() && predicate(full, entry.name)) {
				results.push(full);
			}
		}
	}
	return results.sort();
}

export function parseJUnitXml(xmlText) {
	let tests = 0;
	let failed = 0;
	let skipped = 0;
	let durationMs = 0;
	let suitesCount = 0;

	const suiteTagRe = /<testsuite\b[^>]*>/g;
	for (const match of xmlText.matchAll(suiteTagRe)) {
		const attrs = parseXmlAttributes(match[0]);
		const t = Number.parseInt(attrs.tests ?? '0', 10) || 0;
		const f = Number.parseInt(attrs.failures ?? '0', 10) || 0;
		const e = Number.parseInt(attrs.errors ?? '0', 10) || 0;
		const s = Number.parseInt(attrs.skipped ?? attrs.disabled ?? '0', 10) || 0;
		const sec = Number.parseFloat(attrs.time ?? '0') || 0;

		tests += t;
		failed += f + e;
		skipped += s;
		durationMs += Math.round(sec * 1000);
		suitesCount += 1;
	}

	const passed = Math.max(0, tests - failed - skipped);
	return { tests, passed, failed, skipped, durationMs, suitesCount };
}

export function parseJUnitDir(dir) {
	const files = walkFiles(dir, (_full, name) => name.endsWith('.xml'));
	const agg = { tests: 0, passed: 0, failed: 0, skipped: 0, durationMs: 0, suitesCount: 0 };
	for (const file of files) {
		const parsed = parseJUnitXml(fs.readFileSync(file, 'utf8'));
		agg.tests += parsed.tests;
		agg.passed += parsed.passed;
		agg.failed += parsed.failed;
		agg.skipped += parsed.skipped;
		agg.durationMs += parsed.durationMs;
		agg.suitesCount += parsed.suitesCount;
	}
	return agg;
}

export function parseVitestJson(jsonText) {
	const data = JSON.parse(jsonText);
	const tests = Number(data.numTotalTests ?? 0);
	const passed = Number(data.numPassedTests ?? 0);
	const failed = Number(data.numFailedTests ?? 0);
	const skipped = Number(data.numPendingTests ?? 0) + Number(data.numTodoTests ?? 0);
	const testResults = Array.isArray(data.testResults) ? data.testResults : [];

	let durationMs = 0;
	const startTime = Number(data.startTime ?? 0);
	let maxEndTime = 0;
	let sumAssertionsMs = 0;
	for (const fileResult of testResults) {
		if (typeof fileResult.endTime === 'number' && fileResult.endTime > maxEndTime) {
			maxEndTime = fileResult.endTime;
		}
		if (Array.isArray(fileResult.assertionResults)) {
			for (const assertion of fileResult.assertionResults) {
				if (typeof assertion.duration === 'number') {
					sumAssertionsMs += assertion.duration;
				}
			}
		}
	}
	if (startTime > 0 && maxEndTime >= startTime) {
		durationMs = Math.round(maxEndTime - startTime);
	} else {
		durationMs = Math.round(sumAssertionsMs);
	}

	return {
		tests,
		passed,
		failed,
		skipped,
		durationMs,
		suitesCount: testResults.length
	};
}

export function parsePlaywrightJson(jsonText) {
	const data = JSON.parse(jsonText);
	const stats = data.stats ?? {};
	const expected = Number(stats.expected ?? 0);
	const flaky = Number(stats.flaky ?? 0);
	const failed = Number(stats.unexpected ?? 0);
	const skipped = Number(stats.skipped ?? 0);
	const passed = expected + flaky;
	const tests = passed + failed + skipped;
	const durationMs = Math.round(Number(stats.duration ?? 0));
	const suitesCount = Array.isArray(data.suites) ? data.suites.length : 0;

	return {
		tests,
		passed,
		failed,
		skipped,
		flaky,
		durationMs,
		suitesCount
	};
}

function makeCounter(covered, missed) {
	const total = covered + missed;
	const percent = total === 0 ? 100 : round1((covered / total) * 100);
	return { covered, missed, total, percent };
}

function parseCountersFromTail(tailXml) {
	const counters = {};
	const counterRe = /<counter\b[^>]*>/g;
	for (const match of tailXml.matchAll(counterRe)) {
		const attrs = parseXmlAttributes(match[0]);
		const type = (attrs.type ?? '').toLowerCase();
		if (!type) continue;
		const missed = Number.parseInt(attrs.missed ?? '0', 10) || 0;
		const covered = Number.parseInt(attrs.covered ?? '0', 10) || 0;
		counters[type] = makeCounter(covered, missed);
	}
	return counters;
}

export function parseKoverXml(xmlText) {
	const packages = [];
	const packageRe = /<package\s+name="([^"]+)"[^>]*>([\s\S]*?)<\/package>/g;
	let lastPackageEnd = 0;

	for (const match of xmlText.matchAll(packageRe)) {
		const rawName = match[1];
		const body = match[2];
		lastPackageEnd = match.index + match[0].length;

		const lastChildClose = Math.max(body.lastIndexOf('</sourcefile>'), body.lastIndexOf('</class>'));
		const tail = lastChildClose >= 0 ? body.slice(lastChildClose) : body;
		const counters = parseCountersFromTail(tail);

		packages.push({
			name: rawName.replaceAll('/', '.'),
			line: counters.line ?? makeCounter(0, 0),
			branch: counters.branch ?? makeCounter(0, 0),
			instruction: counters.instruction ?? makeCounter(0, 0),
			method: counters.method ?? makeCounter(0, 0),
			class: counters.class ?? makeCounter(0, 0)
		});
	}

	const reportClose = xmlText.lastIndexOf('</report>');
	const rootTail = reportClose >= lastPackageEnd ? xmlText.slice(lastPackageEnd, reportClose) : '';
	const rootCounters = parseCountersFromTail(rootTail);

	packages.sort((a, b) => b.line.total - a.line.total || a.name.localeCompare(b.name));

	return {
		line: rootCounters.line ?? makeCounter(0, 0),
		branch: rootCounters.branch ?? makeCounter(0, 0),
		instruction: rootCounters.instruction ?? makeCounter(0, 0),
		method: rootCounters.method ?? makeCounter(0, 0),
		class: rootCounters.class ?? makeCounter(0, 0),
		packages
	};
}

export function parseTrivyDir(dir) {
	const files = walkFiles(dir, (_full, name) => name.endsWith('.json'));
	if (files.length === 0) return null;

	const arches = [];
	let critical = 0;
	let high = 0;
	let medium = 0;
	let low = 0;
	let unknown = 0;
	let targetsCount = 0;

	for (const file of files) {
		const base = path.basename(file).toLowerCase();
		const archMatch = base.match(/(amd64|arm64)/);
		if (archMatch && !arches.includes(archMatch[1])) {
			arches.push(archMatch[1]);
		}
		const data = JSON.parse(fs.readFileSync(file, 'utf8'));
		const results = Array.isArray(data.Results) ? data.Results : [];
		targetsCount += results.length;
		for (const res of results) {
			const vulns = Array.isArray(res.Vulnerabilities) ? res.Vulnerabilities : [];
			for (const vuln of vulns) {
				const sev = String(vuln.Severity ?? '').toUpperCase();
				if (sev === 'CRITICAL') critical += 1;
				else if (sev === 'HIGH') high += 1;
				else if (sev === 'MEDIUM') medium += 1;
				else if (sev === 'LOW') low += 1;
				else unknown += 1;
			}
		}
	}

	arches.sort();
	const findings = critical + high + medium + low + unknown;
	const archLabel = arches.length > 0 ? arches.join(' & ') : 'container';
	return {
		id: 'trivy',
		label: 'Trivy Container CVE Scan',
		description: 'Distroless multi-arch image vulnerability scan (CRITICAL/HIGH blocking gate, ignore-unfixed)',
		scope: `${archLabel} · ${formatNumber(targetsCount)} ${targetsCount === 1 ? 'target' : 'targets'}`,
		findings,
		findingsLabel: `${formatNumber(critical)} critical · ${formatNumber(high)} high`,
		status: findings === 0 ? 'passed' : 'failed',
		critical,
		high,
		medium,
		low,
		targetsCount,
		arches
	};
}

export function parseDetektDir(dir) {
	const files = walkFiles(dir, (_full, name) => name.endsWith('.xml'));
	if (files.length === 0) return null;

	let findings = 0;
	for (const file of files) {
		const xml = fs.readFileSync(file, 'utf8');
		const matches = xml.match(/<error\b[^>]*>/g);
		if (matches) findings += matches.length;
	}

	return {
		id: 'detekt',
		label: 'Detekt Static Analysis',
		description: 'Type-resolved Kotlin static analysis across main and test sources',
		scope: `${formatNumber(files.length)} module reports`,
		findings,
		findingsLabel: `${formatNumber(findings)} ${findings === 1 ? 'issue' : 'issues'}`,
		status: findings === 0 ? 'passed' : 'failed',
		reportsCount: files.length
	};
}

export function parseCodeqlJson(jsonText) {
	const data = JSON.parse(jsonText);
	const openAlerts = Number(data.openAlerts ?? 0);
	const languages = Array.isArray(data.languages) ? data.languages.filter(Boolean) : [];
	return {
		id: 'codeql',
		label: 'CodeQL SAST',
		description: 'GitHub Code Scanning (security-extended query suite) on main',
		scope: languages.length > 0 ? languages.join(', ') : 'java-kotlin, javascript-typescript, actions',
		findings: openAlerts,
		findingsLabel: `${formatNumber(openAlerts)} open ${openAlerts === 1 ? 'alert' : 'alerts'}`,
		status: openAlerts === 0 ? 'passed' : 'failed',
		languages
	};
}

export function parseCheckItemsJson(jsonText) {
	const data = JSON.parse(jsonText);
	const items = Array.isArray(data) ? data : [];
	return items.map((item) => {
		const findings = Number(item.findings ?? 0);
		const passed = item.status ? item.status === 'passed' : findings === 0;
		return {
			id: String(item.id ?? 'check'),
			label: String(item.label ?? 'Static Check'),
			description: String(item.description ?? ''),
			scope: String(item.scope ?? ''),
			findings,
			findingsLabel: String(item.findingsLabel ?? `${formatNumber(findings)} findings`),
			status: passed ? 'passed' : 'failed'
		};
	});
}

export function coverageBadgeColor(percent) {
	if (percent >= 85) return 'brightgreen';
	if (percent >= 75) return 'green';
	if (percent >= 65) return 'yellowgreen';
	if (percent >= 50) return 'yellow';
	return 'orange';
}

export function buildBadges(summary) {
	const { tests, passed, failed } = summary.totals;
	let testsColor = 'lightgrey';
	let testsMessage = 'no data';
	if (tests > 0) {
		if (failed > 0) {
			testsColor = 'red';
			testsMessage = `${formatNumber(failed)} failed / ${formatNumber(tests)} ↗`;
		} else {
			testsColor = 'brightgreen';
			testsMessage = `${formatNumber(passed)} passing ↗`;
		}
	}

	const linePercent = summary.coverage?.line?.percent;
	const coverageBadge =
		typeof linePercent === 'number'
			? {
					schemaVersion: 1,
					label: 'coverage',
					message: `${linePercent.toFixed(1)}%`,
					color: coverageBadgeColor(linePercent)
				}
			: {
					schemaVersion: 1,
					label: 'coverage',
					message: 'unknown',
					color: 'lightgrey'
				};

	const scans = Array.isArray(summary.scans) ? summary.scans : [];
	const scanFindings = summary.scanTotals?.findings ?? 0;
	const scanFailed = summary.scanTotals?.failed ?? 0;
	const trivy = scans.find((s) => s.id === 'trivy');
	let securityBadge = {
		schemaVersion: 1,
		label: 'security',
		message: 'no data',
		color: 'lightgrey'
	};
	if (scans.length > 0) {
		if (scanFindings > 0 || scanFailed > 0) {
			securityBadge = {
				schemaVersion: 1,
				label: 'security',
				message: `${formatNumber(scanFindings)} findings`,
				color: 'red'
			};
		} else {
			securityBadge = {
				schemaVersion: 1,
				label: 'security',
				message: trivy ? '0 CVEs · 0 findings' : '0 findings',
				color: 'brightgreen'
			};
		}
	}

	return {
		tests: {
			schemaVersion: 1,
			label: 'tests',
			message: testsMessage,
			color: testsColor
		},
		coverage: coverageBadge,
		security: securityBadge
	};
}

export function renderMarkdownSummary(summary, pagesUrl) {
	const lines = [];
	const primaryDeltas = summary.deltas ?? summary.releaseDeltas;
	const commitLabel = summary.previous?.shortCommit || '';
	const releaseLabel = summary.previousRelease?.releaseTag || '';
	lines.push('### Published Quality & Test Report');
	lines.push('');
	if (pagesUrl) {
		lines.push(`- **Report:** ${pagesUrl}`);
	}
	if (summary.shortCommit) {
		const vsParts = [];
		if (commitLabel) vsParts.push(`vs \`${commitLabel}\``);
		if (releaseLabel) vsParts.push(`vs \`${releaseLabel}\``);
		const vsSuffix = vsParts.length > 0 ? ` (${vsParts.join(' · ')})` : '';
		lines.push(`- **Commit:** \`${summary.shortCommit}\`${vsSuffix}`);
	}
	lines.push('');
	lines.push('| Suite | Specs | Passed | Skipped | Failed | Duration |');
	lines.push('| :--- | ---: | ---: | ---: | ---: | ---: |');
	for (const suite of summary.suites) {
		const sd = primaryDeltas?.suites?.[suite.id];
		const specsLabel = withDeltaInt(formatNumber(suite.suitesCount), sd?.suitesCount);
		const passedBase = withDeltaInt(formatNumber(suite.passed), sd?.passed);
		const passedLabel =
			suite.flaky && suite.flaky > 0 ? `${passedBase} (${suite.flaky} retried)` : passedBase;
		const skippedLabel = withDeltaInt(formatNumber(suite.skipped), sd?.skipped);
		const failedLabel = withDeltaInt(formatNumber(suite.failed), sd?.failed);
		lines.push(
			`| ${suite.label} | ${specsLabel} | ${passedLabel} | ${skippedLabel} | ${failedLabel} | ${formatDuration(suite.durationMs)} |`
		);
	}
	const td = primaryDeltas?.totals;
	lines.push(
		`| **Total** | ${boldWithDeltaInt(formatNumber(summary.totals.suites), td?.suites)} | ${boldWithDeltaInt(formatNumber(summary.totals.passed), td?.passed)} | ${boldWithDeltaInt(formatNumber(summary.totals.skipped), td?.skipped)} | ${boldWithDeltaInt(formatNumber(summary.totals.failed), td?.failed)} | — |`
	);

	if (summary.coverage) {
		const c = summary.coverage;
		const cd = primaryDeltas?.coverage;
		lines.push('');
		lines.push(
			`**Backend Coverage (Kover):** Line ${boldWithDeltaPct(`${c.line.percent.toFixed(1)}%`, cd?.line?.percent)} (${formatNumber(c.line.covered)}/${formatNumber(c.line.total)}) · ` +
				`Branch ${boldWithDeltaPct(`${c.branch.percent.toFixed(1)}%`, cd?.branch?.percent)} · ` +
				`Instruction ${boldWithDeltaPct(`${c.instruction.percent.toFixed(1)}%`, cd?.instruction?.percent)} · ` +
				`Method ${boldWithDeltaPct(`${c.method.percent.toFixed(1)}%`, cd?.method?.percent)}`
		);
	}

	if (summary.previousRelease && summary.releaseDeltas && summary.deltas) {
		const rd = summary.releaseDeltas;
		const parts = [];
		const testsDelta = formatDeltaInt(rd.totals?.passed);
		parts.push(`Tests ${testsDelta ? `**${testsDelta.slice(1, -1)}**` : '**0**'}`);
		if (rd.coverage?.line) {
			const lineDelta = formatDeltaPercent(rd.coverage.line.percent);
			parts.push(`Line ${lineDelta ? `**${lineDelta.slice(1, -1)}**` : '**0.0%**'}`);
		}
		if (rd.coverage?.branch) {
			const branchDelta = formatDeltaPercent(rd.coverage.branch.percent);
			parts.push(`Branch ${branchDelta ? `**${branchDelta.slice(1, -1)}**` : '**0.0%**'}`);
		}
		if (rd.scanTotals) {
			const scanDelta = formatDeltaInt(rd.scanTotals.findings);
			parts.push(`Findings ${scanDelta ? `**${scanDelta.slice(1, -1)}**` : '**0**'}`);
		}
		lines.push('');
		lines.push(`**Since \`${releaseLabel}\`:** ${parts.join(' · ')}`);
	}

	if (Array.isArray(summary.scans) && summary.scans.length > 0) {
		lines.push('');
		lines.push('#### Static Analysis & Security');
		lines.push('');
		lines.push('| Scanner | Scope | Findings | Status |');
		lines.push('| :--- | :--- | ---: | :--- |');
		for (const scan of summary.scans) {
			const findingsCell = withDeltaInt(scan.findingsLabel, primaryDeltas?.scans?.[scan.id]?.findings);
			lines.push(
				`| ${scan.label} | ${scan.scope || '—'} | ${findingsCell} | ${scan.status === 'passed' ? 'Clean' : 'Failed'} |`
			);
		}
	}

	return `${lines.join('\n')}\n`;
}

const ICONS = {
	logo: `<svg width="30" height="30" viewBox="0 0 64 64" fill="none" aria-hidden="true">
		<rect width="64" height="64" rx="16" fill="#E07A2C"/>
		<rect x="1.5" y="1.5" width="61" height="61" rx="14.5" fill="none" stroke="#FBF6EE" stroke-opacity="0.22" stroke-width="3"/>
		<circle cx="32" cy="32" r="20" stroke="#FBF6EE" stroke-opacity="0.95" stroke-width="4"/>
		<circle cx="32" cy="32" r="10" fill="#1F4D3A" stroke="#8FB09C" stroke-width="1.5"/>
		<circle cx="38" cy="24" r="3.5" fill="#FBF6EE"/>
	</svg>`,
	check: `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.25" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M20 6 9 17l-5-5"/></svg>`,
	alert: `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.25" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="10"/><line x1="12" x2="12" y1="8" y2="12"/><line x1="12" x2="12.01" y1="16" y2="16"/></svg>`,
	arrowRight: `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M5 12h14"/><path d="m12 5 7 7-7 7"/></svg>`,
	sun: `<svg class="icon-sun" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="4"/><path d="M12 2v2"/><path d="M12 20v2"/><path d="m4.93 4.93 1.41 1.41"/><path d="m17.66 17.66 1.41 1.41"/><path d="M2 12h2"/><path d="M20 12h2"/><path d="m6.34 17.66-1.41 1.41"/><path d="m19.07 4.93-1.41 1.41"/></svg>`,
	moon: `<svg class="icon-moon" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/></svg>`,
	chevron: `<svg class="chevron" width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m6 9 6 6 6-6"/></svg>`,
	search: `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/></svg>`
};

function renderFontFaceCss(bundledFonts) {
	if (!Array.isArray(bundledFonts) || bundledFonts.length === 0) return '';
	return bundledFonts
		.map(
			(font) => `@font-face {
			font-family: "${font.family}";
			src: url("./fonts/${font.dest}") format("woff2");
			font-weight: ${font.weight};
			font-style: normal;
			font-display: swap;
		}`
		)
		.join('\n\t\t');
}

function renderDeltaHtml(delta, { kind = 'int', polarity = 'positive-good', baselineLabel = '', mode = '' } = {}) {
	const text = kind === 'percent' ? formatDeltaPercent(delta) : formatDeltaInt(delta);
	if (!text) return '';
	let tone = 'delta-neutral';
	if (polarity === 'positive-good') {
		tone = delta > 0 ? 'delta-pos' : 'delta-warn';
	} else if (polarity === 'positive-good-strict') {
		tone = delta > 0 ? 'delta-pos' : 'delta-neg';
	} else if (polarity === 'negative-good') {
		tone = delta < 0 ? 'delta-pos' : 'delta-neg';
	}
	const rawDelta = text.slice(1, -1);
	const titleText = baselineLabel ? `${rawDelta} vs ${baselineLabel}` : `${rawDelta} vs previous`;
	const modeAttr = mode ? ` data-delta-mode="${escapeHtml(mode)}"` : '';
	return ` <span class="delta ${tone}"${modeAttr} title="${escapeHtml(titleText)}">${escapeHtml(text)}</span>`;
}

export function renderHtml(summary, assets = {}, releaseHistory = null) {
	const repo = summary.repository || 'hononeko/miru';
	const repoUrl = `https://github.com/${repo}`;
	const commitUrl = summary.commit ? `${repoUrl}/commit/${summary.commit}` : repoUrl;
	const commitDeltas = summary.deltas;
	const releaseDeltas = summary.releaseDeltas;
	const hasCommitBaseline = Boolean(summary.previous && commitDeltas);
	const hasReleaseBaseline = Boolean(summary.previousRelease && releaseDeltas);
	const hasDualBaselines = hasCommitBaseline && hasReleaseBaseline;
	const defaultBaseline = hasCommitBaseline ? 'commit' : hasReleaseBaseline ? 'release' : '';

	const prevCommit = summary.previous?.commit;
	const prevShortCommit = summary.previous?.shortCommit || '';
	const prevCommitUrl = prevCommit ? `${repoUrl}/commit/${prevCommit}` : null;
	const commitVsHtml = hasCommitBaseline && prevShortCommit
		? prevCommitUrl
			? ` <span class="meta-vs" data-delta-mode="commit">(vs <a href="${escapeHtml(prevCommitUrl)}">${escapeHtml(prevShortCommit)}</a>)</span>`
			: ` <span class="meta-vs" data-delta-mode="commit">(vs ${escapeHtml(prevShortCommit)})</span>`
		: '';

	const prevReleaseTag = summary.previousRelease?.releaseTag || '';
	const prevReleaseShort = summary.previousRelease?.shortCommit || '';
	const prevReleaseUrl = prevReleaseTag ? `${repoUrl}/releases/tag/${encodeURIComponent(prevReleaseTag)}` : null;
	const prevReleaseTitle =
		prevReleaseTag && prevReleaseShort
			? ` title="Release ${escapeHtml(prevReleaseTag)} (${escapeHtml(prevReleaseShort)})"`
			: '';
	const releaseVsHtml = hasReleaseBaseline && prevReleaseTag
		? ` <span class="meta-vs" data-delta-mode="release">(vs <a href="${escapeHtml(prevReleaseUrl)}"${prevReleaseTitle}>${escapeHtml(prevReleaseTag)}</a>)</span>`
		: '';
	const prevBaselineHtml = `${commitVsHtml}${releaseVsHtml}`;

	const baselineToggleHtml = hasDualBaselines
		? `<div class="baseline-toggle" role="group" aria-label="Delta comparison baseline">
			<button type="button" class="baseline-btn" data-set-baseline="commit" aria-pressed="true">vs commit</button>
			<button type="button" class="baseline-btn" data-set-baseline="release" aria-pressed="false">vs ${escapeHtml(prevReleaseTag)}</button>
		</div>`
		: '';

	const deltaHtml = (commitDelta, releaseDelta, opts) => {
		const parts = [];
		if (hasCommitBaseline) {
			const h = renderDeltaHtml(commitDelta, {
				baselineLabel: prevShortCommit,
				mode: hasDualBaselines ? 'commit' : '',
				...opts
			});
			if (h) parts.push(h);
		}
		if (hasReleaseBaseline) {
			const h = renderDeltaHtml(releaseDelta, {
				baselineLabel: prevReleaseTag,
				mode: hasDualBaselines ? 'release' : '',
				...opts
			});
			if (h) parts.push(h);
		}
		return parts.join('');
	};

	const koverLink = summary.coverage?.reportPath ? `./${summary.coverage.reportPath}` : null;
	const e2eSuite = summary.suites.find((s) => s.id === 'e2e');
	const playwrightLink = e2eSuite?.reportPath ? `./${e2eSuite.reportPath}` : null;
	const allScansPassed =
		!summary.scans ||
		summary.scans.length === 0 ||
		(summary.scanTotals.failed === 0 && summary.scanTotals.findings === 0);
	const allPassed = summary.totals.failed === 0 && summary.totals.tests > 0 && allScansPassed;
	const statusBadge = allPassed
		? 'All checks passing'
		: summary.totals.tests === 0
			? 'No test results'
			: summary.totals.failed > 0
				? `${formatNumber(summary.totals.failed)} failing`
				: `${formatNumber(summary.scanTotals.findings)} scan findings`;
	const statusClass = allPassed ? 'status-ok' : 'status-fail';
	const statusIcon = allPassed ? ICONS.check : ICONS.alert;
	const formattedTime = summary.generatedAt.replace('T', ' ').replace(/\.\d+Z$/, ' UTC');
	const fontFaceCss = renderFontFaceCss(assets.fonts);

	const suiteRows = summary.suites
		.map((s) => {
			const sdC = commitDeltas?.suites?.[s.id];
			const sdR = releaseDeltas?.suites?.[s.id];
			let reportHref = s.reportPath ? `./${s.reportPath}` : null;
			let reportLabel = 'Playwright';
			if (s.id === 'backend-unit' && koverLink) {
				reportHref = koverLink;
				reportLabel = 'Kover';
			}
			const linkCell = reportHref
				? `<a class="inline-link" href="${escapeHtml(reportHref)}">${escapeHtml(reportLabel)} ${ICONS.arrowRight}</a>`
				: '<span class="muted">Summary</span>';
			const passedExtra =
				s.flaky && s.flaky > 0
					? `<div class="sub-note">${formatNumber(s.flaky)} retried</div>`
					: '';
			return `<tr>
				<td class="suite-cell" data-label="Suite">
					<div class="suite-name">${escapeHtml(s.label)}</div>
					<div class="sub">${escapeHtml(s.description)}</div>
				</td>
				<td class="num muted col-files" data-label="Files">${formatNumber(s.suitesCount)}${deltaHtml(sdC?.suitesCount, sdR?.suitesCount, { polarity: 'neutral' })}</td>
				<td class="num ok" data-label="Passed"><span class="num-line">${formatNumber(s.passed)}${deltaHtml(sdC?.passed, sdR?.passed, { polarity: 'positive-good' })}</span>${passedExtra}</td>
				<td class="num muted col-skipped" data-label="Skipped">${formatNumber(s.skipped)}${deltaHtml(sdC?.skipped, sdR?.skipped, { polarity: 'negative-good' })}</td>
				<td class="num ${s.failed > 0 ? 'fail' : 'muted'} col-failed" data-label="Failed">${formatNumber(s.failed)}${deltaHtml(sdC?.failed, sdR?.failed, { polarity: 'negative-good' })}</td>
				<td class="num muted" data-label="Duration">${escapeHtml(formatDuration(s.durationMs))}</td>
				<td class="col-report" data-label="Report">${linkCell}</td>
			</tr>`;
		})
		.join('\n');

	const coverageSection = summary.coverage
		? (() => {
				const c = summary.coverage;
				const cdC = commitDeltas?.coverage;
				const cdR = releaseDeltas?.coverage;
				const metrics = [
					{ name: 'Lines', data: c.line, deltaC: cdC?.line?.percent, deltaR: cdR?.line?.percent },
					{ name: 'Branches', data: c.branch, deltaC: cdC?.branch?.percent, deltaR: cdR?.branch?.percent },
					{ name: 'Instructions', data: c.instruction, deltaC: cdC?.instruction?.percent, deltaR: cdR?.instruction?.percent },
					{ name: 'Methods', data: c.method, deltaC: cdC?.method?.percent, deltaR: cdR?.method?.percent },
					{ name: 'Classes', data: c.class, deltaC: cdC?.class?.percent, deltaR: cdR?.class?.percent }
				];
				const metricCells = metrics
					.map(
						(m) => `<div class="cov-item">
						<div class="cov-label">${escapeHtml(m.name)}</div>
						<div class="cov-metric"><strong class="cov-pct">${m.data.percent.toFixed(1)}%</strong>${deltaHtml(m.deltaC, m.deltaR, { kind: 'percent', polarity: 'positive-good-strict' })}</div>
						<div class="bar" aria-hidden="true"><span style="width:${Math.min(100, Math.max(0, m.data.percent))}%"></span></div>
						<div class="cov-ratio">${formatNumber(m.data.covered)} / ${formatNumber(m.data.total)}</div>
					</div>`
					)
					.join('\n');

				const pkgRows = c.packages
					.map(
						(p) => `<tr data-pkg="${escapeHtml(p.name.toLowerCase())}">
						<td><code>${escapeHtml(p.name)}</code></td>
						<td class="num">${p.line.percent.toFixed(1)}%</td>
						<td class="num muted">${formatNumber(p.line.covered)} / ${formatNumber(p.line.total)}</td>
						<td class="num muted">${p.branch.percent.toFixed(1)}%</td>
						<td class="num muted">${p.method.percent.toFixed(1)}%</td>
					</tr>`
					)
					.join('\n');

				return `<section class="section" aria-labelledby="coverage-heading">
					<div class="section-head">
						<div>
							<h2 id="coverage-heading">Backend Coverage (Kover)</h2>
							<p class="section-sub">Merged unit-test coverage across all five Kotlin modules. PRs enforce &ge;80% changed-line coverage.</p>
						</div>
					</div>
					<div class="cov-strip">${metricCells}</div>
					${
						c.packages.length > 0
							? `<details class="pkg-details" id="pkg-details">
								<summary>
									<span class="summary-left">${ICONS.chevron} <span>Package breakdown</span></span>
									<span class="summary-count">${formatNumber(c.packages.length)} packages</span>
								</summary>
								<div class="pkg-body">
									<div class="pkg-toolbar">
										<label class="pkg-search" for="pkg-filter">
											${ICONS.search}
											<span class="sr-only">Filter Kotlin packages</span>
											<input id="pkg-filter" type="search" placeholder="Filter packages (e.g. auth, persistence, http)..." autocomplete="off" />
										</label>
										<span class="pkg-match" id="pkg-match" aria-live="polite">${formatNumber(c.packages.length)} packages</span>
									</div>
									<div class="table-wrap">
										<table class="ledger-table pkg-table">
											<thead>
												<tr>
													<th scope="col">Package</th>
													<th scope="col" class="num">Line %</th>
													<th scope="col" class="num">Lines</th>
													<th scope="col" class="num">Branch %</th>
													<th scope="col" class="num">Method %</th>
												</tr>
											</thead>
											<tbody id="pkg-tbody">${pkgRows}</tbody>
										</table>
										<p class="pkg-empty" id="pkg-empty" hidden>No packages match that filter.</p>
									</div>
								</div>
							</details>`
							: ''
					}
				</section>`;
			})()
		: '';

	const scansSection =
		Array.isArray(summary.scans) && summary.scans.length > 0
			? (() => {
					const scanRows = summary.scans
						.map((scan) => {
							const clean = scan.status === 'passed' && scan.findings === 0;
							const statusHtml = clean
								? `<span class="scan-status ok">${ICONS.check}<span>Clean</span></span>`
								: `<span class="scan-status fail">${ICONS.alert}<span>Failed</span></span>`;
							return `<tr>
								<td class="suite-cell" data-label="Scanner">
									<div class="suite-name">${escapeHtml(scan.label)}</div>
									<div class="sub">${escapeHtml(scan.description)}</div>
								</td>
								<td class="col-scope muted" data-label="Scope">${escapeHtml(scan.scope || '—')}</td>
								<td class="num ${clean ? 'ok' : 'fail'}" data-label="Findings">${formatNumber(scan.findings)}${deltaHtml(commitDeltas?.scans?.[scan.id]?.findings, releaseDeltas?.scans?.[scan.id]?.findings, { polarity: 'negative-good' })}</td>
								<td class="col-status" data-label="Status">${statusHtml}</td>
							</tr>`;
						})
						.join('\n');

					return `<section class="section" aria-labelledby="scans-heading">
						<div class="section-head">
							<div>
								<h2 id="scans-heading">Static Analysis &amp; Security</h2>
								<p class="section-sub">Container CVE scanning, CodeQL SAST, type-resolved Kotlin linting, workflow security audits, and schema validation.</p>
							</div>
						</div>
						<div class="table-wrap">
							<table class="ledger-table scans-table">
								<thead>
									<tr>
										<th scope="col">Scanner</th>
										<th scope="col">Scope</th>
										<th scope="col" class="num">Findings</th>
										<th scope="col" class="col-status">Status</th>
									</tr>
								</thead>
								<tbody>${scanRows}</tbody>
							</table>
						</div>
					</section>`;
				})()
			: '';

	const releaseList = Array.isArray(releaseHistory?.releases) ? releaseHistory.releases : [];
	const renderReleaseRow = (r) => {
		const tagUrl = `${repoUrl}/releases/tag/${encodeURIComponent(r.tag)}`;
		const rCommitUrl = r.commit ? `${repoUrl}/commit/${r.commit}` : null;
		const rCommitHtml = r.shortCommit
			? rCommitUrl
				? `<a href="${escapeHtml(rCommitUrl)}">${escapeHtml(r.shortCommit)}</a>`
				: escapeHtml(r.shortCommit)
			: '';
		const vsText = r.previousTag ? `vs ${escapeHtml(r.previousTag)}` : 'Baseline';
		const subParts = [rCommitHtml, vsText].filter(Boolean).join(' &middot; ');
		const dateText = formatShortDate(r.releasedAt || r.generatedAt);
		const rd = r.deltas;
		const testsPass = r.totals?.passed ?? 0;
		const testsFail = r.totals?.failed ?? 0;
		const testsDelta = renderDeltaHtml(rd?.totals?.passed, {
			baselineLabel: r.previousTag || '',
			polarity: 'positive-good'
		});
		const linePct = r.coverage?.line ? `${r.coverage.line.percent.toFixed(1)}%` : '—';
		const lineDelta = r.coverage?.line
			? renderDeltaHtml(rd?.coverage?.line?.percent, {
					kind: 'percent',
					baselineLabel: r.previousTag || '',
					polarity: 'positive-good-strict'
				})
			: '';
		const lineRatio = r.coverage?.line
			? `<div class="sub-note">${formatNumber(r.coverage.line.covered)} / ${formatNumber(r.coverage.line.total)}</div>`
			: '';
		const branchPct = r.coverage?.branch ? `${r.coverage.branch.percent.toFixed(1)}%` : '—';
		const branchDelta = r.coverage?.branch
			? renderDeltaHtml(rd?.coverage?.branch?.percent, {
					kind: 'percent',
					baselineLabel: r.previousTag || '',
					polarity: 'positive-good-strict'
				})
			: '';
		const hasScans = r.scanTotals && r.scanTotals.checks > 0;
		const scanFindings = r.scanTotals?.findings ?? 0;
		const scanClean = hasScans && scanFindings === 0 && (r.scanTotals?.failed ?? 0) === 0;
		const scanCell = hasScans
			? `${formatNumber(scanFindings)}${renderDeltaHtml(rd?.scanTotals?.findings, {
					baselineLabel: r.previousTag || '',
					polarity: 'negative-good'
				})}`
			: '—';
		return `<tr>
			<td class="suite-cell" data-label="Release">
				<div class="suite-name"><a class="release-tag" href="${escapeHtml(tagUrl)}">${escapeHtml(r.tag)}</a></div>
				<div class="sub">${subParts}</div>
			</td>
			<td class="col-date muted" data-label="Date"><time datetime="${escapeHtml(r.releasedAt || r.generatedAt || '')}">${escapeHtml(dateText)}</time></td>
			<td class="num ${testsFail > 0 ? 'fail' : 'ok'}" data-label="Tests"><span class="num-line">${formatNumber(testsPass)}${testsDelta}</span>${testsFail > 0 ? `<div class="sub-note">${formatNumber(testsFail)} failed</div>` : ''}</td>
			<td class="num" data-label="Line %"><span class="num-line">${linePct}${lineDelta}</span>${lineRatio}</td>
			<td class="num muted" data-label="Branch %"><span class="num-line">${branchPct}${branchDelta}</span></td>
			<td class="num ${hasScans ? (scanClean ? 'ok' : 'fail') : 'muted'}" data-label="Findings">${scanCell}</td>
		</tr>`;
	};

	const releasesSection =
		releaseList.length > 0
			? (() => {
					const recentReleases = releaseList.slice(0, 10);
					const olderReleases = releaseList.slice(10);
					const recentRows = recentReleases.map(renderReleaseRow).join('\n');
					const olderHtml =
						olderReleases.length > 0
							? `<details class="pkg-details">
								<summary>
									<span class="summary-left">${ICONS.chevron} <span>Earlier releases</span></span>
									<span class="summary-count">${formatNumber(olderReleases.length)} ${olderReleases.length === 1 ? 'release' : 'releases'}</span>
								</summary>
								<div class="pkg-body">
									<div class="table-wrap">
										<table class="ledger-table releases-table">
											<thead>
												<tr>
													<th scope="col">Release</th>
													<th scope="col">Date</th>
													<th scope="col" class="num">Tests</th>
													<th scope="col" class="num">Line %</th>
													<th scope="col" class="num">Branch %</th>
													<th scope="col" class="num">Findings</th>
												</tr>
											</thead>
											<tbody>${olderReleases.map(renderReleaseRow).join('\n')}</tbody>
										</table>
									</div>
								</div>
							</details>`
							: '';

					return `<section class="section" aria-labelledby="releases-heading">
						<div class="section-head">
							<div>
								<h2 id="releases-heading">Release History</h2>
								<p class="section-sub">Release-over-release test counts, backend Kover coverage, and scan findings carried forward across stable releases.</p>
							</div>
						</div>
						<div class="table-wrap">
							<table class="ledger-table releases-table">
								<thead>
									<tr>
										<th scope="col">Release</th>
										<th scope="col">Date</th>
										<th scope="col" class="num">Tests</th>
										<th scope="col" class="num">Line %</th>
										<th scope="col" class="num">Branch %</th>
										<th scope="col" class="num">Findings</th>
									</tr>
								</thead>
								<tbody>${recentRows}</tbody>
							</table>
						</div>
						${olderHtml}
					</section>`;
				})()
			: '';

	const thirdProofBox =
		Array.isArray(summary.scans) && summary.scans.length > 0
			? (() => {
					const trivy = summary.scans.find((s) => s.id === 'trivy');
					const findings = summary.scanTotals?.findings ?? 0;
					const clean = findings === 0 && (summary.scanTotals?.failed ?? 0) === 0;
					const subText = trivy
						? `0 CVEs (Trivy) · ${summary.scans.length} security & lint gates`
						: `${summary.scans.length} security & static gates`;
					return `<div class="proof-box">
						<div class="proof-label">Static &amp; CVE Scans</div>
						<div class="proof-value ${clean ? 'ok' : 'fail'}">${formatNumber(findings)}${deltaHtml(commitDeltas?.scanTotals?.findings, releaseDeltas?.scanTotals?.findings, { polarity: 'negative-good' })}</div>
						<div class="proof-sub">${escapeHtml(clean ? subText : `${formatNumber(findings)} findings across ${summary.scans.length} gates`)}</div>
					</div>`;
				})()
			: `<div class="proof-box">
				<div class="proof-label">Backend Branch Coverage</div>
				<div class="proof-value">${summary.coverage ? `${summary.coverage.branch.percent.toFixed(1)}%${deltaHtml(commitDeltas?.coverage?.branch?.percent, releaseDeltas?.coverage?.branch?.percent, { kind: 'percent', polarity: 'positive-good-strict' })}` : '—'}</div>
				<div class="proof-sub">${summary.coverage ? `${formatNumber(summary.coverage.branch.covered)} / ${formatNumber(summary.coverage.branch.total)} branches` : 'Unavailable'}</div>
			</div>`;

	return `<!doctype html>
<html lang="en"${defaultBaseline ? ` data-baseline="${defaultBaseline}"` : ''}>
<head>
	<meta charset="utf-8" />
	<meta name="viewport" content="width=device-width, initial-scale=1" />
	<title>Miru — Quality &amp; Test Report</title>
	<meta name="description" content="Latest automated unit, PostgreSQL integration, frontend, Playwright E2E, Helm chart, and Kover coverage reports from Miru main." />
	<meta name="color-scheme" content="light dark" />
	${assets.hasFavicon ? '<link rel="icon" type="image/svg+xml" href="./favicon.svg" />' : ''}
	<script>
		(function () {
			try {
				var saved = localStorage.getItem('miru-report-theme');
				if (saved === 'light' || saved === 'dark') {
					document.documentElement.setAttribute('data-theme', saved);
				}
				${
					hasDualBaselines
						? `var savedBaseline = localStorage.getItem('miru-report-baseline');
				if (savedBaseline === 'commit' || savedBaseline === 'release') {
					document.documentElement.setAttribute('data-baseline', savedBaseline);
				}`
						: ''
				}
			} catch (e) {}
		})();
	</script>
	<style>
		${fontFaceCss}

		:root {
			color-scheme: light dark;
			--font-wordmark: "Josefin Sans", ui-sans-serif, system-ui, -apple-system, sans-serif;
			--font-heading: "Montserrat", ui-sans-serif, system-ui, -apple-system, sans-serif;
			--font-body: "Inter", ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
			--font-mono: "JetBrains Mono", ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;

			/* Hononeko Core — Light */
			--bg: #f5f7f5;
			--surface: #ffffff;
			--raised: #e9eee9;
			--border: #d6dcd6;
			--border-strong: #bcc3bb;
			--field-edge: #7b8a82;
			--text: #16302a;
			--muted: #4d6359;
			--subtle: #57695f;
			--pine: #1f4d3a;
			--pine-ink: #12301f;
			--pine-soft: #e6efe9;
			--tabby: #e07a2c;
			--tabby-ink: #a84b18;
			--tabby-soft: #fdf0e3;
			--ok: #166534;
			--ok-soft: #f0fdf4;
			--fail: #d4174a;
			--fail-soft: #fff1f2;
			--focus: #1f4d3a;
			--bar-fill: #1f4d3a;

			/* Spruce Masthead */
			--mast-bg: #12301f;
			--mast-seam: #e07a2c;
			--mast-text: #ffffff;
			--mast-muted: #b7cfc0;
			--mast-link: #f4a259;
			--mast-surface: #08130d;
			--mast-ghost-bg: #192921;
			--mast-ghost-hover: #24382d;
			--mast-divider: #24382d;
			--mast-border: #718f7e;
			--mast-btn-bg: #f08a3c;
			--mast-btn-hover: #f4a259;
			--mast-btn-fg: #1a0e05;
			--mast-ok-bg: #0c2617;
			--mast-ok-fg: #4ade80;
			--mast-ok-border: #1f4d3a;
			--mast-fail-bg: #331115;
			--mast-fail-fg: #fda4af;
			--mast-fail-border: #842434;

			--radius-sm: 6px;
			--radius-md: 8px;
			--radius-card: 12px;
			--radius-pill: 9999px;
			--shadow-hairline: 0 1px 2px rgb(18 48 31 / 0.05);
		}

		@media (prefers-color-scheme: dark) {
			:root:not([data-theme="light"]) {
				--bg: #030705;
				--surface: #08130d;
				--raised: #112019;
				--border: #24382d;
				--border-strong: #31453a;
				--field-edge: #536a5d;
				--text: #e7ebe4;
				--muted: #a9bbaf;
				--subtle: #7d9186;
				--pine: #5c7a68;
				--pine-ink: #b7cfc0;
				--pine-soft: #15261c;
				--tabby: #f08a3c;
				--tabby-ink: #f4a259;
				--tabby-soft: #311602;
				--ok: #4ade80;
				--ok-soft: #0c2617;
				--fail: #f43f5e;
				--fail-soft: #331115;
				--focus: #5c7a68;
				--bar-fill: #5c7a68;

				--mast-bg: #08130d;
				--mast-seam: #f08a3c;
				--mast-surface: #112019;
				--mast-ghost-bg: #112019;
				--mast-ghost-hover: #192921;
				--shadow-hairline: 0 1px 2px rgb(0 0 0 / 0.25);
			}
		}

		:root[data-theme="dark"] {
			color-scheme: dark;
			--bg: #030705;
			--surface: #08130d;
			--raised: #112019;
			--border: #24382d;
			--border-strong: #31453a;
			--field-edge: #536a5d;
			--text: #e7ebe4;
			--muted: #a9bbaf;
			--subtle: #7d9186;
			--pine: #5c7a68;
			--pine-ink: #b7cfc0;
			--pine-soft: #15261c;
			--tabby: #f08a3c;
			--tabby-ink: #f4a259;
			--tabby-soft: #311602;
			--ok: #4ade80;
			--ok-soft: #0c2617;
			--fail: #f43f5e;
			--fail-soft: #331115;
			--focus: #5c7a68;
			--bar-fill: #5c7a68;

			--mast-bg: #08130d;
			--mast-seam: #f08a3c;
			--mast-surface: #112019;
			--mast-ghost-bg: #112019;
			--mast-ghost-hover: #192921;
			--shadow-hairline: 0 1px 2px rgb(0 0 0 / 0.25);
		}

		:root[data-theme="light"] {
			color-scheme: light;
		}

		* { box-sizing: border-box; }

		::selection {
			background: color-mix(in srgb, var(--tabby) 28%, transparent);
			color: var(--text);
		}

		html {
			scrollbar-color: var(--border-strong) var(--bg);
			scrollbar-width: thin;
		}

		body {
			margin: 0;
			font-family: var(--font-body);
			font-size: 0.875rem;
			line-height: 1.5;
			background: var(--bg);
			color: var(--text);
			-webkit-font-smoothing: antialiased;
		}

		a {
			color: var(--tabby-ink);
			text-decoration: none;
			text-underline-offset: 3px;
		}

		a:hover { text-decoration: underline; }

		:focus-visible {
			outline: 2px solid var(--focus);
			outline-offset: 2px;
		}

		.sr-only {
			position: absolute;
			width: 1px;
			height: 1px;
			padding: 0;
			margin: -1px;
			overflow: hidden;
			clip: rect(0, 0, 0, 0);
			white-space: nowrap;
			border: 0;
		}

		/* Masthead */
		.masthead {
			background: var(--mast-bg);
			color: var(--mast-text);
			border-bottom: 3px solid var(--mast-seam);
		}

		.masthead :focus-visible {
			outline-color: var(--mast-link);
		}

		.masthead-inner {
			max-width: 1120px;
			margin: 0 auto;
			padding: 20px 32px 26px;
		}

		.mast-top {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: center;
			gap: 12px 20px;
			padding-bottom: 18px;
			margin-bottom: 18px;
			border-bottom: 1px solid var(--mast-divider);
		}

		.brand {
			display: inline-flex;
			align-items: center;
			gap: 11px;
			color: var(--mast-text);
			text-decoration: none;
		}

		.brand:hover { text-decoration: none; }

		.wordmark {
			font-family: var(--font-wordmark);
			font-size: 1.5rem;
			font-weight: 700;
			line-height: 1.1;
			letter-spacing: 0.025em;
			color: var(--mast-text);
		}

		.kanji {
			font-family: var(--font-body);
			font-size: 0.875rem;
			font-weight: 500;
			color: var(--mast-muted);
		}

		.mast-nav {
			display: flex;
			flex-wrap: wrap;
			align-items: center;
			gap: 8px 16px;
		}

		.mast-nav a {
			display: inline-flex;
			align-items: center;
			min-height: 32px;
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			color: var(--mast-muted);
			padding: 4px 2px;
		}

		.mast-nav a:hover {
			color: var(--mast-text);
			text-decoration: none;
		}

		.theme-toggle {
			display: inline-flex;
			align-items: center;
			gap: 6px;
			height: 34px;
			padding: 0 11px;
			border-radius: var(--radius-md);
			border: 1px solid var(--mast-border);
			background: var(--mast-surface);
			color: var(--mast-text);
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			cursor: pointer;
			transition: background-color 140ms ease, border-color 140ms ease;
		}

		.theme-toggle:hover {
			background: var(--mast-ghost-hover);
		}

		.icon-sun { display: none; }
		.icon-moon { display: inline-block; }

		@media (prefers-color-scheme: dark) {
			:root:not([data-theme="light"]) .icon-sun { display: inline-block; }
			:root:not([data-theme="light"]) .icon-moon { display: none; }
		}

		:root[data-theme="dark"] .icon-sun { display: inline-block; }
		:root[data-theme="dark"] .icon-moon { display: none; }
		:root[data-theme="light"] .icon-sun { display: none; }
		:root[data-theme="light"] .icon-moon { display: inline-block; }

		.mast-main {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: flex-end;
			gap: 16px 24px;
		}

		.mast-title {
			flex: 1 1 420px;
			min-width: 0;
		}

		.mast-title h1 {
			margin: 0 0 10px;
			font-family: var(--font-heading);
			font-size: 1.5rem;
			font-weight: 700;
			line-height: 1.25;
			letter-spacing: -0.02em;
			color: var(--mast-text);
			text-wrap: balance;
		}

		.meta-row {
			display: flex;
			flex-wrap: wrap;
			align-items: center;
			gap: 8px 14px;
			font-family: var(--font-mono);
			font-size: 0.75rem;
			font-weight: 500;
			color: var(--mast-muted);
			font-variant-numeric: tabular-nums;
		}

		.meta-row a {
			color: var(--mast-link);
			font-weight: 600;
		}

		.status-pill {
			display: inline-flex;
			align-items: center;
			gap: 6px;
			padding: 4px 10px;
			border-radius: var(--radius-pill);
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			border: 1px solid transparent;
		}

		.status-ok {
			background: var(--mast-ok-bg);
			color: var(--mast-ok-fg);
			border-color: var(--mast-ok-border);
		}

		.status-fail {
			background: var(--mast-fail-bg);
			color: var(--mast-fail-fg);
			border-color: var(--mast-fail-border);
		}

		.mast-actions {
			display: flex;
			flex-wrap: wrap;
			flex-shrink: 0;
			gap: 10px;
		}

		.btn-primary,
		.btn-ghost,
		.btn-outline {
			display: inline-flex;
			align-items: center;
			justify-content: center;
			gap: 7px;
			height: 38px;
			padding: 0 15px;
			border-radius: var(--radius-md);
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 700;
			text-decoration: none;
			white-space: nowrap;
			transition: background-color 140ms ease, border-color 140ms ease;
		}

		.btn-primary {
			background: var(--mast-btn-bg);
			color: var(--mast-btn-fg);
			border: 1px solid transparent;
		}

		.btn-primary:hover {
			background: var(--mast-btn-hover);
			text-decoration: none;
		}

		.btn-ghost {
			background: var(--mast-ghost-bg);
			color: var(--mast-text);
			border: 1px solid var(--mast-border);
		}

		.btn-ghost:hover {
			background: var(--mast-ghost-hover);
			text-decoration: none;
		}

		.btn-outline {
			background: var(--surface);
			color: var(--text);
			border: 1px solid var(--border-strong);
			height: 36px;
			font-weight: 600;
		}

		.btn-outline:hover {
			background: var(--raised);
			text-decoration: none;
		}

		/* Main sheet */
		.sheet {
			max-width: 1120px;
			margin: 0 auto;
			padding: 28px 32px 56px;
		}

		.proof-bar {
			display: grid;
			grid-template-columns: repeat(4, minmax(0, 1fr));
			gap: 14px;
			margin-bottom: 32px;
		}

		.proof-box {
			background: var(--surface);
			border: 1px solid var(--border);
			border-radius: var(--radius-card);
			padding: 16px 18px;
			box-shadow: var(--shadow-hairline);
		}

		.proof-label {
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			color: var(--muted);
		}

		.proof-value {
			display: flex;
			flex-wrap: wrap;
			align-items: baseline;
			gap: 0 6px;
			font-family: var(--font-mono);
			font-size: 1.5rem;
			font-weight: 700;
			line-height: 1.33;
			letter-spacing: -0.025em;
			font-variant-numeric: tabular-nums;
			margin-top: 6px;
			color: var(--text);
		}

		.proof-value.ok { color: var(--ok); }
		.proof-value.fail { color: var(--fail); }

		.proof-value .delta {
			font-size: 0.8125rem;
			font-weight: 600;
			letter-spacing: 0;
		}

		.proof-sub {
			font-size: 0.75rem;
			color: var(--subtle);
			margin-top: 4px;
		}

		.section {
			margin-bottom: 32px;
		}

		.section-head {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: flex-end;
			gap: 12px 20px;
			margin-bottom: 12px;
		}

		.section-head h2 {
			margin: 0;
			font-family: var(--font-heading);
			font-size: 1rem;
			font-weight: 700;
			line-height: 1.4;
			color: var(--text);
		}

		.section-sub {
			margin: 3px 0 0;
			font-size: 0.875rem;
			color: var(--muted);
			max-width: 68ch;
		}

		/* Ledger tables */
		.table-wrap {
			overflow-x: auto;
			-webkit-overflow-scrolling: touch;
			background: var(--surface);
			border: 1px solid var(--border);
			border-radius: var(--radius-card);
			box-shadow: var(--shadow-hairline);
		}

		.pkg-body .table-wrap {
			border: 0;
			border-radius: 0;
			box-shadow: none;
		}

		.ledger-table {
			width: 100%;
			border-collapse: collapse;
			font-size: 0.875rem;
		}

		.ledger-table th,
		.ledger-table td {
			padding: 12px 16px;
			border-bottom: 1px solid var(--border);
			text-align: left;
			vertical-align: middle;
		}

		.ledger-table thead th {
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			color: var(--muted);
			background: var(--raised);
			white-space: nowrap;
		}

		.ledger-table tbody tr:last-child td {
			border-bottom: none;
		}

		.ledger-table tbody tr:hover td {
			background: color-mix(in srgb, var(--raised) 48%, transparent);
		}

		.ledger-table tfoot td {
			border-top: 1px solid var(--border-strong);
			border-bottom: none;
			background: color-mix(in srgb, var(--raised) 40%, transparent);
			font-weight: 600;
		}

		.ledger-table tfoot td:first-child {
			font-family: var(--font-heading);
		}

		.ledger-table th.num,
		.ledger-table td.num,
		.ledger-table th.col-report,
		.ledger-table td.col-report,
		.ledger-table th.col-status,
		.ledger-table td.col-status {
			text-align: right;
		}

		.ledger-table td.col-report,
		.ledger-table td.col-status {
			font-family: var(--font-body);
			font-size: 0.75rem;
			white-space: nowrap;
		}

		.ledger-table td.col-scope {
			font-size: 0.75rem;
		}

		.scan-status {
			display: inline-flex;
			align-items: center;
			justify-content: flex-end;
			gap: 5px;
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
		}

		.suite-name {
			font-family: var(--font-heading);
			font-size: 0.875rem;
			font-weight: 600;
			color: var(--text);
		}

		.sub {
			font-size: 0.75rem;
			color: var(--muted);
			margin-top: 2px;
		}

		.sub-note {
			font-family: var(--font-body);
			font-size: 0.75rem;
			font-weight: 400;
			color: var(--muted);
			margin-top: 2px;
		}

		.num-line {
			display: inline-flex;
			flex-wrap: wrap;
			align-items: baseline;
			justify-content: flex-end;
			gap: 0 5px;
		}

		.num {
			text-align: right;
			font-family: var(--font-mono);
			font-size: 0.75rem;
			font-weight: 500;
			font-variant-numeric: tabular-nums;
			white-space: nowrap;
		}

		.ok { color: var(--ok); font-weight: 600; }
		.fail { color: var(--fail); font-weight: 600; }
		.muted { color: var(--muted); }

		.delta {
			font-family: var(--font-mono);
			font-size: 0.75rem;
			font-weight: 500;
			font-variant-numeric: tabular-nums;
			white-space: nowrap;
		}

		.delta-pos { color: var(--ok); }
		.delta-neg { color: var(--fail); }
		.delta-warn { color: var(--tabby-ink); }
		.delta-neutral { color: var(--muted); }

		.meta-vs {
			color: var(--mast-muted);
		}

		:root[data-baseline="commit"] [data-delta-mode="release"],
		:root[data-baseline="release"] [data-delta-mode="commit"] {
			display: none;
		}

		.baseline-toggle {
			display: inline-flex;
			align-items: center;
			padding: 2px;
			border-radius: var(--radius-md);
			border: 1px solid var(--mast-border);
			background: var(--mast-surface);
			gap: 2px;
		}

		.baseline-btn {
			display: inline-flex;
			align-items: center;
			height: 24px;
			padding: 0 9px;
			border: 0;
			border-radius: 5px;
			background: transparent;
			color: var(--mast-muted);
			font-family: var(--font-mono);
			font-size: 0.75rem;
			font-weight: 600;
			cursor: pointer;
			transition: background-color 140ms ease, color 140ms ease;
		}

		.baseline-btn:hover {
			color: var(--mast-text);
			background: var(--mast-ghost-hover);
		}

		.baseline-btn[aria-pressed="true"] {
			background: var(--mast-btn-bg);
			color: var(--mast-btn-fg);
		}

		.release-tag {
			font-family: var(--font-mono);
			font-weight: 700;
			color: var(--tabby-ink);
		}

		.col-date {
			font-family: var(--font-mono);
			font-size: 0.75rem;
			font-variant-numeric: tabular-nums;
			white-space: nowrap;
		}

		.inline-link {
			display: inline-flex;
			align-items: center;
			gap: 4px;
			min-height: 24px;
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			color: var(--tabby-ink);
			white-space: nowrap;
		}

		/* Coverage strip */
		.cov-strip {
			display: grid;
			grid-template-columns: repeat(5, minmax(0, 1fr));
			background: var(--surface);
			border: 1px solid var(--border);
			border-radius: var(--radius-card);
			box-shadow: var(--shadow-hairline);
			overflow: hidden;
		}

		.cov-item {
			padding: 15px 16px;
			border-right: 1px solid var(--border);
		}

		.cov-item:last-child { border-right: none; }

		.cov-label {
			font-family: var(--font-heading);
			font-size: 0.75rem;
			font-weight: 600;
			color: var(--muted);
		}

		.cov-metric {
			display: flex;
			flex-wrap: wrap;
			align-items: baseline;
			gap: 0 5px;
			margin-top: 5px;
		}

		.cov-pct {
			font-family: var(--font-mono);
			font-size: 1.0625rem;
			font-weight: 700;
			line-height: 1.3;
			font-variant-numeric: tabular-nums;
			color: var(--text);
		}

		.bar {
			height: 6px;
			background: var(--raised);
			border-radius: var(--radius-pill);
			overflow: hidden;
			margin: 9px 0 7px;
		}

		.bar span {
			display: block;
			height: 100%;
			background: var(--bar-fill);
			border-radius: var(--radius-pill);
		}

		.cov-ratio {
			font-family: var(--font-mono);
			font-size: 0.75rem;
			color: var(--subtle);
			font-variant-numeric: tabular-nums;
		}

		/* Package disclosure */
		.pkg-details {
			margin-top: 14px;
			background: var(--surface);
			border: 1px solid var(--border);
			border-radius: var(--radius-card);
			box-shadow: var(--shadow-hairline);
			overflow: hidden;
		}

		.pkg-details summary {
			list-style: none;
			display: flex;
			justify-content: space-between;
			align-items: center;
			gap: 12px;
			padding: 13px 16px;
			cursor: pointer;
			font-family: var(--font-heading);
			font-size: 0.875rem;
			font-weight: 600;
			color: var(--text);
			user-select: none;
		}

		.pkg-details summary::-webkit-details-marker { display: none; }

		.pkg-details summary:hover {
			background: color-mix(in srgb, var(--raised) 50%, transparent);
		}

		.pkg-details summary:focus-visible {
			outline-offset: -2px;
			border-radius: var(--radius-card);
		}

		.summary-left {
			display: inline-flex;
			align-items: center;
			gap: 8px;
		}

		.summary-count {
			font-family: var(--font-mono);
			font-size: 0.75rem;
			font-weight: 500;
			color: var(--muted);
		}

		.chevron {
			color: var(--muted);
			transition: transform 160ms ease;
		}

		.pkg-details[open] .chevron {
			transform: rotate(180deg);
		}

		.pkg-body {
			border-top: 1px solid var(--border);
		}

		.pkg-toolbar {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: center;
			gap: 10px 16px;
			padding: 12px 16px;
			background: color-mix(in srgb, var(--raised) 55%, transparent);
			border-bottom: 1px solid var(--border);
		}

		.pkg-search {
			display: inline-flex;
			align-items: center;
			gap: 8px;
			flex: 1 1 260px;
			max-width: 380px;
			padding: 0 11px;
			height: 36px;
			background: var(--surface);
			border: 1px solid var(--field-edge);
			border-radius: var(--radius-md);
			color: var(--muted);
		}

		.pkg-search:focus-within {
			border-color: var(--focus);
			box-shadow: 0 0 0 2px color-mix(in srgb, var(--focus) 20%, transparent);
		}

		.pkg-search input {
			width: 100%;
			border: 0;
			outline: 0;
			background: transparent;
			color: var(--text);
			font-family: var(--font-body);
			font-size: 0.875rem;
			caret-color: var(--tabby);
		}

		.pkg-search input::placeholder {
			color: var(--subtle);
		}

		.pkg-match {
			font-family: var(--font-mono);
			font-size: 0.75rem;
			color: var(--muted);
			font-variant-numeric: tabular-nums;
		}

		.pkg-table code {
			font-family: var(--font-mono);
			font-size: 0.75rem;
			color: var(--text);
		}

		.pkg-empty {
			margin: 0;
			padding: 20px 16px;
			text-align: center;
			font-size: 0.875rem;
			color: var(--muted);
		}

		/* Footer */
		footer {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: center;
			gap: 10px 20px;
			padding-top: 20px;
			border-top: 1px solid var(--border);
			font-size: 0.75rem;
			color: var(--muted);
		}

		footer code {
			font-family: var(--font-mono);
			font-size: 0.75rem;
		}

		.footer-links {
			display: flex;
			flex-wrap: wrap;
			gap: 6px 14px;
			font-family: var(--font-mono);
			font-size: 0.75rem;
		}

		.footer-links a {
			display: inline-flex;
			align-items: center;
			min-height: 24px;
		}

		/* Responsive */
		@media (max-width: 900px) {
			.proof-bar {
				grid-template-columns: repeat(2, minmax(0, 1fr));
			}

			.cov-strip {
				grid-template-columns: repeat(2, minmax(0, 1fr));
			}

			.cov-item {
				border-bottom: 1px solid var(--border);
			}

			.cov-item:nth-child(2n) {
				border-right: none;
			}

			.cov-item:last-child {
				grid-column: 1 / -1;
				border-right: none;
				border-bottom: none;
			}
		}

		@media (max-width: 640px) {
			.masthead-inner {
				padding: 16px 16px 20px;
			}

			.sheet {
				padding: 20px 16px 40px;
			}

			.mast-actions {
				width: 100%;
			}

			.mast-actions a {
				flex: 1 1 auto;
			}

			.proof-bar {
				grid-template-columns: repeat(2, minmax(0, 1fr));
				gap: 10px;
				margin-bottom: 24px;
			}

			.proof-box {
				padding: 13px 14px;
			}

			.proof-value {
				font-size: 1.5rem;
			}

			.suites-table thead,
			.scans-table thead,
			.releases-table thead {
				display: none;
			}

			.suites-table,
			.suites-table tbody,
			.suites-table tfoot,
			.suites-table tr,
			.scans-table,
			.scans-table tbody,
			.scans-table tr,
			.releases-table,
			.releases-table tbody,
			.releases-table tr {
				display: block;
				width: 100%;
			}

			.suites-table tbody tr,
			.suites-table tfoot tr {
				display: grid;
				grid-template-columns: repeat(3, minmax(0, 1fr));
				gap: 8px 12px;
				padding: 14px 16px;
				border-bottom: 1px solid var(--border);
			}

			.scans-table tbody tr,
			.releases-table tbody tr {
				display: grid;
				grid-template-columns: repeat(2, minmax(0, 1fr));
				gap: 8px 12px;
				padding: 14px 16px;
				border-bottom: 1px solid var(--border);
			}

			.suites-table tbody tr:last-child,
			.scans-table tbody tr:last-child,
			.releases-table tbody tr:last-child {
				border-bottom: none;
			}

			.suites-table tfoot tr {
				border-top: 1px solid var(--border-strong);
				border-bottom: none;
				background: color-mix(in srgb, var(--raised) 40%, transparent);
			}

			.ledger-table.suites-table td,
			.ledger-table.suites-table td.num,
			.ledger-table.suites-table td.col-report,
			.ledger-table.suites-table tfoot td,
			.ledger-table.scans-table td,
			.ledger-table.scans-table td.num,
			.ledger-table.scans-table td.col-status,
			.ledger-table.releases-table td,
			.ledger-table.releases-table td.num {
				display: block;
				padding: 0;
				border: 0;
				background: transparent;
				text-align: left;
				white-space: normal;
			}

			.suites-table .num-line,
			.releases-table .num-line {
				justify-content: flex-start;
			}

			.ledger-table.suites-table tfoot td.col-report {
				display: none;
			}

			.suites-table tbody tr:hover td,
			.scans-table tbody tr:hover td,
			.releases-table tbody tr:hover td {
				background: transparent;
			}

			.suites-table .suite-cell,
			.suites-table tfoot td:first-child,
			.scans-table .suite-cell,
			.scans-table .col-scope,
			.releases-table .suite-cell {
				grid-column: 1 / -1;
				margin-bottom: 2px;
			}

			.suites-table td.num::before,
			.scans-table td.num::before,
			.scans-table td.col-status::before,
			.scans-table td.col-scope::before,
			.releases-table td.num::before,
			.releases-table td.col-date::before {
				content: attr(data-label);
				display: block;
				font-family: var(--font-heading);
				font-size: 0.75rem;
				font-weight: 600;
				color: var(--muted);
				margin-bottom: 2px;
			}

			.scans-table .scan-status {
				justify-content: flex-start;
			}

			.suites-table td.col-report::before {
				display: none;
			}

			.suites-table td.col-report {
				grid-column: 1 / -1;
				padding-top: 4px;
			}

			.ledger-table.pkg-table th,
			.ledger-table.pkg-table td {
				padding: 10px 12px;
			}
		}

		@media (prefers-reduced-motion: reduce) {
			*, *::before, *::after {
				transition-duration: 0.01ms !important;
			}
		}
	</style>
</head>
<body>
	<header class="masthead">
		<div class="masthead-inner">
			<div class="mast-top">
				<a class="brand" href="${escapeHtml(repoUrl)}">
					${ICONS.logo}
					<span class="wordmark">Miru</span>
					<span class="kanji">&#x898B;&#x308B;</span>
				</a>
				<nav class="mast-nav" aria-label="Project links">
					<a href="${escapeHtml(repoUrl)}">GitHub</a>
					<a href="https://hononeko.app/miru/">Website</a>
					<a href="./summary.json">summary.json</a>
					<button type="button" class="theme-toggle" id="theme-toggle" aria-label="Toggle color theme">
						${ICONS.sun}${ICONS.moon}
						<span id="theme-label">Theme</span>
					</button>
				</nav>
			</div>
			<div class="mast-main">
				<div class="mast-title">
					<h1>Main Branch Quality &amp; Test Report</h1>
					<div class="meta-row">
						<span class="status-pill ${statusClass}">${statusIcon}<span>${escapeHtml(statusBadge)}</span></span>
						${summary.shortCommit ? `<span>commit <a href="${escapeHtml(commitUrl)}">${escapeHtml(summary.shortCommit)}</a>${prevBaselineHtml}</span>` : ''}
						${baselineToggleHtml}
						${summary.runUrl ? `<span>workflow <a href="${escapeHtml(summary.runUrl)}">Main Validation</a></span>` : ''}
						<time datetime="${escapeHtml(summary.generatedAt)}">${escapeHtml(formattedTime)}</time>
					</div>
				</div>
				<div class="mast-actions">
					${koverLink ? `<a class="btn-primary" href="${escapeHtml(koverLink)}">Browse Kover HTML ${ICONS.arrowRight}</a>` : ''}
					${playwrightLink ? `<a class="btn-ghost" href="${escapeHtml(playwrightLink)}">Playwright E2E Report ${ICONS.arrowRight}</a>` : ''}
				</div>
			</div>
		</div>
	</header>

	<main class="sheet">
		<section class="proof-bar" aria-label="Verification summary">
			<div class="proof-box">
				<div class="proof-label">Automated Tests</div>
				<div class="proof-value ${allPassed ? 'ok' : 'fail'}">${formatNumber(summary.totals.passed)}${deltaHtml(commitDeltas?.totals?.passed, releaseDeltas?.totals?.passed, { polarity: 'positive-good' })}</div>
				<div class="proof-sub">${formatNumber(summary.totals.failed)} failed across ${summary.suites.length} suites</div>
			</div>
			<div class="proof-box">
				<div class="proof-label">Backend Line Coverage</div>
				<div class="proof-value">${summary.coverage ? `${summary.coverage.line.percent.toFixed(1)}%${deltaHtml(commitDeltas?.coverage?.line?.percent, releaseDeltas?.coverage?.line?.percent, { kind: 'percent', polarity: 'positive-good-strict' })}` : '—'}</div>
				<div class="proof-sub">${summary.coverage ? `${formatNumber(summary.coverage.line.covered)} / ${formatNumber(summary.coverage.line.total)} lines (Kover)` : 'Unavailable'}</div>
			</div>
			${thirdProofBox}
			<div class="proof-box">
				<div class="proof-label">E2E &amp; Accessibility</div>
				<div class="proof-value">${e2eSuite ? `${formatNumber(e2eSuite.passed)}${deltaHtml(commitDeltas?.suites?.e2e?.passed, releaseDeltas?.suites?.e2e?.passed, { polarity: 'positive-good' })}` : '—'}</div>
				<div class="proof-sub">${e2eSuite ? `${formatNumber(e2eSuite.suitesCount)} Playwright + Axe specs` : 'Unavailable'}</div>
			</div>
		</section>

		<section class="section" aria-labelledby="suites-heading">
			<div class="section-head">
				<div>
					<h2 id="suites-heading">Test Suites</h2>
					<p class="section-sub">Collected from the latest full <code>main</code> CI run across Kotlin unit, PostgreSQL Testcontainers, SvelteKit PWA, Chromium E2E, and Helm templates.</p>
				</div>
			</div>
			<div class="table-wrap">
				<table class="ledger-table suites-table">
					<thead>
						<tr>
							<th scope="col">Suite</th>
							<th scope="col" class="num">Files</th>
							<th scope="col" class="num">Passed</th>
							<th scope="col" class="num">Skipped</th>
							<th scope="col" class="num">Failed</th>
							<th scope="col" class="num">Duration</th>
							<th scope="col" class="col-report">Report</th>
						</tr>
					</thead>
					<tbody>${suiteRows}</tbody>
					<tfoot>
						<tr>
							<td>Total</td>
							<td class="num" data-label="Files">${formatNumber(summary.totals.suites)}${deltaHtml(commitDeltas?.totals?.suites, releaseDeltas?.totals?.suites, { polarity: 'neutral' })}</td>
							<td class="num ${allPassed ? 'ok' : ''}" data-label="Passed">${formatNumber(summary.totals.passed)}${deltaHtml(commitDeltas?.totals?.passed, releaseDeltas?.totals?.passed, { polarity: 'positive-good' })}</td>
							<td class="num muted" data-label="Skipped">${formatNumber(summary.totals.skipped)}${deltaHtml(commitDeltas?.totals?.skipped, releaseDeltas?.totals?.skipped, { polarity: 'negative-good' })}</td>
							<td class="num ${summary.totals.failed > 0 ? 'fail' : 'muted'}" data-label="Failed">${formatNumber(summary.totals.failed)}${deltaHtml(commitDeltas?.totals?.failed, releaseDeltas?.totals?.failed, { polarity: 'negative-good' })}</td>
							<td class="num muted" data-label="Duration">—</td>
							<td class="col-report"></td>
						</tr>
					</tfoot>
				</table>
			</div>
		</section>

		${coverageSection}

		${scansSection}

		${releasesSection}

		<footer>
			<span>Published automatically from GitHub Actions on <code>main</code> &middot; Hononeko</span>
			<div class="footer-links">
				<a href="./summary.json">summary.json</a>
				<a href="./releases.json">releases.json</a>
				<a href="./badges/tests.json">badges/tests.json</a>
				<a href="./badges/coverage.json">badges/coverage.json</a>
				${Array.isArray(summary.scans) && summary.scans.length > 0 ? '<a href="./badges/security.json">badges/security.json</a>' : ''}
			</div>
		</footer>
	</main>

	<script>
		(function () {
			var root = document.documentElement;
			var btn = document.getElementById('theme-toggle');
			var label = document.getElementById('theme-label');
			var mq = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)');

			function activeTheme() {
				var explicit = root.getAttribute('data-theme');
				if (explicit === 'dark' || explicit === 'light') return explicit;
				return mq && mq.matches ? 'dark' : 'light';
			}

			function syncThemeUi() {
				var current = activeTheme();
				if (label) label.textContent = current === 'dark' ? 'Light' : 'Dark';
				if (btn) btn.setAttribute('aria-label', current === 'dark' ? 'Switch to light theme' : 'Switch to dark theme');
			}

			if (btn) {
				btn.addEventListener('click', function () {
					var next = activeTheme() === 'dark' ? 'light' : 'dark';
					root.setAttribute('data-theme', next);
					try { localStorage.setItem('miru-report-theme', next); } catch (e) {}
					syncThemeUi();
				});
			}

			if (mq && mq.addEventListener) {
				mq.addEventListener('change', syncThemeUi);
			}
			syncThemeUi();

			var baselineBtns = document.querySelectorAll('[data-set-baseline]');
			function syncBaselineUi() {
				var active = root.getAttribute('data-baseline') || 'commit';
				for (var i = 0; i < baselineBtns.length; i += 1) {
					var mode = baselineBtns[i].getAttribute('data-set-baseline');
					baselineBtns[i].setAttribute('aria-pressed', mode === active ? 'true' : 'false');
				}
			}
			if (baselineBtns.length > 0) {
				for (var i = 0; i < baselineBtns.length; i += 1) {
					baselineBtns[i].addEventListener('click', function (e) {
						var next = e.currentTarget.getAttribute('data-set-baseline');
						if (next !== 'commit' && next !== 'release') return;
						root.setAttribute('data-baseline', next);
						try { localStorage.setItem('miru-report-baseline', next); } catch (err) {}
						syncBaselineUi();
					});
				}
				syncBaselineUi();
			}

			var filterInput = document.getElementById('pkg-filter');
			var tbody = document.getElementById('pkg-tbody');
			var matchEl = document.getElementById('pkg-match');
			var emptyEl = document.getElementById('pkg-empty');
			if (filterInput && tbody) {
				var rows = Array.prototype.slice.call(tbody.querySelectorAll('tr'));
				var total = rows.length;
				filterInput.addEventListener('input', function () {
					var q = filterInput.value.trim().toLowerCase();
					var shown = 0;
					for (var i = 0; i < rows.length; i += 1) {
						var name = rows[i].getAttribute('data-pkg') || '';
						var visible = !q || name.indexOf(q) !== -1;
						rows[i].hidden = !visible;
						if (visible) shown += 1;
					}
					if (matchEl) {
						matchEl.textContent = q ? shown + ' / ' + total + ' packages' : total + ' packages';
					}
					if (emptyEl) {
						emptyEl.hidden = shown > 0;
					}
				});
			}
		})();
	</script>
</body>
</html>
`;
}

function copyDirIfExists(src, dest) {
	if (!src || !fs.existsSync(src)) return false;
	fs.rmSync(dest, { recursive: true, force: true });
	fs.cpSync(src, dest, { recursive: true });
	return true;
}

function bundleStaticAssets(webDir, outDir) {
	const bundled = { fonts: [], hasFavicon: false };
	if (!webDir || !fs.existsSync(webDir)) return bundled;

	const fontsOut = path.join(outDir, 'fonts');
	for (const font of FONT_ASSETS) {
		const srcPath = path.join(webDir, font.src);
		if (fs.existsSync(srcPath)) {
			fs.mkdirSync(fontsOut, { recursive: true });
			fs.copyFileSync(srcPath, path.join(fontsOut, font.dest));
			bundled.fonts.push(font);
		}
	}

	const faviconSrc = path.join(webDir, 'static', 'favicon.svg');
	if (fs.existsSync(faviconSrc)) {
		fs.copyFileSync(faviconSrc, path.join(outDir, 'favicon.svg'));
		bundled.hasFavicon = true;
	}

	return bundled;
}

export function buildReport(options) {
	const outDir = options.outDir;
	fs.mkdirSync(path.join(outDir, 'badges'), { recursive: true });

	const koverCopied = copyDirIfExists(options.koverHtmlDir, path.join(outDir, 'kover'));
	const playwrightCopied = copyDirIfExists(options.e2eHtmlDir, path.join(outDir, 'playwright'));
	const assets = bundleStaticAssets(options.webDir, outDir);

	const suites = [];

	if (options.backendUnitDir && fs.existsSync(options.backendUnitDir)) {
		suites.push({
			id: 'backend-unit',
			label: 'Backend Unit (Kotest)',
			description: 'Kotlin/Ktor domain, API, SQLite persistence, and adapter unit suites',
			...parseJUnitDir(options.backendUnitDir)
		});
	}

	if (options.backendIntegrationDir && fs.existsSync(options.backendIntegrationDir)) {
		suites.push({
			id: 'backend-integration',
			label: 'Backend Integration (PostgreSQL)',
			description: 'PostgreSQL Testcontainers, Flyway migrations, and leader-election suites',
			...parseJUnitDir(options.backendIntegrationDir)
		});
	}

	if (options.frontendJson && fs.existsSync(options.frontendJson)) {
		suites.push({
			id: 'frontend-unit',
			label: 'Frontend Unit (Vitest)',
			description: 'SvelteKit 3 + Svelte 5 stores, components, and API client unit tests',
			...parseVitestJson(fs.readFileSync(options.frontendJson, 'utf8'))
		});
	}

	if (options.e2eJson && fs.existsSync(options.e2eJson)) {
		suites.push({
			id: 'e2e',
			label: 'E2E & Accessibility (Playwright)',
			description: 'Full-stack Chromium workflows and axe-core accessibility audits (3 shards)',
			...(playwrightCopied ? { reportPath: 'playwright/index.html' } : {}),
			...parsePlaywrightJson(fs.readFileSync(options.e2eJson, 'utf8'))
		});
	}

	if (options.helmXml && fs.existsSync(options.helmXml)) {
		suites.push({
			id: 'helm-unit',
			label: 'Helm Chart Unit (helm-unittest)',
			description: 'Kubernetes workload, RBAC, NetworkPolicy, and CRD rendering assertions',
			...parseJUnitXml(fs.readFileSync(options.helmXml, 'utf8'))
		});
	}

	let coverage = null;
	if (options.koverXml && fs.existsSync(options.koverXml)) {
		coverage = {
			...(koverCopied ? { reportPath: 'kover/index.html' } : {}),
			...parseKoverXml(fs.readFileSync(options.koverXml, 'utf8'))
		};
	}

	const scans = [];
	if (options.trivyDir && fs.existsSync(options.trivyDir)) {
		const trivy = parseTrivyDir(options.trivyDir);
		if (trivy) scans.push(trivy);
	}
	if (options.codeqlJson && fs.existsSync(options.codeqlJson)) {
		scans.push(parseCodeqlJson(fs.readFileSync(options.codeqlJson, 'utf8')));
	}
	if (options.detektDir && fs.existsSync(options.detektDir)) {
		const detekt = parseDetektDir(options.detektDir);
		if (detekt) scans.push(detekt);
	}
	if (options.lintChecksJson && fs.existsSync(options.lintChecksJson)) {
		scans.push(...parseCheckItemsJson(fs.readFileSync(options.lintChecksJson, 'utf8')));
	}
	if (options.frontendChecksJson && fs.existsSync(options.frontendChecksJson)) {
		scans.push(...parseCheckItemsJson(fs.readFileSync(options.frontendChecksJson, 'utf8')));
	}

	const scanTotals = scans.reduce(
		(acc, s) => {
			acc.checks += 1;
			acc.findings += s.findings;
			if (s.status === 'passed' && s.findings === 0) acc.passed += 1;
			else acc.failed += 1;
			return acc;
		},
		{ checks: 0, passed: 0, failed: 0, findings: 0 }
	);

	const totals = suites.reduce(
		(acc, s) => {
			acc.tests += s.tests;
			acc.passed += s.passed;
			acc.failed += s.failed;
			acc.skipped += s.skipped;
			acc.suites += s.suitesCount;
			return acc;
		},
		{ tests: 0, passed: 0, failed: 0, skipped: 0, suites: 0 }
	);

	const commit = options.commit ?? process.env.GITHUB_SHA ?? '';
	const repository = options.repo ?? process.env.GITHUB_REPOSITORY ?? 'hononeko/miru';
	const serverUrl = process.env.GITHUB_SERVER_URL ?? 'https://github.com';
	const runId = options.runId ?? process.env.GITHUB_RUN_ID ?? '';
	const runUrl = options.runUrl ?? (runId ? `${serverUrl}/${repository}/actions/runs/${runId}` : '');

	const generatedAt = options.generatedAt ?? new Date().toISOString();

	let rawPrevious = null;
	if (options.previousSummary && fs.existsSync(options.previousSummary)) {
		try {
			rawPrevious = JSON.parse(fs.readFileSync(options.previousSummary, 'utf8'));
		} catch {
			rawPrevious = null;
		}
	}
	const previous = resolveBaseline(rawPrevious, commit);

	let existingReleaseHistory = null;
	if (options.releasesJson && fs.existsSync(options.releasesJson)) {
		try {
			existingReleaseHistory = JSON.parse(fs.readFileSync(options.releasesJson, 'utf8'));
		} catch {
			existingReleaseHistory = null;
		}
	}

	const releaseAdditions = [];
	if (options.addReleaseDir && fs.existsSync(options.addReleaseDir)) {
		const files = walkFiles(options.addReleaseDir, (_full, name) => name.endsWith('.json'));
		for (const file of files) {
			try {
				const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
				if (parsed && typeof parsed === 'object') {
					releaseAdditions.push(parsed);
				}
			} catch {
				// Ignore malformed release snapshot files
			}
		}
	}

	const summary = {
		schemaVersion: 1,
		generatedAt,
		repository,
		commit,
		shortCommit: commit ? commit.slice(0, 7) : '',
		runUrl,
		totals,
		suites,
		coverage,
		scans,
		scanTotals,
		previous,
		deltas: null,
		previousRelease: null,
		releaseDeltas: null
	};

	const currentReleaseTag =
		typeof options.currentReleaseTag === 'string' ? options.currentReleaseTag.trim() : '';
	if (currentReleaseTag) {
		releaseAdditions.push({
			tag: currentReleaseTag,
			releasedAt: options.currentReleaseDate || generatedAt,
			summary
		});
	}

	// Backfill historical pre-ledger release seeds (e.g. 2.11.0) without overwriting
	// existing ledger entries or freshly archived snapshots.
	if (options.seedReleaseDir && fs.existsSync(options.seedReleaseDir)) {
		const knownTags = new Set([
			...(Array.isArray(existingReleaseHistory?.releases)
				? existingReleaseHistory.releases.map((r) => r?.tag)
				: []),
			...releaseAdditions.map((r) => r?.tag ?? r?.summary?.tag)
		]);
		const seedFiles = walkFiles(options.seedReleaseDir, (_full, name) => name.endsWith('.json'));
		for (const file of seedFiles) {
			try {
				const parsed = JSON.parse(fs.readFileSync(file, 'utf8'));
				const seedTag =
					(typeof parsed?.tag === 'string' && parsed.tag.trim()) ||
					(typeof parsed?.summary?.tag === 'string' && parsed.summary.tag.trim()) ||
					'';
				if (seedTag && !knownTags.has(seedTag)) {
					releaseAdditions.push(parsed);
					knownTags.add(seedTag);
				}
			} catch {
				// Ignore malformed seed release files
			}
		}
	}

	// Migrate legacy release baseline stored in previous.releaseTag (pre-releases.json schema)
	// when neither the existing ledger nor newly fetched snapshots already contain that release.
	const legacyPrev = rawPrevious?.previous;
	const legacyTag = typeof legacyPrev?.releaseTag === 'string' ? legacyPrev.releaseTag.trim() : '';
	if (legacyTag) {
		const knownTags = new Set([
			...(Array.isArray(existingReleaseHistory?.releases)
				? existingReleaseHistory.releases.map((r) => r?.tag)
				: []),
			...releaseAdditions.map((r) => r?.tag ?? r?.summary?.tag)
		]);
		if (!knownTags.has(legacyTag)) {
			releaseAdditions.push({
				tag: legacyTag,
				releasedAt: legacyPrev.releasedAt || legacyPrev.generatedAt || '',
				summary: legacyPrev
			});
		}
	}

	const releaseHistory = mergeReleaseHistory(existingReleaseHistory, releaseAdditions, {
		repository,
		updatedAt: generatedAt
	});

	const previousRelease = resolveReleaseBaseline(
		releaseHistory,
		options.baselineTag ?? '',
		commit,
		rawPrevious
	);
	summary.deltas = computeDeltas(summary, previous);
	summary.previousRelease = previousRelease;
	summary.releaseDeltas = computeDeltas(summary, previousRelease);

	const badges = buildBadges(summary);

	fs.writeFileSync(path.join(outDir, '.nojekyll'), '');
	fs.writeFileSync(path.join(outDir, 'summary.json'), `${JSON.stringify(summary, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'releases.json'), `${JSON.stringify(releaseHistory, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'badges', 'tests.json'), `${JSON.stringify(badges.tests, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'badges', 'coverage.json'), `${JSON.stringify(badges.coverage, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'badges', 'security.json'), `${JSON.stringify(badges.security, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'index.html'), renderHtml(summary, assets, releaseHistory));

	if (options.summaryMd) {
		fs.appendFileSync(options.summaryMd, renderMarkdownSummary(summary, options.pagesUrl));
	}

	return { summary, releaseHistory, badges, assets };
}

function parseArgs(argv) {
	const opts = {};
	for (let i = 0; i < argv.length; i += 1) {
		const arg = argv[i];
		const next = argv[i + 1];
		switch (arg) {
			case '--backend-unit-dir':
				opts.backendUnitDir = next;
				i += 1;
				break;
			case '--backend-integration-dir':
				opts.backendIntegrationDir = next;
				i += 1;
				break;
			case '--kover-xml':
				opts.koverXml = next;
				i += 1;
				break;
			case '--kover-html-dir':
				opts.koverHtmlDir = next;
				i += 1;
				break;
			case '--frontend-json':
				opts.frontendJson = next;
				i += 1;
				break;
			case '--e2e-json':
				opts.e2eJson = next;
				i += 1;
				break;
			case '--e2e-html-dir':
				opts.e2eHtmlDir = next;
				i += 1;
				break;
			case '--helm-xml':
				opts.helmXml = next;
				i += 1;
				break;
			case '--trivy-dir':
				opts.trivyDir = next;
				i += 1;
				break;
			case '--detekt-dir':
				opts.detektDir = next;
				i += 1;
				break;
			case '--codeql-json':
				opts.codeqlJson = next;
				i += 1;
				break;
			case '--lint-checks-json':
				opts.lintChecksJson = next;
				i += 1;
				break;
			case '--frontend-checks-json':
				opts.frontendChecksJson = next;
				i += 1;
				break;
			case '--web-dir':
				opts.webDir = next;
				i += 1;
				break;
			case '--previous-summary':
				opts.previousSummary = next;
				i += 1;
				break;
			case '--baseline-tag':
				opts.baselineTag = next;
				i += 1;
				break;
			case '--releases-json':
				opts.releasesJson = next;
				i += 1;
				break;
			case '--add-release-dir':
				opts.addReleaseDir = next;
				i += 1;
				break;
			case '--seed-release-dir':
				opts.seedReleaseDir = next;
				i += 1;
				break;
			case '--current-release-tag':
				opts.currentReleaseTag = next;
				i += 1;
				break;
			case '--current-release-date':
				opts.currentReleaseDate = next;
				i += 1;
				break;
			case '--out-dir':
				opts.outDir = next;
				i += 1;
				break;
			case '--summary-md':
				opts.summaryMd = next;
				i += 1;
				break;
			case '--pages-url':
				opts.pagesUrl = next;
				i += 1;
				break;
			case '--commit':
				opts.commit = next;
				i += 1;
				break;
			case '--repo':
				opts.repo = next;
				i += 1;
				break;
			case '--run-url':
				opts.runUrl = next;
				i += 1;
				break;
			default:
				throw new Error(`Unknown argument: ${arg}`);
		}
	}
	if (!opts.outDir) {
		throw new Error('Missing required argument: --out-dir');
	}
	return opts;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	const options = parseArgs(process.argv.slice(2));
	const { summary, releaseHistory } = buildReport(options);
	const primaryDeltas = summary.deltas ?? summary.releaseDeltas;
	const testDelta = formatDeltaInt(primaryDeltas?.totals?.passed);
	const covDelta = formatDeltaPercent(primaryDeltas?.coverage?.line?.percent);
	const vsParts = [];
	if (summary.previous?.shortCommit) vsParts.push(`vs ${summary.previous.shortCommit}`);
	if (summary.previousRelease?.releaseTag) vsParts.push(`vs ${summary.previousRelease.releaseTag}`);
	console.log(
		`Generated quality report: ${summary.totals.passed}/${summary.totals.tests} tests${testDelta ? ` ${testDelta}` : ''} across ${summary.suites.length} suites` +
			(summary.coverage
				? `, ${summary.coverage.line.percent.toFixed(1)}%${covDelta ? ` ${covDelta}` : ''} line coverage`
				: '') +
			(vsParts.length > 0 ? ` (${vsParts.join(', ')})` : '') +
			(releaseHistory.releases.length > 0 ? `, ${releaseHistory.releases.length} releases archived` : '')
	);
}
