#!/usr/bin/env node
// Generates a static GitHub Pages quality dashboard, Shields.io badge JSONs,
// summary.json, and optional GitHub Step Summary Markdown from Miru's CI test
// and coverage outputs. Zero external dependencies (runs on Node 20+ or Bun).

import fs from 'node:fs';
import path from 'node:path';
import process from 'node:process';
import { fileURLToPath } from 'node:url';

function round1(value) {
	return Math.round(value * 10) / 10;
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
			testsMessage = `${formatNumber(failed)} failed / ${formatNumber(tests)}`;
		} else {
			testsColor = 'brightgreen';
			testsMessage = `${formatNumber(passed)} passing`;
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

	return {
		tests: {
			schemaVersion: 1,
			label: 'tests',
			message: testsMessage,
			color: testsColor
		},
		coverage: coverageBadge
	};
}

export function renderMarkdownSummary(summary, pagesUrl) {
	const lines = [];
	lines.push('### Published Quality & Test Report');
	lines.push('');
	if (pagesUrl) {
		lines.push(`- **Report:** ${pagesUrl}`);
	}
	if (summary.shortCommit) {
		lines.push(`- **Commit:** \`${summary.shortCommit}\``);
	}
	lines.push('');
	lines.push('| Suite | Specs | Passed | Skipped | Failed | Duration |');
	lines.push('| :--- | ---: | ---: | ---: | ---: | ---: |');
	for (const suite of summary.suites) {
		const passedLabel =
			suite.flaky && suite.flaky > 0
				? `${formatNumber(suite.passed)} (${suite.flaky} retried)`
				: formatNumber(suite.passed);
		lines.push(
			`| ${suite.label} | ${formatNumber(suite.suitesCount)} | ${passedLabel} | ${formatNumber(suite.skipped)} | ${formatNumber(suite.failed)} | ${formatDuration(suite.durationMs)} |`
		);
	}
	lines.push(
		`| **Total** | **${formatNumber(summary.totals.suites)}** | **${formatNumber(summary.totals.passed)}** | **${formatNumber(summary.totals.skipped)}** | **${formatNumber(summary.totals.failed)}** | — |`
	);

	if (summary.coverage) {
		const c = summary.coverage;
		lines.push('');
		lines.push(
			`**Backend Coverage (Kover):** Line **${c.line.percent.toFixed(1)}%** (${formatNumber(c.line.covered)}/${formatNumber(c.line.total)}) · ` +
				`Branch **${c.branch.percent.toFixed(1)}%** · ` +
				`Instruction **${c.instruction.percent.toFixed(1)}%** · ` +
				`Method **${c.method.percent.toFixed(1)}%**`
		);
	}

	return `${lines.join('\n')}\n`;
}

export function renderHtml(summary) {
	const repo = summary.repository || 'hononeko/miru';
	const repoUrl = `https://github.com/${repo}`;
	const commitUrl = summary.commit ? `${repoUrl}/commit/${summary.commit}` : repoUrl;
	const koverLink = summary.coverage?.reportPath ? `./${summary.coverage.reportPath}` : null;
	const e2eSuite = summary.suites.find((s) => s.id === 'e2e');
	const playwrightLink = e2eSuite?.reportPath ? `./${e2eSuite.reportPath}` : null;
	const allPassed = summary.totals.failed === 0 && summary.totals.tests > 0;
	const statusBadge = allPassed ? 'All checks passing' : `${formatNumber(summary.totals.failed)} failing`;
	const statusClass = allPassed ? 'status-ok' : 'status-fail';

	const suiteRows = summary.suites
		.map((s) => {
			const linkCell = s.reportPath
				? `<a class="inline-link" href="./${escapeHtml(s.reportPath)}">Open report &rarr;</a>`
				: '<span class="muted">Summary</span>';
			const passedExtra =
				s.flaky && s.flaky > 0 ? ` <span class="muted">(${formatNumber(s.flaky)} retried)</span>` : '';
			return `<tr>
				<td><strong>${escapeHtml(s.label)}</strong><div class="sub">${escapeHtml(s.description)}</div></td>
				<td class="num">${formatNumber(s.suitesCount)}</td>
				<td class="num ok">${formatNumber(s.passed)}${passedExtra}</td>
				<td class="num muted">${formatNumber(s.skipped)}</td>
				<td class="num ${s.failed > 0 ? 'fail' : 'muted'}">${formatNumber(s.failed)}</td>
				<td class="num muted">${escapeHtml(formatDuration(s.durationMs))}</td>
				<td class="num">${linkCell}</td>
			</tr>`;
		})
		.join('\n');

	const coverageSection = summary.coverage
		? (() => {
				const c = summary.coverage;
				const metrics = [
					{ name: 'Lines', data: c.line },
					{ name: 'Branches', data: c.branch },
					{ name: 'Instructions', data: c.instruction },
					{ name: 'Methods', data: c.method },
					{ name: 'Classes', data: c.class }
				];
				const metricCards = metrics
					.map(
						(m) => `<div class="cov-pill">
						<div class="cov-pill-head"><span>${escapeHtml(m.name)}</span><strong>${m.data.percent.toFixed(1)}%</strong></div>
						<div class="bar"><span style="width:${Math.min(100, Math.max(0, m.data.percent))}%"></span></div>
						<div class="sub">${formatNumber(m.data.covered)} / ${formatNumber(m.data.total)}</div>
					</div>`
					)
					.join('\n');

				const pkgRows = c.packages
					.map(
						(p) => `<tr>
						<td><code>${escapeHtml(p.name)}</code></td>
						<td class="num">${p.line.percent.toFixed(1)}%</td>
						<td class="num muted">${formatNumber(p.line.covered)} / ${formatNumber(p.line.total)}</td>
						<td class="num muted">${p.branch.percent.toFixed(1)}%</td>
						<td class="num muted">${p.method.percent.toFixed(1)}%</td>
					</tr>`
					)
					.join('\n');

				return `<section class="card">
					<div class="section-head">
						<div>
							<h2>Backend Coverage (Kover)</h2>
							<p class="sub">Merged unit-test coverage across all five Kotlin modules. PRs enforce &ge;80% changed-line coverage.</p>
						</div>
						${koverLink ? `<a class="btn" href="${escapeHtml(koverLink)}">Browse Kover HTML &rarr;</a>` : ''}
					</div>
					<div class="cov-grid">${metricCards}</div>
					${
						c.packages.length > 0
							? `<details class="pkg-details">
								<summary>Package breakdown (${formatNumber(c.packages.length)} packages)</summary>
								<div class="table-wrap">
									<table>
										<thead>
											<tr>
												<th>Package</th>
												<th class="num">Line %</th>
												<th class="num">Lines</th>
												<th class="num">Branch %</th>
												<th class="num">Method %</th>
											</tr>
										</thead>
										<tbody>${pkgRows}</tbody>
									</table>
								</div>
							</details>`
							: ''
					}
				</section>`;
			})()
		: '';

	return `<!doctype html>
<html lang="en">
<head>
	<meta charset="utf-8" />
	<meta name="viewport" content="width=device-width, initial-scale=1" />
	<title>Miru — Test &amp; Coverage Report</title>
	<meta name="description" content="Latest automated unit, PostgreSQL integration, frontend, Playwright E2E, Helm chart, and Kover coverage reports from Miru main." />
	<style>
		:root {
			color-scheme: light dark;
			--bg: #0b0e14;
			--surface: #121722;
			--surface-2: #182030;
			--border: rgba(255, 255, 255, 0.09);
			--text: #eef2f8;
			--muted: #93a1b7;
			--accent: #6ea8fe;
			--ok: #3dd68c;
			--fail: #ff6b6b;
			--radius: 12px;
		}
		@media (prefers-color-scheme: light) {
			:root {
				--bg: #f6f8fb;
				--surface: #ffffff;
				--surface-2: #f0f4f9;
				--border: rgba(15, 23, 42, 0.1);
				--text: #0f172a;
				--muted: #526075;
				--accent: #2563eb;
				--ok: #15803d;
				--fail: #dc2626;
			}
		}
		* { box-sizing: border-box; }
		body {
			margin: 0;
			font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, Inter, sans-serif;
			background: var(--bg);
			color: var(--text);
			line-height: 1.5;
		}
		.wrap { max-width: 1040px; margin: 0 auto; padding: 32px 20px 56px; }
		header {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: flex-start;
			gap: 16px;
			margin-bottom: 24px;
		}
		.brand { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
		h1 { margin: 0; font-size: 1.6rem; letter-spacing: -0.02em; }
		h2 { margin: 0; font-size: 1.1rem; letter-spacing: -0.01em; }
		.pill {
			display: inline-flex;
			align-items: center;
			gap: 6px;
			padding: 4px 10px;
			border-radius: 999px;
			font-size: 0.8rem;
			font-weight: 600;
			border: 1px solid var(--border);
		}
		.status-ok { color: var(--ok); background: color-mix(in srgb, var(--ok) 12%, transparent); border-color: color-mix(in srgb, var(--ok) 35%, transparent); }
		.status-fail { color: var(--fail); background: color-mix(in srgb, var(--fail) 12%, transparent); border-color: color-mix(in srgb, var(--fail) 35%, transparent); }
		.meta { color: var(--muted); font-size: 0.88rem; margin-top: 6px; display: flex; flex-wrap: wrap; gap: 12px; }
		.nav { display: flex; flex-wrap: wrap; gap: 8px; }
		a { color: var(--accent); text-decoration: none; }
		a:hover { text-decoration: underline; }
		.btn {
			display: inline-flex;
			align-items: center;
			gap: 6px;
			padding: 7px 12px;
			border-radius: 8px;
			font-size: 0.86rem;
			font-weight: 500;
			border: 1px solid var(--border);
			background: var(--surface);
			color: var(--text);
			text-decoration: none;
		}
		.btn:hover { background: var(--surface-2); text-decoration: none; }
		.kpi-grid {
			display: grid;
			grid-template-columns: repeat(auto-fit, minmax(200px, 1fr));
			gap: 14px;
			margin-bottom: 20px;
		}
		.kpi {
			background: var(--surface);
			border: 1px solid var(--border);
			border-radius: var(--radius);
			padding: 16px 18px;
		}
		.kpi-label { font-size: 0.8rem; color: var(--muted); text-transform: uppercase; letter-spacing: 0.04em; }
		.kpi-value { font-size: 1.85rem; font-weight: 700; font-variant-numeric: tabular-nums; margin-top: 4px; }
		.kpi-sub { font-size: 0.82rem; color: var(--muted); margin-top: 2px; }
		.card {
			background: var(--surface);
			border: 1px solid var(--border);
			border-radius: var(--radius);
			padding: 20px;
			margin-bottom: 20px;
		}
		.section-head {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			align-items: center;
			gap: 12px;
			margin-bottom: 14px;
		}
		.sub { color: var(--muted); font-size: 0.84rem; margin: 2px 0 0; }
		.table-wrap { overflow-x: auto; }
		table { width: 100%; border-collapse: collapse; font-size: 0.9rem; }
		th, td { padding: 10px 12px; border-bottom: 1px solid var(--border); text-align: left; vertical-align: top; }
		th { font-size: 0.78rem; text-transform: uppercase; letter-spacing: 0.04em; color: var(--muted); font-weight: 600; }
		tbody tr:last-child td { border-bottom: none; }
		tfoot td { border-top: 1px solid var(--border); border-bottom: none; font-weight: 600; }
		.num { text-align: right; font-variant-numeric: tabular-nums; white-space: nowrap; }
		.ok { color: var(--ok); }
		.fail { color: var(--fail); }
		.muted { color: var(--muted); }
		.inline-link { font-weight: 500; white-space: nowrap; }
		.cov-grid {
			display: grid;
			grid-template-columns: repeat(auto-fit, minmax(165px, 1fr));
			gap: 12px;
		}
		.cov-pill {
			background: var(--surface-2);
			border: 1px solid var(--border);
			border-radius: 10px;
			padding: 12px 14px;
		}
		.cov-pill-head { display: flex; justify-content: space-between; font-size: 0.88rem; margin-bottom: 8px; font-variant-numeric: tabular-nums; }
		.bar { height: 6px; background: var(--border); border-radius: 999px; overflow: hidden; margin-bottom: 6px; }
		.bar span { display: block; height: 100%; background: var(--ok); border-radius: 999px; }
		.pkg-details { margin-top: 16px; }
		.pkg-details summary { cursor: pointer; font-weight: 500; font-size: 0.9rem; color: var(--accent); padding: 4px 0; }
		.pkg-details .table-wrap { margin-top: 10px; }
		code { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; font-size: 0.84em; }
		footer {
			display: flex;
			flex-wrap: wrap;
			justify-content: space-between;
			gap: 12px;
			color: var(--muted);
			font-size: 0.82rem;
			margin-top: 24px;
		}
		.footer-links { display: flex; flex-wrap: wrap; gap: 14px; }
	</style>
</head>
<body>
	<div class="wrap">
		<header>
			<div>
				<div class="brand">
					<h1>Miru (&#x898B;&#x308B;) &middot; Quality Report</h1>
					<span class="pill ${statusClass}">${escapeHtml(statusBadge)}</span>
				</div>
				<div class="meta">
					<span>Branch: <code>main</code></span>
					${summary.shortCommit ? `<span>Commit: <a href="${escapeHtml(commitUrl)}"><code>${escapeHtml(summary.shortCommit)}</code></a></span>` : ''}
					${summary.runUrl ? `<span>Workflow: <a href="${escapeHtml(summary.runUrl)}">Main Validation</a></span>` : ''}
					<span>Updated: <time datetime="${escapeHtml(summary.generatedAt)}">${escapeHtml(summary.generatedAt.replace('T', ' ').replace(/\.\d+Z$/, ' UTC'))}</time></span>
				</div>
			</div>
			<nav class="nav" aria-label="External links">
				<a class="btn" href="${escapeHtml(repoUrl)}">GitHub</a>
				<a class="btn" href="https://hononeko.app/miru/">Website</a>
				${koverLink ? `<a class="btn" href="${escapeHtml(koverLink)}">Kover HTML</a>` : ''}
				${playwrightLink ? `<a class="btn" href="${escapeHtml(playwrightLink)}">Playwright HTML</a>` : ''}
			</nav>
		</header>

		<section class="kpi-grid" aria-label="Summary metrics">
			<div class="kpi">
				<div class="kpi-label">Automated Tests</div>
				<div class="kpi-value ${allPassed ? 'ok' : 'fail'}">${formatNumber(summary.totals.passed)}</div>
				<div class="kpi-sub">${formatNumber(summary.totals.tests)} total across ${summary.suites.length} suites</div>
			</div>
			<div class="kpi">
				<div class="kpi-label">Backend Line Coverage</div>
				<div class="kpi-value">${summary.coverage ? `${summary.coverage.line.percent.toFixed(1)}%` : '—'}</div>
				<div class="kpi-sub">${summary.coverage ? `${formatNumber(summary.coverage.line.covered)} / ${formatNumber(summary.coverage.line.total)} lines (Kover)` : 'Unavailable'}</div>
			</div>
			<div class="kpi">
				<div class="kpi-label">Backend Branch Coverage</div>
				<div class="kpi-value">${summary.coverage ? `${summary.coverage.branch.percent.toFixed(1)}%` : '—'}</div>
				<div class="kpi-sub">${summary.coverage ? `${formatNumber(summary.coverage.branch.covered)} / ${formatNumber(summary.coverage.branch.total)} branches` : 'Unavailable'}</div>
			</div>
			<div class="kpi">
				<div class="kpi-label">E2E &amp; Accessibility</div>
				<div class="kpi-value">${e2eSuite ? formatNumber(e2eSuite.passed) : '—'}</div>
				<div class="kpi-sub">${e2eSuite ? `${formatNumber(e2eSuite.suitesCount)} Playwright spec files` : 'Unavailable'}</div>
			</div>
		</section>

		<section class="card">
			<div class="section-head">
				<div>
					<h2>Test Suites</h2>
					<p class="sub">Collected from the latest full <code>main</code> CI run across backend, PostgreSQL Testcontainers, SvelteKit PWA, Playwright E2E, and Helm chart tests.</p>
				</div>
				${playwrightLink ? `<a class="btn" href="${escapeHtml(playwrightLink)}">Browse Playwright Report &rarr;</a>` : ''}
			</div>
			<div class="table-wrap">
				<table>
					<thead>
						<tr>
							<th>Suite</th>
							<th class="num">Files / Suites</th>
							<th class="num">Passed</th>
							<th class="num">Skipped</th>
							<th class="num">Failed</th>
							<th class="num">Duration</th>
							<th class="num">Details</th>
						</tr>
					</thead>
					<tbody>${suiteRows}</tbody>
					<tfoot>
						<tr>
							<td>Total</td>
							<td class="num">${formatNumber(summary.totals.suites)}</td>
							<td class="num ${allPassed ? 'ok' : ''}">${formatNumber(summary.totals.passed)}</td>
							<td class="num muted">${formatNumber(summary.totals.skipped)}</td>
							<td class="num ${summary.totals.failed > 0 ? 'fail' : 'muted'}">${formatNumber(summary.totals.failed)}</td>
							<td class="num muted">—</td>
							<td></td>
						</tr>
					</tfoot>
				</table>
			</div>
		</section>

		${coverageSection}

		<footer>
			<span>Published automatically from GitHub Actions on <code>main</code>.</span>
			<div class="footer-links">
				<a href="./summary.json">summary.json</a>
				<a href="./badges/tests.json">badges/tests.json</a>
				<a href="./badges/coverage.json">badges/coverage.json</a>
			</div>
		</footer>
	</div>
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

export function buildReport(options) {
	const outDir = options.outDir;
	fs.mkdirSync(path.join(outDir, 'badges'), { recursive: true });

	const koverCopied = copyDirIfExists(options.koverHtmlDir, path.join(outDir, 'kover'));
	const playwrightCopied = copyDirIfExists(options.e2eHtmlDir, path.join(outDir, 'playwright'));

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

	const summary = {
		schemaVersion: 1,
		generatedAt: options.generatedAt ?? new Date().toISOString(),
		repository,
		commit,
		shortCommit: commit ? commit.slice(0, 7) : '',
		runUrl,
		totals,
		suites,
		coverage
	};

	const badges = buildBadges(summary);

	fs.writeFileSync(path.join(outDir, '.nojekyll'), '');
	fs.writeFileSync(path.join(outDir, 'summary.json'), `${JSON.stringify(summary, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'badges', 'tests.json'), `${JSON.stringify(badges.tests, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'badges', 'coverage.json'), `${JSON.stringify(badges.coverage, null, 2)}\n`);
	fs.writeFileSync(path.join(outDir, 'index.html'), renderHtml(summary));

	if (options.summaryMd) {
		fs.appendFileSync(options.summaryMd, renderMarkdownSummary(summary, options.pagesUrl));
	}

	return { summary, badges };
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
	const { summary } = buildReport(options);
	console.log(
		`Generated quality report: ${summary.totals.passed}/${summary.totals.tests} tests across ${summary.suites.length} suites` +
			(summary.coverage ? `, ${summary.coverage.line.percent.toFixed(1)}% line coverage` : '')
	);
}
