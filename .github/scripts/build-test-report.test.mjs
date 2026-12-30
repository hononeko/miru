import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
	buildBadges,
	buildReport,
	compareSemverDesc,
	computeDeltas,
	coverageBadgeColor,
	formatDeltaInt,
	formatDeltaPercent,
	formatDuration,
	mergeReleaseHistory,
	parseCheckItemsJson,
	parseCodeqlJson,
	parseDetektDir,
	parseJUnitXml,
	parseKoverXml,
	parsePlaywrightJson,
	parseTrivyDir,
	parseVitestJson,
	resolveBaseline,
	resolveReleaseBaseline
} from './build-test-report.mjs';

test('parseJUnitXml parses Gradle single-testsuite and Helm multi-testsuite XML', () => {
	const gradleXml = `<?xml version="1.0" encoding="UTF-8"?>
<testsuite name="app.hononeko.miru.SampleTest" tests="5" skipped="1" failures="1" errors="0" time="1.234">
  <testcase name="a" classname="SampleTest" time="0.5"/>
</testsuite>`;
	assert.deepEqual(parseJUnitXml(gradleXml), {
		tests: 5,
		passed: 3,
		failed: 1,
		skipped: 1,
		durationMs: 1234,
		suitesCount: 1
	});

	const helmXml = `<testsuites>
  <testsuite id="0" tests="18" failures="0" errors="0" time="0.101" name="Deployment"/>
  <testsuite id="1" tests="8" failures="0" errors="1" time="0.092" name="Grafana"/>
</testsuites>`;
	assert.deepEqual(parseJUnitXml(helmXml), {
		tests: 26,
		passed: 25,
		failed: 1,
		skipped: 0,
		durationMs: 193,
		suitesCount: 2
	});
});

test('parseVitestJson aggregates counts and wall duration', () => {
	const vitestJson = JSON.stringify({
		numTotalTests: 12,
		numPassedTests: 10,
		numFailedTests: 1,
		numPendingTests: 1,
		numTodoTests: 0,
		startTime: 1000,
		testResults: [
			{ startTime: 1000, endTime: 1400, assertionResults: [{ duration: 10 }] },
			{ startTime: 1050, endTime: 2250, assertionResults: [{ duration: 20 }] }
		]
	});

	assert.deepEqual(parseVitestJson(vitestJson), {
		tests: 12,
		passed: 10,
		failed: 1,
		skipped: 1,
		durationMs: 1250,
		suitesCount: 2
	});
});

test('parsePlaywrightJson counts expected, flaky, skipped, and unexpected tests', () => {
	const pwJson = JSON.stringify({
		suites: [{ file: 'a.spec.ts' }, { file: 'b.spec.ts' }],
		stats: {
			duration: 45200.4,
			expected: 42,
			flaky: 2,
			unexpected: 0,
			skipped: 1
		}
	});

	assert.deepEqual(parsePlaywrightJson(pwJson), {
		tests: 45,
		passed: 44,
		failed: 0,
		skipped: 1,
		flaky: 2,
		durationMs: 45200,
		suitesCount: 2
	});
});

test('parseKoverXml reads root counters and per-package counters accurately', () => {
	const koverXml = `<?xml version="1.0" ?>
<report name="Kover Gradle Plugin XML report for :">
<package name="app/hononeko/miru/auth">
<class name="app/hononeko/miru/auth/Foo" sourcefilename="Foo.kt">
<counter type="LINE" missed="1" covered="9"/>
</class>
<sourcefile name="Foo.kt">
<counter type="LINE" missed="1" covered="9"/>
</sourcefile>
<counter type="INSTRUCTION" missed="10" covered="90"/>
<counter type="BRANCH" missed="5" covered="15"/>
<counter type="LINE" missed="10" covered="90"/>
<counter type="METHOD" missed="1" covered="9"/>
<counter type="CLASS" missed="0" covered="2"/>
</package>
<package name="app/hononeko/miru/service">
<sourcefile name="Bar.kt">
<counter type="LINE" missed="20" covered="180"/>
</sourcefile>
<counter type="INSTRUCTION" missed="50" covered="450"/>
<counter type="BRANCH" missed="20" covered="80"/>
<counter type="LINE" missed="20" covered="180"/>
<counter type="METHOD" missed="2" covered="18"/>
<counter type="CLASS" missed="0" covered="5"/>
</package>
<counter type="INSTRUCTION" missed="60" covered="540"/>
<counter type="BRANCH" missed="25" covered="95"/>
<counter type="LINE" missed="30" covered="270"/>
<counter type="METHOD" missed="3" covered="27"/>
<counter type="CLASS" missed="0" covered="7"/>
</report>`;

	const parsed = parseKoverXml(koverXml);
	assert.equal(parsed.line.covered, 270);
	assert.equal(parsed.line.missed, 30);
	assert.equal(parsed.line.total, 300);
	assert.equal(parsed.line.percent, 90);
	assert.equal(parsed.branch.percent, 79.2);
	assert.equal(parsed.packages.length, 2);
	assert.equal(parsed.packages[0].name, 'app.hononeko.miru.service');
	assert.equal(parsed.packages[1].name, 'app.hononeko.miru.auth');
});

test('buildBadges and coverageBadgeColor produce Shields.io v1 endpoint schemas', () => {
	assert.equal(coverageBadgeColor(93.4), 'brightgreen');
	assert.equal(coverageBadgeColor(80), 'green');
	assert.equal(coverageBadgeColor(68), 'yellowgreen');
	assert.equal(coverageBadgeColor(55), 'yellow');
	assert.equal(coverageBadgeColor(42), 'orange');

	const badges = buildBadges({
		totals: { tests: 1234, passed: 1234, failed: 0, skipped: 0, suites: 50 },
		coverage: { line: { percent: 93.4 } }
	});
	assert.deepEqual(badges.tests, {
		schemaVersion: 1,
		label: 'tests',
		message: '1,234 passing ↗',
		color: 'brightgreen'
	});
	assert.deepEqual(badges.coverage, {
		schemaVersion: 1,
		label: 'coverage',
		message: '93.4%',
		color: 'brightgreen'
	});
});

test('formatDuration formats milliseconds, seconds, and minutes cleanly', () => {
	assert.equal(formatDuration(0), '—');
	assert.equal(formatDuration(420), '420ms');
	assert.equal(formatDuration(12340), '12.3s');
	assert.equal(formatDuration(125000), '2m 5s');
});

test('buildReport generates site artifacts, badges, HTML, and Markdown summary end-to-end', () => {
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'miru-report-test-'));
	try {
		const unitDir = path.join(tmp, 'unit');
		const intDir = path.join(tmp, 'integration');
		const koverHtml = path.join(tmp, 'kover-html');
		const pwHtml = path.join(tmp, 'pw-html');
		const outDir = path.join(tmp, 'site');
		const summaryMd = path.join(tmp, 'step-summary.md');

		fs.mkdirSync(unitDir, { recursive: true });
		fs.mkdirSync(intDir, { recursive: true });
		fs.mkdirSync(koverHtml, { recursive: true });
		fs.mkdirSync(pwHtml, { recursive: true });

		fs.writeFileSync(
			path.join(unitDir, 'TEST-Unit.xml'),
			'<testsuite name="Unit" tests="100" skipped="0" failures="0" errors="0" time="4.5"/>'
		);
		fs.writeFileSync(
			path.join(intDir, 'TEST-PostgresIT.xml'),
			'<testsuite name="PostgresIT" tests="25" skipped="0" failures="0" errors="0" time="12.0"/>'
		);
		const frontendJson = path.join(tmp, 'vitest.json');
		fs.writeFileSync(
			frontendJson,
			JSON.stringify({
				numTotalTests: 50,
				numPassedTests: 50,
				numFailedTests: 0,
				numPendingTests: 0,
				numTodoTests: 0,
				startTime: 1000,
				testResults: [{ startTime: 1000, endTime: 2500, assertionResults: [] }]
			})
		);
		const e2eJson = path.join(tmp, 'pw.json');
		fs.writeFileSync(
			e2eJson,
			JSON.stringify({
				suites: [{ file: 'login.spec.ts' }],
				stats: { duration: 60000, expected: 30, flaky: 1, unexpected: 0, skipped: 0 }
			})
		);
		const helmXml = path.join(tmp, 'helm.xml');
		fs.writeFileSync(
			helmXml,
			'<testsuites><testsuite tests="40" failures="0" errors="0" time="0.2" name="Helm"/></testsuites>'
		);
		const koverXml = path.join(tmp, 'kover.xml');
		fs.writeFileSync(
			koverXml,
			`<report><package name="app/hononeko/miru/core"><counter type="LINE" missed="7" covered="93"/><counter type="BRANCH" missed="20" covered="80"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="1" covered="9"/><counter type="CLASS" missed="0" covered="2"/></package><counter type="LINE" missed="7" covered="93"/><counter type="BRANCH" missed="20" covered="80"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="1" covered="9"/><counter type="CLASS" missed="0" covered="2"/></report>`
		);
		fs.writeFileSync(path.join(koverHtml, 'index.html'), '<html>kover</html>');
		fs.writeFileSync(path.join(pwHtml, 'index.html'), '<html>playwright</html>');

		const { summary } = buildReport({
			backendUnitDir: unitDir,
			backendIntegrationDir: intDir,
			koverXml,
			koverHtmlDir: koverHtml,
			frontendJson,
			e2eJson,
			e2eHtmlDir: pwHtml,
			helmXml,
			outDir,
			summaryMd,
			pagesUrl: 'https://hononeko.github.io/miru/',
			commit: 'abcdef1234567890',
			repo: 'hononeko/miru',
			runUrl: 'https://github.com/hononeko/miru/actions/runs/42',
			generatedAt: '2026-12-20T15:00:00.000Z'
		});

		assert.equal(summary.totals.tests, 246);
		assert.equal(summary.totals.passed, 246);
		assert.equal(summary.totals.failed, 0);
		assert.equal(summary.suites.length, 5);
		assert.equal(summary.coverage.line.percent, 93);

		assert.ok(fs.existsSync(path.join(outDir, '.nojekyll')));
		assert.ok(fs.existsSync(path.join(outDir, 'index.html')));
		assert.ok(fs.existsSync(path.join(outDir, 'summary.json')));
		assert.ok(fs.existsSync(path.join(outDir, 'kover', 'index.html')));
		assert.ok(fs.existsSync(path.join(outDir, 'playwright', 'index.html')));

		const testsBadge = JSON.parse(fs.readFileSync(path.join(outDir, 'badges', 'tests.json'), 'utf8'));
		assert.equal(testsBadge.message, '246 passing ↗');
		const covBadge = JSON.parse(fs.readFileSync(path.join(outDir, 'badges', 'coverage.json'), 'utf8'));
		assert.equal(covBadge.message, '93.0%');

		const html = fs.readFileSync(path.join(outDir, 'index.html'), 'utf8');
		assert.match(html, /Miru/);
		assert.match(html, /kover\/index\.html/);
		assert.match(html, /playwright\/index\.html/);
		assert.match(html, /abcdef1/);
		assert.match(html, /id="theme-toggle"/);
		assert.match(html, /id="pkg-filter"/);
		assert.match(html, /#12301f/);
		assert.match(html, /#e07a2c/);

		const md = fs.readFileSync(summaryMd, 'utf8');
		assert.match(md, /Published Quality & Test Report/);
		assert.match(md, /246/);
		assert.match(md, /93\.0%/);
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
});

test('buildReport bundles self-hosted fonts and favicon when webDir is provided', () => {
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'miru-report-assets-'));
	try {
		const fakeWeb = path.join(tmp, 'web');
		const outDir = path.join(tmp, 'site');
		const fontDir = path.join(fakeWeb, 'node_modules', '@fontsource-variable', 'josefin-sans', 'files');
		fs.mkdirSync(fontDir, { recursive: true });
		fs.mkdirSync(path.join(fakeWeb, 'static'), { recursive: true });
		fs.writeFileSync(path.join(fontDir, 'josefin-sans-latin-wght-normal.woff2'), 'woff2');
		fs.writeFileSync(path.join(fakeWeb, 'static', 'favicon.svg'), '<svg/>');

		const { assets } = buildReport({ webDir: fakeWeb, outDir });
		assert.equal(assets.hasFavicon, true);
		assert.equal(assets.fonts.length, 1);
		assert.ok(fs.existsSync(path.join(outDir, 'favicon.svg')));
		assert.ok(fs.existsSync(path.join(outDir, 'fonts', 'josefin-sans.woff2')));

		const html = fs.readFileSync(path.join(outDir, 'index.html'), 'utf8');
		assert.match(html, /href="\.\/favicon\.svg"/);
		assert.match(html, /url\("\.\/fonts\/josefin-sans\.woff2"\)/);
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
});

test('parseTrivyDir, parseDetektDir, parseCodeqlJson, and parseCheckItemsJson aggregate security scans', () => {
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'miru-scans-test-'));
	try {
		const trivyDir = path.join(tmp, 'trivy');
		const detektDir = path.join(tmp, 'detekt');
		fs.mkdirSync(trivyDir, { recursive: true });
		fs.mkdirSync(detektDir, { recursive: true });

		fs.writeFileSync(
			path.join(trivyDir, 'trivy-amd64.json'),
			JSON.stringify({
				SchemaVersion: 2,
				Results: [
					{ Target: 'debian 13', Class: 'os-pkgs' },
					{ Target: 'opt/miru/miru-all.jar', Class: 'lang-pkgs', Vulnerabilities: [] }
				]
			})
		);
		fs.writeFileSync(
			path.join(trivyDir, 'trivy-arm64.json'),
			JSON.stringify({
				SchemaVersion: 2,
				Results: [{ Target: 'debian 13', Class: 'os-pkgs' }]
			})
		);

		const trivy = parseTrivyDir(trivyDir);
		assert.equal(trivy.findings, 0);
		assert.equal(trivy.status, 'passed');
		assert.equal(trivy.targetsCount, 3);
		assert.deepEqual(trivy.arches, ['amd64', 'arm64']);

		fs.writeFileSync(
			path.join(detektDir, 'main.xml'),
			'<?xml version="1.0" encoding="UTF-8"?><checkstyle version="4.3"></checkstyle>'
		);
		fs.writeFileSync(
			path.join(detektDir, 'test.xml'),
			'<?xml version="1.0" encoding="UTF-8"?><checkstyle version="4.3"><file name="A.kt"><error line="1" severity="warning" message="bad"/></file></checkstyle>'
		);
		const detekt = parseDetektDir(detektDir);
		assert.equal(detekt.findings, 1);
		assert.equal(detekt.status, 'failed');
		assert.equal(detekt.reportsCount, 2);

		const codeql = parseCodeqlJson(
			JSON.stringify({ openAlerts: 0, languages: ['actions', 'java-kotlin', 'javascript-typescript'] })
		);
		assert.equal(codeql.findings, 0);
		assert.equal(codeql.status, 'passed');

		const checks = parseCheckItemsJson(
			JSON.stringify([
				{
					id: 'actions-security',
					label: 'Workflow Security (zizmor + actionlint)',
					description: 'Workflow lint and security audit',
					scope: '11 workflows',
					findings: 0,
					status: 'passed'
				}
			])
		);
		assert.equal(checks.length, 1);
		assert.equal(checks[0].status, 'passed');

		// End-to-end buildReport with clean Trivy + CodeQL + lint checks emits security badge & section
		fs.writeFileSync(
			path.join(detektDir, 'test.xml'),
			'<?xml version="1.0" encoding="UTF-8"?><checkstyle version="4.3"></checkstyle>'
		);
		const codeqlFile = path.join(tmp, 'codeql.json');
		fs.writeFileSync(
			codeqlFile,
			JSON.stringify({ openAlerts: 0, languages: ['actions', 'java-kotlin', 'javascript-typescript'] })
		);
		const lintFile = path.join(tmp, 'lint.json');
		fs.writeFileSync(lintFile, JSON.stringify(checks));

		const outDir = path.join(tmp, 'site');
		const summaryMd = path.join(tmp, 'summary.md');
		const { summary, badges } = buildReport({
			trivyDir,
			detektDir,
			codeqlJson: codeqlFile,
			lintChecksJson: lintFile,
			outDir,
			summaryMd
		});

		assert.equal(summary.scans.length, 4);
		assert.equal(summary.scanTotals.findings, 0);
		assert.equal(summary.scanTotals.passed, 4);
		assert.deepEqual(badges.security, {
			schemaVersion: 1,
			label: 'security',
			message: '0 CVEs · 0 findings',
			color: 'brightgreen'
		});

		const html = fs.readFileSync(path.join(outDir, 'index.html'), 'utf8');
		assert.match(html, /Static Analysis &amp; Security/);
		assert.match(html, /Trivy Container CVE Scan/);
		assert.match(html, /CodeQL SAST/);
		assert.match(html, /badges\/security\.json/);

		const md = fs.readFileSync(summaryMd, 'utf8');
		assert.match(md, /Static Analysis & Security/);
		assert.match(md, /0 critical · 0 high/);
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
});

test('formatDeltaInt and formatDeltaPercent format signed deltas and omit zero', () => {
	assert.equal(formatDeltaInt(0), '');
	assert.equal(formatDeltaInt(NaN), '');
	assert.equal(formatDeltaInt(3), '(+3)');
	assert.equal(formatDeltaInt(-2), '(-2)');
	assert.equal(formatDeltaInt(1250), '(+1,250)');

	assert.equal(formatDeltaPercent(0), '');
	assert.equal(formatDeltaPercent(0.04), '');
	assert.equal(formatDeltaPercent(0.20000000000000284), '(+0.2%)');
	assert.equal(formatDeltaPercent(-1.35), '(-1.4%)');
});

test('compareSemverDesc orders SemVer tags numerically newest-first', () => {
	const tags = ['2.9.0', '2.12.0', '2.2.1', '2.11.0', '2.12.0-rc.1', '1.11.0'];
	tags.sort(compareSemverDesc);
	assert.deepEqual(tags, ['2.12.0', '2.12.0-rc.1', '2.11.0', '2.9.0', '2.2.1', '1.11.0']);
});

test('mergeReleaseHistory merges, sorts by SemVer, and computes release-over-release deltas', () => {
	const makeSummary = (commit, passed, linePct, branchPct, findings = 0) => ({
		schemaVersion: 1,
		commit,
		shortCommit: commit.slice(0, 7),
		generatedAt: '2026-12-20T12:00:00.000Z',
		totals: { tests: passed, passed, failed: 0, skipped: 0, suites: 10 },
		suites: [{ id: 'backend-unit', tests: passed, passed, failed: 0, skipped: 0, suitesCount: 10 }],
		coverage: {
			line: { covered: linePct, total: 100, percent: linePct },
			branch: { covered: branchPct, total: 100, percent: branchPct }
		},
		scanTotals: { checks: 2, passed: findings === 0 ? 2 : 1, failed: findings === 0 ? 0 : 1, findings },
		scans: [{ id: 'detekt', findings }]
	});

	const initial = mergeReleaseHistory(
		null,
		[{ tag: '2.9.0', releasedAt: '2026-12-10T00:00:00Z', summary: makeSummary('aaaa1110000', 1000, 88, 76, 1) }],
		{ updatedAt: '2026-12-10T00:00:00Z' }
	);
	assert.equal(initial.releases.length, 1);
	assert.equal(initial.releases[0].tag, '2.9.0');
	assert.equal(initial.releases[0].previousTag, null);
	assert.equal(initial.releases[0].deltas, null);

	const merged = mergeReleaseHistory(
		initial,
		[
			{ tag: '2.12.0', releasedAt: '2026-12-30T00:00:00Z', summary: makeSummary('cccc3330000', 1150, 91.5, 80, 0) },
			{ tag: '2.10.0', releasedAt: '2026-12-20T00:00:00Z', summary: makeSummary('bbbb2220000', 1050, 89.2, 78, 0) }
		],
		{ updatedAt: '2026-12-30T00:00:00Z' }
	);

	assert.deepEqual(
		merged.releases.map((r) => r.tag),
		['2.12.0', '2.10.0', '2.9.0']
	);
	assert.equal(merged.releases[0].previousTag, '2.10.0');
	assert.equal(merged.releases[0].deltas.totals.passed, 100);
	assert.equal(merged.releases[0].deltas.coverage.line.percent, 2.3);
	assert.equal(merged.releases[0].deltas.coverage.branch.percent, 2);

	assert.equal(merged.releases[1].previousTag, '2.9.0');
	assert.equal(merged.releases[1].deltas.totals.passed, 50);
	assert.equal(merged.releases[1].deltas.coverage.line.percent, 1.2);
	assert.equal(merged.releases[1].deltas.scanTotals.findings, -1);

	assert.equal(merged.releases[2].previousTag, null);
	assert.equal(merged.releases[2].deltas, null);

	const resolved = resolveReleaseBaseline(merged, '2.12.0', 'dddd4440000');
	assert.equal(resolved.releaseTag, '2.12.0');
	assert.equal(resolved.shortCommit, 'cccc333');
	assert.equal(resolved.totals.passed, 1150);

	// Guard against comparing a release commit against itself
	assert.equal(resolveReleaseBaseline(merged, '2.12.0', 'cccc3330000'), null);
});

test('resolveBaseline handles commit baselines, same-commit reruns, and missing data', () => {
	const priorSummary = {
		schemaVersion: 1,
		commit: '1111111aaaaaaaa',
		shortCommit: '1111111',
		generatedAt: '2026-12-19T12:00:00.000Z',
		totals: { tests: 100, passed: 100, failed: 0, skipped: 0, suites: 5 },
		suites: [{ id: 'backend-unit', tests: 100, passed: 100, failed: 0, skipped: 0, suitesCount: 5 }],
		coverage: {
			line: { covered: 90, total: 100, percent: 90 },
			branch: { covered: 75, total: 100, percent: 75 },
			packages: [{ name: 'app.hononeko.miru.core', line: { percent: 90 }, branch: { percent: 75 }, method: { percent: 80 } }]
		},
		scanTotals: { checks: 1, passed: 1, failed: 0, findings: 0 },
		scans: [{ id: 'detekt', findings: 0 }]
	};

	const baselineForNewCommit = resolveBaseline(priorSummary, '2222222bbbbbbbb');
	assert.equal(baselineForNewCommit.releaseTag, undefined);
	assert.equal(baselineForNewCommit.shortCommit, '1111111');
	assert.equal(baselineForNewCommit.totals.passed, 100);
	assert.equal(baselineForNewCommit.coverage.packages, undefined);

	// Same commit without nested previous -> do not compare commit to itself
	assert.equal(resolveBaseline(priorSummary, '1111111aaaaaaaa'), null);

	// Same commit WITH nested previous -> preserve original baseline
	const commitBSummary = {
		...priorSummary,
		commit: '2222222bbbbbbbb',
		shortCommit: '2222222',
		totals: { tests: 103, passed: 103, failed: 0, skipped: 0, suites: 6 },
		previous: baselineForNewCommit
	};
	const preserved = resolveBaseline(commitBSummary, '2222222bbbbbbbb');
	assert.equal(preserved.shortCommit, '1111111');
	assert.equal(preserved.totals.passed, 100);

	assert.equal(resolveBaseline(null, '2222222'), null);
	assert.equal(resolveBaseline({}, '2222222'), null);
});

test('buildReport supports dual commit/release toggleable deltas and durable Release History', () => {
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'miru-report-deltas-'));
	try {
		const unitDir = path.join(tmp, 'unit');
		const e2eJson = path.join(tmp, 'pw.json');
		const koverXml = path.join(tmp, 'kover.xml');
		const detektDir = path.join(tmp, 'detekt');
		fs.mkdirSync(unitDir, { recursive: true });
		fs.mkdirSync(detektDir, { recursive: true });

		// 1. Release 2.12.0 build (commit A) — recorded directly via currentReleaseTag
		fs.writeFileSync(
			path.join(unitDir, 'TEST-Unit.xml'),
			'<testsuite name="Unit" tests="1231" skipped="0" failures="0" errors="0" time="4.0"/>'
		);
		fs.writeFileSync(
			e2eJson,
			JSON.stringify({
				suites: [{ file: 'login.spec.ts' }],
				stats: { duration: 50000, expected: 30, flaky: 0, unexpected: 0, skipped: 0 }
			})
		);
		fs.writeFileSync(
			koverXml,
			`<report><package name="app/hononeko/miru/core"><counter type="LINE" missed="10" covered="90"/><counter type="BRANCH" missed="20" covered="80"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="2" covered="8"/><counter type="CLASS" missed="0" covered="2"/></package><counter type="LINE" missed="10" covered="90"/><counter type="BRANCH" missed="20" covered="80"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="2" covered="8"/><counter type="CLASS" missed="0" covered="2"/></report>`
		);
		fs.writeFileSync(
			path.join(detektDir, 'main.xml'),
			'<?xml version="1.0" encoding="UTF-8"?><checkstyle version="4.3"><file name="A.kt"><error line="1" severity="warning" message="issue"/></file></checkstyle>'
		);

		const outDirA = path.join(tmp, 'site-a');
		const { releaseHistory: historyA } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			currentReleaseTag: '2.12.0',
			currentReleaseDate: '2026-12-19T12:00:00.000Z',
			outDir: outDirA,
			commit: '1111111aaaaaaaa',
			generatedAt: '2026-12-19T12:00:00.000Z'
		});
		assert.equal(historyA.releases.length, 1);
		assert.equal(historyA.releases[0].tag, '2.12.0');
		assert.ok(fs.existsSync(path.join(outDirA, 'releases.json')));

		// 2. Commit B after 2.12.0: +3 unit tests, +1 spec file, -1 e2e test, +3.0% line cov, -2.0% branch cov, -1 detekt issue
		fs.writeFileSync(
			path.join(unitDir, 'TEST-Unit.xml'),
			'<testsuite name="Unit" tests="1232" skipped="0" failures="0" errors="0" time="4.1"/>'
		);
		fs.writeFileSync(
			path.join(unitDir, 'TEST-UnitExtra.xml'),
			'<testsuite name="UnitExtra" tests="2" skipped="0" failures="0" errors="0" time="0.2"/>'
		);
		fs.writeFileSync(
			e2eJson,
			JSON.stringify({
				suites: [{ file: 'login.spec.ts' }],
				stats: { duration: 48000, expected: 29, flaky: 0, unexpected: 0, skipped: 0 }
			})
		);
		fs.writeFileSync(
			koverXml,
			`<report><package name="app/hononeko/miru/core"><counter type="LINE" missed="7" covered="93"/><counter type="BRANCH" missed="22" covered="78"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="2" covered="8"/><counter type="CLASS" missed="0" covered="2"/></package><counter type="LINE" missed="7" covered="93"/><counter type="BRANCH" missed="22" covered="78"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="2" covered="8"/><counter type="CLASS" missed="0" covered="2"/></report>`
		);
		fs.writeFileSync(
			path.join(detektDir, 'main.xml'),
			'<?xml version="1.0" encoding="UTF-8"?><checkstyle version="4.3"></checkstyle>'
		);

		const outDirB = path.join(tmp, 'site-b');
		const summaryMdB = path.join(tmp, 'summary-b.md');
		const { summary: summaryB } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirA, 'summary.json'),
			releasesJson: path.join(outDirA, 'releases.json'),
			baselineTag: '2.12.0',
			outDir: outDirB,
			summaryMd: summaryMdB,
			pagesUrl: 'https://hononeko.github.io/miru/',
			commit: '2222222bbbbbbbb',
			generatedAt: '2026-12-20T12:00:00.000Z'
		});

		assert.equal(summaryB.previous.shortCommit, '1111111');
		assert.equal(summaryB.previousRelease.releaseTag, '2.12.0');
		assert.equal(summaryB.deltas.totals.passed, 2);
		assert.equal(summaryB.releaseDeltas.totals.passed, 2);
		assert.equal(summaryB.releaseDeltas.coverage.line.percent, 3);
		assert.equal(summaryB.releaseDeltas.coverage.branch.percent, -2);

		// 3. Commit C (still under 2.12.0) adds 5 more unit tests and +2.0% line coverage:
		//    - per-commit deltas (vs B): +5 unit tests, +2.0% line coverage
		//    - release deltas (vs 2.12.0): +8 unit tests (+7 total), +5.0% line coverage
		fs.writeFileSync(
			path.join(unitDir, 'TEST-UnitExtra.xml'),
			'<testsuite name="UnitExtra" tests="7" skipped="0" failures="0" errors="0" time="0.3"/>'
		);
		fs.writeFileSync(
			koverXml,
			`<report><package name="app/hononeko/miru/core"><counter type="LINE" missed="5" covered="95"/><counter type="BRANCH" missed="22" covered="78"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="2" covered="8"/><counter type="CLASS" missed="0" covered="2"/></package><counter type="LINE" missed="5" covered="95"/><counter type="BRANCH" missed="22" covered="78"/><counter type="INSTRUCTION" missed="10" covered="90"/><counter type="METHOD" missed="2" covered="8"/><counter type="CLASS" missed="0" covered="2"/></report>`
		);
		const outDirC = path.join(tmp, 'site-c');
		const summaryMdC = path.join(tmp, 'summary-c.md');
		const { summary: summaryC } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirB, 'summary.json'),
			releasesJson: path.join(outDirB, 'releases.json'),
			baselineTag: '2.12.0',
			outDir: outDirC,
			summaryMd: summaryMdC,
			pagesUrl: 'https://hononeko.github.io/miru/',
			commit: '3333333cccccccc',
			generatedAt: '2026-12-21T12:00:00.000Z'
		});

		assert.equal(summaryC.previous.shortCommit, '2222222');
		assert.equal(summaryC.deltas.suites['backend-unit'].passed, 5);
		assert.equal(summaryC.deltas.coverage.line.percent, 2);

		assert.equal(summaryC.previousRelease.releaseTag, '2.12.0');
		assert.equal(summaryC.previousRelease.shortCommit, '1111111');
		assert.equal(summaryC.releaseDeltas.suites['backend-unit'].passed, 8);
		assert.equal(summaryC.releaseDeltas.totals.passed, 7);
		assert.equal(summaryC.releaseDeltas.coverage.line.percent, 5);
		assert.equal(summaryC.releaseDeltas.scanTotals.findings, -1);

		const htmlC = fs.readFileSync(path.join(outDirC, 'index.html'), 'utf8');
		// Defaults to commit mode, with toggle to switch to 2.12.0
		assert.match(htmlC, /<html lang="en" data-baseline="commit">/);
		assert.match(htmlC, /data-set-baseline="commit"/);
		assert.match(htmlC, /data-set-baseline="release"[^>]*>vs 2\.12\.0<\/button>/);
		assert.match(htmlC, /data-delta-mode="commit"[^>]*>\(vs <a href="https:\/\/github\.com\/hononeko\/miru\/commit\/2222222bbbbbbbb">2222222<\/a>\)/);
		assert.match(htmlC, /data-delta-mode="release"[^>]*>\(vs <a href="https:\/\/github\.com\/hononeko\/miru\/releases\/tag\/2\.12\.0" title="Release 2\.12\.0 \(1111111\)">2\.12\.0<\/a>\)/);
		assert.match(htmlC, /1,239 <span class="delta delta-pos" data-delta-mode="commit" title="\+5 vs 2222222">\(\+5\)<\/span> <span class="delta delta-pos" data-delta-mode="release" title="\+8 vs 2\.12\.0">\(\+8\)<\/span>/);
		assert.match(htmlC, /95\.0%<\/strong> <span class="delta delta-pos" data-delta-mode="commit" title="\+2\.0% vs 2222222">\(\+2\.0%\)<\/span> <span class="delta delta-pos" data-delta-mode="release" title="\+5\.0% vs 2\.12\.0">\(\+5\.0%\)<\/span>/);
		assert.match(htmlC, /id="releases-heading">Release History<\/h2>/);
		assert.match(htmlC, /href="\.\/releases\.json"/);
		// Package breakdown stays delta-free
		assert.match(
			htmlC,
			/<tr data-pkg="app\.hononeko\.miru\.core">\s*<td><code>app\.hononeko\.miru\.core<\/code><\/td>\s*<td class="num">95\.0%<\/td>/
		);

		const mdC = fs.readFileSync(summaryMdC, 'utf8');
		assert.match(mdC, /\*\*Commit:\*\* `3333333` \(vs `2222222` · vs `2\.12\.0`\)/);
		assert.match(mdC, /\| Backend Unit \(Kotest\) \| 2 \| 1,239 \(\+5\) \| 0 \| 0 \|/);
		assert.match(mdC, /Line \*\*95\.0%\*\* \(\+2\.0%\)/);
		assert.match(mdC, /\*\*Since `2\.12\.0`:\*\* Tests \*\*\+7\*\* · Line \*\*\+5\.0%\*\* · Branch \*\*-2\.0%\*\* · Findings \*\*-1\*\*/);

		// 4. Release 2.13.0 is cut at commit C, then commit D runs and archives 2.13.0 via addReleaseDir
		const addReleaseDir = path.join(tmp, 'new-releases');
		fs.mkdirSync(addReleaseDir, { recursive: true });
		fs.writeFileSync(
			path.join(addReleaseDir, '2.13.0.json'),
			JSON.stringify({
				tag: '2.13.0',
				releasedAt: '2026-12-22T09:00:00Z',
				summary: JSON.parse(fs.readFileSync(path.join(outDirC, 'summary.json'), 'utf8'))
			})
		);
		const outDirD = path.join(tmp, 'site-d');
		const { summary: summaryD, releaseHistory: historyD } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirC, 'summary.json'),
			releasesJson: path.join(outDirC, 'releases.json'),
			addReleaseDir,
			baselineTag: '2.13.0',
			outDir: outDirD,
			commit: '4444444dddddddd',
			generatedAt: '2026-12-22T12:00:00.000Z'
		});
		assert.deepEqual(
			historyD.releases.map((r) => r.tag),
			['2.13.0', '2.12.0']
		);
		assert.equal(historyD.releases[0].previousTag, '2.12.0');
		assert.equal(historyD.releases[0].deltas.totals.passed, 7);
		assert.equal(historyD.releases[0].deltas.coverage.line.percent, 5);
		assert.equal(summaryD.previousRelease.releaseTag, '2.13.0');
		const htmlD = fs.readFileSync(path.join(outDirD, 'index.html'), 'utf8');
		assert.match(htmlD, /class="release-tag" href="https:\/\/github\.com\/hononeko\/miru\/releases\/tag\/2\.13\.0">2\.13\.0<\/a>/);
		assert.match(htmlD, /title="\+7 vs 2\.12\.0">\(\+7\)<\/span>/);
		assert.match(htmlD, /title="\+5\.0% vs 2\.12\.0">\(\+5\.0%\)<\/span>/);

		// 5. Same-commit rerun on commit C preserves both commit (vs B) and release (vs 2.12.0) baselines
		const outDirC2 = path.join(tmp, 'site-c2');
		const { summary: summaryC2 } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirC, 'summary.json'),
			releasesJson: path.join(outDirC, 'releases.json'),
			baselineTag: '2.12.0',
			outDir: outDirC2,
			commit: '3333333cccccccc',
			generatedAt: '2026-12-21T12:30:00.000Z'
		});
		assert.equal(summaryC2.previous.shortCommit, '2222222');
		assert.equal(summaryC2.deltas.suites['backend-unit'].passed, 5);
		assert.equal(summaryC2.previousRelease.releaseTag, '2.12.0');
		assert.equal(summaryC2.releaseDeltas.suites['backend-unit'].passed, 8);

		// 6. Migrates legacy previous.releaseTag into releases.json when upgrading without releasesJson
		const legacySummaryPath = path.join(tmp, 'legacy-summary.json');
		const baseA = JSON.parse(fs.readFileSync(path.join(outDirA, 'summary.json'), 'utf8'));
		fs.writeFileSync(
			legacySummaryPath,
			JSON.stringify({
				...JSON.parse(fs.readFileSync(path.join(outDirB, 'summary.json'), 'utf8')),
				previous: {
					releaseTag: '2.12.0',
					commit: baseA.commit,
					shortCommit: baseA.shortCommit,
					generatedAt: baseA.generatedAt,
					totals: baseA.totals,
					suites: baseA.suites,
					coverage: baseA.coverage,
					scanTotals: baseA.scanTotals,
					scans: baseA.scans
				},
				previousRelease: undefined,
				releaseDeltas: undefined
			})
		);
		const outDirMigrated = path.join(tmp, 'site-migrated');
		const { summary: summaryMigrated, releaseHistory: historyMigrated } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: legacySummaryPath,
			baselineTag: '2.12.0',
			outDir: outDirMigrated,
			commit: '3333333cccccccc',
			generatedAt: '2026-12-21T12:00:00.000Z'
		});
		assert.deepEqual(
			historyMigrated.releases.map((r) => r.tag),
			['2.12.0']
		);
		assert.equal(summaryMigrated.previous.shortCommit, '2222222');
		assert.equal(summaryMigrated.previous.releaseTag, undefined);
		assert.equal(summaryMigrated.previousRelease.releaseTag, '2.12.0');
		assert.equal(summaryMigrated.previousRelease.shortCommit, '1111111');
		assert.equal(summaryMigrated.releaseDeltas.suites['backend-unit'].passed, 8);

		// 7. seedReleaseDir backfills pre-ledger releases without overwriting existing ledger entries
		const seedDir = path.join(tmp, 'seed-releases');
		fs.mkdirSync(seedDir, { recursive: true });
		fs.writeFileSync(
			path.join(seedDir, '2.11.0.json'),
			JSON.stringify({
				tag: '2.11.0',
				releasedAt: '2026-12-10T00:00:00Z',
				summary: {
					...baseA,
					commit: '0000000aaaaaaaa',
					shortCommit: '0000000',
					totals: { tests: 1200, passed: 1200, failed: 0, skipped: 0, suites: 1 }
				}
			})
		);
		// Duplicate 2.12.0 seed with bogus total must NOT overwrite the existing 2.12.0 entry
		fs.writeFileSync(
			path.join(seedDir, '2.12.0.json'),
			JSON.stringify({
				tag: '2.12.0',
				releasedAt: '2026-12-19T12:00:00.000Z',
				summary: {
					...baseA,
					totals: { tests: 1, passed: 1, failed: 0, skipped: 0, suites: 1 }
				}
			})
		);
		const outDirSeeded = path.join(tmp, 'site-seeded');
		const { releaseHistory: historySeeded } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirC, 'summary.json'),
			releasesJson: path.join(outDirA, 'releases.json'),
			seedReleaseDir: seedDir,
			baselineTag: '2.12.0',
			outDir: outDirSeeded,
			commit: '3333333cccccccc',
			generatedAt: '2026-12-21T12:00:00.000Z'
		});
		assert.deepEqual(
			historySeeded.releases.map((r) => r.tag),
			['2.12.0', '2.11.0']
		);
		assert.equal(historySeeded.releases[0].totals.passed, 1261);
		assert.equal(historySeeded.releases[0].previousTag, '2.11.0');
		assert.equal(historySeeded.releases[0].deltas.totals.passed, 61);

		// 8. Malformed previousSummary and releasesJson degrade gracefully without throwing
		const badPrev = path.join(tmp, 'bad.json');
		fs.writeFileSync(badPrev, '{ not valid json');
		const outDirBad = path.join(tmp, 'site-bad');
		const { summary: summaryBad, releaseHistory: historyBad } = buildReport({
			backendUnitDir: unitDir,
			previousSummary: badPrev,
			releasesJson: badPrev,
			baselineTag: '2.12.0',
			outDir: outDirBad,
			commit: '5555555eeeeeeee'
		});
		assert.equal(summaryBad.previous, null);
		assert.equal(summaryBad.deltas, null);
		assert.equal(summaryBad.previousRelease, null);
		assert.equal(summaryBad.releaseDeltas, null);
		assert.equal(historyBad.releases.length, 0);
		assert.equal(computeDeltas(summaryBad, null), null);
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
});
