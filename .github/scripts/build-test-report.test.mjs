import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {
	buildBadges,
	buildReport,
	computeDeltas,
	coverageBadgeColor,
	formatDeltaInt,
	formatDeltaPercent,
	formatDuration,
	parseCheckItemsJson,
	parseCodeqlJson,
	parseDetektDir,
	parseJUnitXml,
	parseKoverXml,
	parsePlaywrightJson,
	parseTrivyDir,
	parseVitestJson,
	resolveBaseline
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

test('resolveBaseline handles release baselines, carry-forward across commits, reruns, and fallback mode', () => {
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

	// First commit after release 2.11.0 promotes priorSummary as the 2.11.0 baseline
	const releaseBaseline = resolveBaseline(priorSummary, '2222222bbbbbbbb', { baselineTag: '2.11.0' });
	assert.equal(releaseBaseline.releaseTag, '2.11.0');
	assert.equal(releaseBaseline.shortCommit, '1111111');
	assert.equal(releaseBaseline.totals.passed, 100);
	assert.equal(releaseBaseline.coverage.line.percent, 90);
	assert.equal(releaseBaseline.coverage.packages, undefined);

	// Subsequent commit C carries forward the 2.11.0 baseline from commit B's summary.json
	const commitBSummary = {
		...priorSummary,
		commit: '2222222bbbbbbbb',
		shortCommit: '2222222',
		totals: { tests: 103, passed: 103, failed: 0, skipped: 0, suites: 6 },
		previous: releaseBaseline
	};
	const carriedForCommitC = resolveBaseline(commitBSummary, '3333333cccccccc', { baselineTag: '2.11.0' });
	assert.equal(carriedForCommitC.releaseTag, '2.11.0');
	assert.equal(carriedForCommitC.shortCommit, '1111111');
	assert.equal(carriedForCommitC.totals.passed, 100);

	// Same-commit rerun on commit B preserves the 2.11.0 baseline
	const rerunCommitB = resolveBaseline(commitBSummary, '2222222bbbbbbbb', { baselineTag: '2.11.0' });
	assert.equal(rerunCommitB.releaseTag, '2.11.0');
	assert.equal(rerunCommitB.shortCommit, '1111111');
	assert.equal(rerunCommitB.totals.passed, 100);

	// Once commit B is released as 2.12.0, commit C promotes commit B's top-level totals as 2.12.0
	const nextReleaseBaseline = resolveBaseline(commitBSummary, '3333333cccccccc', { baselineTag: '2.12.0' });
	assert.equal(nextReleaseBaseline.releaseTag, '2.12.0');
	assert.equal(nextReleaseBaseline.shortCommit, '2222222');
	assert.equal(nextReleaseBaseline.totals.passed, 103);

	// Guard against comparing a release commit against itself
	assert.equal(resolveBaseline(priorSummary, '1111111aaaaaaaa', { baselineTag: '2.11.0' }), null);

	// Fallback without baselineTag preserves commit-based behavior
	const baselineForNewCommit = resolveBaseline(priorSummary, '2222222bbbbbbbb');
	assert.equal(baselineForNewCommit.releaseTag, undefined);
	assert.equal(baselineForNewCommit.shortCommit, '1111111');
	assert.equal(resolveBaseline(priorSummary, '1111111aaaaaaaa'), null);
	const preservedFallback = resolveBaseline(
		{ ...commitBSummary, previous: baselineForNewCommit },
		'2222222bbbbbbbb'
	);
	assert.equal(preservedFallback.shortCommit, '1111111');

	assert.equal(resolveBaseline(null, '2222222'), null);
	assert.equal(resolveBaseline({}, '2222222'), null);
});

test('buildReport computes and renders release-relative deltas across multiple commits and reruns', () => {
	const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'miru-report-deltas-'));
	try {
		const unitDir = path.join(tmp, 'unit');
		const e2eJson = path.join(tmp, 'pw.json');
		const koverXml = path.join(tmp, 'kover.xml');
		const detektDir = path.join(tmp, 'detekt');
		fs.mkdirSync(unitDir, { recursive: true });
		fs.mkdirSync(detektDir, { recursive: true });

		// Release 2.11.0 run (commit A)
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
		buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			outDir: outDirA,
			commit: '1111111aaaaaaaa',
			generatedAt: '2026-12-19T12:00:00.000Z'
		});
		const prevSummaryPath = path.join(outDirA, 'summary.json');

		// Next run after 2.11.0 (commit B): +3 unit tests, +1 spec file, -1 e2e test, +3.0% line cov, -2.0% branch cov, -1 detekt issue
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
			previousSummary: prevSummaryPath,
			baselineTag: '2.11.0',
			outDir: outDirB,
			summaryMd: summaryMdB,
			pagesUrl: 'https://hononeko.github.io/miru/',
			commit: '2222222bbbbbbbb',
			generatedAt: '2026-12-20T12:00:00.000Z'
		});

		assert.equal(summaryB.previous.releaseTag, '2.11.0');
		assert.equal(summaryB.previous.shortCommit, '1111111');
		assert.equal(summaryB.deltas.totals.passed, 2);
		assert.equal(summaryB.deltas.totals.suites, 1);
		assert.equal(summaryB.deltas.suites['backend-unit'].passed, 3);
		assert.equal(summaryB.deltas.suites['backend-unit'].suitesCount, 1);
		assert.equal(summaryB.deltas.suites.e2e.passed, -1);
		assert.equal(summaryB.deltas.coverage.line.percent, 3);
		assert.equal(summaryB.deltas.coverage.branch.percent, -2);
		assert.equal(summaryB.deltas.coverage.packages, undefined);
		assert.equal(summaryB.deltas.scanTotals.findings, -1);
		assert.equal(summaryB.deltas.scans.detekt.findings, -1);

		const htmlB = fs.readFileSync(path.join(outDirB, 'index.html'), 'utf8');
		assert.match(
			htmlB,
			/vs <a href="https:\/\/github\.com\/hononeko\/miru\/releases\/tag\/2\.11\.0" title="Release 2\.11\.0 \(1111111\)">2\.11\.0<\/a>/
		);
		assert.match(htmlB, /1,234 <span class="delta delta-pos" title="\+3 vs 2\.11\.0">\(\+3\)<\/span>/);
		assert.match(htmlB, /29 <span class="delta delta-warn" title="-1 vs 2\.11\.0">\(-1\)<\/span>/);
		assert.match(htmlB, /93\.0%<\/strong> <span class="delta delta-pos" title="\+3\.0% vs 2\.11\.0">\(\+3\.0%\)<\/span>/);
		assert.match(htmlB, /78\.0%<\/strong> <span class="delta delta-neg" title="-2\.0% vs 2\.11\.0">\(-2\.0%\)<\/span>/);
		assert.match(htmlB, /0 <span class="delta delta-pos" title="-1 vs 2\.11\.0">\(-1\)<\/span>/);
		// Package breakdown stays delta-free
		assert.match(
			htmlB,
			/<tr data-pkg="app\.hononeko\.miru\.core">\s*<td><code>app\.hononeko\.miru\.core<\/code><\/td>\s*<td class="num">93\.0%<\/td>/
		);

		const mdB = fs.readFileSync(summaryMdB, 'utf8');
		assert.match(mdB, /\*\*Commit:\*\* `2222222` \(vs `2\.11\.0`\)/);
		assert.match(mdB, /\| Backend Unit \(Kotest\) \| 2 \(\+1\) \| 1,234 \(\+3\) \| 0 \| 0 \|/);
		assert.match(mdB, /\| E2E & Accessibility \(Playwright\) \| 1 \| 29 \(-1\) \| 0 \| 0 \|/);
		assert.match(mdB, /\| \*\*Total\*\* \| \*\*3\*\* \(\+1\) \| \*\*1,263\*\* \(\+2\) \| \*\*0\*\* \| \*\*0\*\* \|/);
		assert.match(mdB, /Line \*\*93\.0%\*\* \(\+3\.0%\)/);
		assert.match(mdB, /Branch \*\*78\.0%\*\* \(-2\.0%\)/);
		assert.match(mdB, /0 issues \(-1\)/);

		// Commit C (still under release 2.11.0) adds 5 more unit tests; deltas accumulate vs 2.11.0 (+8 total, not +5 vs commit B)
		fs.writeFileSync(
			path.join(unitDir, 'TEST-UnitExtra.xml'),
			'<testsuite name="UnitExtra" tests="7" skipped="0" failures="0" errors="0" time="0.3"/>'
		);
		const outDirC = path.join(tmp, 'site-c');
		const { summary: summaryC } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirB, 'summary.json'),
			baselineTag: '2.11.0',
			outDir: outDirC,
			commit: '3333333cccccccc',
			generatedAt: '2026-12-21T12:00:00.000Z'
		});
		assert.equal(summaryC.previous.releaseTag, '2.11.0');
		assert.equal(summaryC.previous.shortCommit, '1111111');
		assert.equal(summaryC.deltas.suites['backend-unit'].passed, 8);
		assert.equal(summaryC.deltas.totals.passed, 7);

		// Re-run on SAME commit C preserves delta vs 2.11.0
		const outDirC2 = path.join(tmp, 'site-c2');
		const { summary: summaryC2 } = buildReport({
			backendUnitDir: unitDir,
			e2eJson,
			koverXml,
			detektDir,
			previousSummary: path.join(outDirC, 'summary.json'),
			baselineTag: '2.11.0',
			outDir: outDirC2,
			commit: '3333333cccccccc',
			generatedAt: '2026-12-21T12:30:00.000Z'
		});
		assert.equal(summaryC2.previous.releaseTag, '2.11.0');
		assert.equal(summaryC2.previous.shortCommit, '1111111');
		assert.equal(summaryC2.deltas.suites['backend-unit'].passed, 8);

		// Malformed previousSummary degrades gracefully without throwing
		const badPrev = path.join(tmp, 'bad.json');
		fs.writeFileSync(badPrev, '{ not valid json');
		const outDirBad = path.join(tmp, 'site-bad');
		const { summary: summaryBad } = buildReport({
			backendUnitDir: unitDir,
			previousSummary: badPrev,
			baselineTag: '2.11.0',
			outDir: outDirBad,
			commit: '4444444dddddddd'
		});
		assert.equal(summaryBad.previous, null);
		assert.equal(summaryBad.deltas, null);
		assert.equal(computeDeltas(summaryBad, null), null);
	} finally {
		fs.rmSync(tmp, { recursive: true, force: true });
	}
});
