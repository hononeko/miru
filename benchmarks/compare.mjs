import { readFileSync, writeFileSync } from 'node:fs';

function fmtNum(val, decimals = 2) {
	if (val == null || !Number.isFinite(val)) return '—';
	return Number(val).toLocaleString('en-US', {
		minimumFractionDigits: decimals,
		maximumFractionDigits: decimals
	});
}

function fmtMs(val) {
	if (val == null || !Number.isFinite(val)) return '—';
	if (val >= 1000) return `${fmtNum(val / 1000, 2)} s`;
	return `${fmtNum(val, 2)} ms`;
}

function fmtKiB(bytes) {
	if (bytes == null || !Number.isFinite(bytes)) return '—';
	return `${fmtNum(bytes / 1024, 1)} KiB`;
}

function fmtMiB(val) {
	if (val == null || !Number.isFinite(val)) return '—';
	return `${fmtNum(val, 1)} MiB`;
}

function fmtRps(val) {
	if (val == null || !Number.isFinite(val)) return '—';
	return `${fmtNum(val, 1)} req/s`;
}

function fmtP50P95P99(scenario) {
	if (!scenario?.latencyMs) return '—';
	const l = scenario.latencyMs;
	return `${fmtNum(l.p50)} / ${fmtNum(l.p95)} / ${fmtNum(l.p99)} ms`;
}

function fmtWire(scenario) {
	if (!scenario || scenario.avgWireBytes == null) return '—';
	const kb = scenario.avgWireBytes / 1024;
	const sizeStr = kb >= 1 ? `${fmtNum(kb, 1)} KiB` : `${scenario.avgWireBytes} B`;
	const enc = scenario.contentEncoding && scenario.contentEncoding !== 'identity' ? ` (${scenario.contentEncoding})` : '';
	return `${sizeStr}${enc}`;
}

function mdTable(headers, rows) {
	const align = headers.map((_, i) => (i === 0 ? ':---' : ':---:'));
	return [
		`| ${headers.join(' | ')} |`,
		`| ${align.join(' | ')} |`,
		...rows.map((r) => `| ${r.join(' | ')} |`)
	].join('\n');
}

export function renderComparisonMarkdown(results) {
	const env = results.environment ?? {};
	const imgs = results.images ?? {};
	const res = results.resources ?? {};
	const ql = results.queryLatency ?? {};
	const rt = results.realtimeApiMs ?? {};
	const fe = results.frontend ?? {};
	const cs = results.coldStartMs ?? {};
	const imp = results.importBenchmark ?? {};

	const lines = [];
	lines.push('# Performance Benchmark Comparison: Miru vs. Tautulli vs. Tracearr');
	lines.push('');
	lines.push(
		`Generated \`${results.generatedAt ?? 'unknown'}\` on **${env.cpuModel ?? 'unknown CPU'}** (${env.cpuCores ?? '?'} CPUs, ${env.totalRamGiB ?? '?'} GiB RAM, ${env.dockerVersion ?? 'Docker'}), \`${env.dataset?.totalPlays?.toLocaleString('en-US') ?? '10,000'}\`-play dataset, app container limits \`${env.containerLimits?.cpus ?? 2} vCPU / ${env.containerLimits?.memoryMib ?? 512} MiB RAM\`.`
	);
	lines.push('');

	// 1. Images & Resources
	lines.push('## 1. Image Footprint & Resource Usage');
	lines.push('');
	const miruComp = imgs.miru?.compressedMiB;
	const miruUncomp = imgs.miru?.uncompressedMiB;
	const pgComp = imgs.miruPg?.compressedMiB;
	const pgUncomp = imgs.miruPg?.uncompressedMiB;
	const miruPgStackComp = miruComp != null && pgComp != null ? miruComp + pgComp : null;
	const miruPgStackUncomp = miruUncomp != null && pgUncomp != null ? miruUncomp + pgUncomp : null;

	const idle = res.idle30s ?? {};
	const active = res.active3Streams30s ?? {};
	const idleStacks = res.idle30sStacks ?? {};
	const activeStacks = res.active3Streams30sStacks ?? {};

	lines.push(
		mdTable(
			['Metric', 'Miru (SQLite)', 'Miru (PostgreSQL 17)', 'Tautulli (SQLite)', 'Tracearr (TimescaleDB + Redis)'],
			[
				[
					'**App image (compressed / unpacked)**',
					`${fmtMiB(miruComp)} / ${fmtMiB(miruUncomp)}`,
					`${fmtMiB(miruComp)} / ${fmtMiB(miruUncomp)}`,
					`${fmtMiB(imgs.tautulli?.compressedMiB)} / ${fmtMiB(imgs.tautulli?.uncompressedMiB)}`,
					`${fmtMiB(imgs.tracearr?.compressedMiB)} / ${fmtMiB(imgs.tracearr?.uncompressedMiB)}`
				],
				[
					'**Full stack image (compressed / unpacked)**',
					`${fmtMiB(miruComp)} / ${fmtMiB(miruUncomp)}`,
					`${fmtMiB(miruPgStackComp)} / ${fmtMiB(miruPgStackUncomp)}`,
					`${fmtMiB(imgs.tautulli?.compressedMiB)} / ${fmtMiB(imgs.tautulli?.uncompressedMiB)}`,
					`${fmtMiB(imgs.tracearr?.stackCompressedMiB)} / ${fmtMiB(imgs.tracearr?.stackUncompressedMiB)}`
				],
				[
					'**Idle working set — app (median)**',
					fmtMiB(idle['miru-sqlite']?.workingSetMib?.median),
					fmtMiB(idle['miru-pg']?.workingSetMib?.median),
					fmtMiB(idle['tautulli-bench']?.workingSetMib?.median),
					fmtMiB(idle['tracearr-bench']?.workingSetMib?.median)
				],
				[
					'**Idle working set — full stack (median)**',
					fmtMiB(idle['miru-sqlite']?.workingSetMib?.median),
					fmtMiB(idleStacks.miruPg?.workingSetMibMedian),
					fmtMiB(idle['tautulli-bench']?.workingSetMib?.median),
					fmtMiB(idleStacks.tracearr?.workingSetMibMedian)
				],
				[
					'**Idle anon RSS — app / full stack**',
					fmtMiB(idle['miru-sqlite']?.anonRssMib?.median),
					`${fmtMiB(idle['miru-pg']?.anonRssMib?.median)} / ${fmtMiB(idleStacks.miruPg?.anonRssMibMedian)}`,
					fmtMiB(idle['tautulli-bench']?.anonRssMib?.median),
					`${fmtMiB(idle['tracearr-bench']?.anonRssMib?.median)} / ${fmtMiB(idleStacks.tracearr?.anonRssMibMedian)}`
				],
				[
					'**Idle CPU % — app (median / mean)**',
					`${fmtNum(idle['miru-sqlite']?.cpuPct?.median)}% / ${fmtNum(idle['miru-sqlite']?.cpuPct?.mean)}%`,
					`${fmtNum(idle['miru-pg']?.cpuPct?.median)}% / ${fmtNum(idle['miru-pg']?.cpuPct?.mean)}%`,
					`${fmtNum(idle['tautulli-bench']?.cpuPct?.median)}% / ${fmtNum(idle['tautulli-bench']?.cpuPct?.mean)}%`,
					`${fmtNum(idle['tracearr-bench']?.cpuPct?.median)}% / ${fmtNum(idle['tracearr-bench']?.cpuPct?.mean)}%`
				],
				[
					'**Active 3-stream working set — app / stack**',
					fmtMiB(active['miru-sqlite']?.workingSetMib?.median),
					`${fmtMiB(active['miru-pg']?.workingSetMib?.median)} / ${fmtMiB(activeStacks.miruPg?.workingSetMibMedian)}`,
					fmtMiB(active['tautulli-bench']?.workingSetMib?.median),
					`${fmtMiB(active['tracearr-bench']?.workingSetMib?.median)} / ${fmtMiB(activeStacks.tracearr?.workingSetMibMedian)}`
				],
				[
					'**Active 3-stream CPU % — app (median / mean)**',
					`${fmtNum(active['miru-sqlite']?.cpuPct?.median)}% / ${fmtNum(active['miru-sqlite']?.cpuPct?.mean)}%`,
					`${fmtNum(active['miru-pg']?.cpuPct?.median)}% / ${fmtNum(active['miru-pg']?.cpuPct?.mean)}%`,
					`${fmtNum(active['tautulli-bench']?.cpuPct?.median)}% / ${fmtNum(active['tautulli-bench']?.cpuPct?.mean)}%`,
					`${fmtNum(active['tracearr-bench']?.cpuPct?.median)}% / ${fmtNum(active['tracearr-bench']?.cpuPct?.mean)}%`
				]
			]
		)
	);
	lines.push('');

	// 2. Startup & Import
	lines.push('## 2. Cold Startup & 10k-Play Tautulli Import');
	lines.push('');
	lines.push(
		mdTable(
			['Metric', 'Miru (SQLite)', 'Miru (PostgreSQL 17)', 'Tautulli (SQLite)', 'Tracearr (App + warm DB/Redis)'],
			[
				[
					'**Cold start — 10k DB (median)**',
					fmtMs(cs.miruSqlite10k?.median),
					fmtMs(cs.miruPostgres10k?.median),
					fmtMs(cs.tautulliSqlite10k?.median),
					fmtMs(cs.tracearrApp10k?.median)
				],
				[
					'**Cold start — empty DB (median)**',
					fmtMs(cs.miruSqliteEmpty?.median),
					'—',
					'—',
					'—'
				],
				[
					'**10k-play Tautulli import**',
					fmtMs(imp.sqlite?.elapsedMs),
					fmtMs(imp.postgres?.elapsedMs),
					'— *(source DB)*',
					fmtMs(imp.tracearr?.elapsedMs)
				]
			]
		)
	);
	lines.push('');

	// 3. Real-Time Responsiveness
	lines.push('## 3. Real-Time Responsiveness (Plex Notification → Backend & Browser DOM)');
	lines.push('');
	lines.push(
		mdTable(
			['Stage & Event (median)', 'Miru (WS → SSE)', 'Tautulli (WS → 10s Poll)', 'Tracearr (SSE → Socket.io)'],
			[
				['**Backend — `start`**', fmtMs(rt.miruSse?.startMs?.median), fmtMs(rt.tautulliBackendWs?.startMs?.median), fmtMs(rt.tracearrWs?.startMs?.median)],
				['**Backend — `pause`**', fmtMs(rt.miruSse?.pauseMs?.median), fmtMs(rt.tautulliBackendWs?.pauseMs?.median), fmtMs(rt.tracearrWs?.pauseMs?.median)],
				['**Backend — `stop`**', fmtMs(rt.miruSse?.stopMs?.median), fmtMs(rt.tautulliBackendWs?.stopMs?.median), fmtMs(rt.tracearrWs?.stopMs?.median)],
				['**Browser DOM — `start`**', fmtMs(fe.miruDomLatency?.startMs?.median), fmtMs(fe.tautulliDomLatency?.startMs?.median), fmtMs(fe.tracearrDomLatency?.startMs?.median)],
				['**Browser DOM — `pause`**', fmtMs(fe.miruDomLatency?.pauseMs?.median), fmtMs(fe.tautulliDomLatency?.pauseMs?.median), fmtMs(fe.tracearrDomLatency?.pauseMs?.median)],
				['**Browser DOM — `stop`**', fmtMs(fe.miruDomLatency?.stopMs?.median), fmtMs(fe.tautulliDomLatency?.stopMs?.median), fmtMs(fe.tracearrDomLatency?.stopMs?.median)]
			]
		)
	);
	lines.push('');

	// 4. Query Latency — Uncached & Single-Client (c=1)
	lines.push('## 4. Query & API Latency');
	lines.push('');
	lines.push('### Uncached / Cold DB Computation (`c = 1`)');
	lines.push('');
	lines.push(
		mdTable(
			['Workload (p50 / p95 / p99)', 'Miru SQLite', 'Miru PostgreSQL', 'Tautulli SQLite', 'Tracearr (TimescaleDB)'],
			[
				['**History p.1 (50 rows)**', fmtP50P95P99(ql.miru_sqlite_history_c1), fmtP50P95P99(ql.miru_pg_history_c1), fmtP50P95P99(ql.tautulli_history_c1), fmtP50P95P99(ql.tracearr_history_c1)],
				['**History deep p.20 (offset 950 / cursor)**', fmtP50P95P99(ql.miru_sqlite_history_deep_c1), fmtP50P95P99(ql.miru_pg_history_deep_c1), fmtP50P95P99(ql.tautulli_history_deep_c1), fmtP50P95P99(ql.tracearr_history_deep_c1)],
				['**History filtered (movies + search)**', fmtP50P95P99(ql.miru_sqlite_history_filtered_c1), fmtP50P95P99(ql.miru_pg_history_filtered_c1), fmtP50P95P99(ql.tautulli_history_filtered_c1), fmtP50P95P99(ql.tracearr_history_filtered_c1)],
				['**30d overview stats (uncached)**', fmtP50P95P99(ql.miru_sqlite_stats_30d_uncached_c1), fmtP50P95P99(ql.miru_pg_stats_30d_uncached_c1), fmtP50P95P99(ql.tautulli_home_stats_30d_c1), `${fmtP50P95P99(ql.tracearr_stats_30d_top_content_c1)} *(top)* / ${fmtP50P95P99(ql.tracearr_stats_30d_plays_c1)} *(plays)*`],
				['**All-time overview stats (uncached)**', fmtP50P95P99(ql.miru_sqlite_stats_all_uncached_c1), fmtP50P95P99(ql.miru_pg_stats_all_uncached_c1), fmtP50P95P99(ql.tautulli_home_stats_all_c1), `${fmtP50P95P99(ql.tracearr_stats_all_top_content_c1)} *(top)* / ${fmtP50P95P99(ql.tracearr_stats_all_plays_c1)} *(plays)*`],
				['**User stats (uncached)**', fmtP50P95P99(ql.miru_sqlite_user_stats_uncached_c1), fmtP50P95P99(ql.miru_pg_user_stats_uncached_c1), `${fmtP50P95P99(ql.tautulli_user_watch_stats_c1)} *(watch)*`, fmtP50P95P99(ql.tracearr_user_stats_c1)],
				['**Dashboard summary (Redis miss)**', '—', '—', '—', fmtP50P95P99(ql.tracearr_stats_dashboard_uncached_c1)],
				['**Artwork proxy — cache miss (20 items)**', fmtP50P95P99(ql.miru_artwork_miss_c1), '—', fmtP50P95P99(ql.tautulli_artwork_miss_c1), fmtP50P95P99(ql.tracearr_artwork_miss_c1)]
			]
		)
	);
	lines.push('');

	lines.push('### Warm / Repeated Load (`c = 10` — p50 / p99 & req/s)');
	lines.push('');
	const fmtC10 = (s) => (s?.latencyMs ? `${fmtNum(s.latencyMs.p50)} / ${fmtNum(s.latencyMs.p99)} ms (${fmtRps(s.rps)})` : '—');
	lines.push(
		mdTable(
			['Workload (`c = 10`)', 'Miru SQLite', 'Miru PostgreSQL', 'Tautulli SQLite', 'Tracearr'],
			[
				['**History p.1 (50 rows)**', fmtC10(ql.miru_sqlite_history_c10), fmtC10(ql.miru_pg_history_c10), fmtC10(ql.tautulli_history_c10), fmtC10(ql.tracearr_history_c10)],
				['**History deep p.20**', fmtC10(ql.miru_sqlite_history_deep_c10), fmtC10(ql.miru_pg_history_deep_c10), fmtC10(ql.tautulli_history_deep_c10), fmtC10(ql.tracearr_history_deep_c10)],
				['**History filtered**', fmtC10(ql.miru_sqlite_history_filtered_c10), fmtC10(ql.miru_pg_history_filtered_c10), fmtC10(ql.tautulli_history_filtered_c10), fmtC10(ql.tracearr_history_filtered_c10)],
				['**30d stats**', fmtC10(ql.miru_sqlite_stats_30d_c10), fmtC10(ql.miru_pg_stats_30d_c10), fmtC10(ql.tautulli_home_stats_30d_c10), `${fmtC10(ql.tracearr_stats_30d_top_content_c10)} *(top)*`],
				['**All-time stats**', fmtC10(ql.miru_sqlite_stats_all_c10), fmtC10(ql.miru_pg_stats_all_c10), fmtC10(ql.tautulli_home_stats_all_c10), `${fmtC10(ql.tracearr_stats_all_top_content_c10)} *(top)*`],
				['**User stats**', fmtC10(ql.miru_sqlite_user_stats_c10), fmtC10(ql.miru_pg_user_stats_c10), `${fmtC10(ql.tautulli_user_watch_stats_c10)} *(watch)*`, fmtC10(ql.tracearr_user_stats_c10)],
				['**Dashboard summary (Redis hit)**', '—', '—', '—', fmtC10(ql.tracearr_stats_dashboard_c10)],
				['**Artwork proxy — cache hit**', fmtC10(ql.miru_artwork_hit_c10), '—', fmtC10(ql.tautulli_artwork_hit_c10), fmtC10(ql.tracearr_artwork_hit_c10)]
			]
		)
	);
	lines.push('');

	lines.push('### Wire Payload Sizes (`c = 1` avg wire bytes)');
	lines.push('');
	lines.push(
		mdTable(
			['Workload', 'Miru SQLite', 'Tautulli', 'Tracearr'],
			[
				['**History p.1 (50 rows)**', fmtWire(ql.miru_sqlite_history_c1), fmtWire(ql.tautulli_history_c1), fmtWire(ql.tracearr_history_c1)],
				['**30d stats**', fmtWire(ql.miru_sqlite_stats_30d_c1), fmtWire(ql.tautulli_home_stats_30d_c1), fmtWire(ql.tracearr_stats_30d_top_content_c1)],
				['**All-time stats**', fmtWire(ql.miru_sqlite_stats_all_c1), fmtWire(ql.tautulli_home_stats_all_c1), fmtWire(ql.tracearr_stats_all_top_content_c1)],
				['**User stats**', fmtWire(ql.miru_sqlite_user_stats_c1), fmtWire(ql.tautulli_user_watch_stats_c1), fmtWire(ql.tracearr_user_stats_c1)],
				['**Artwork cache hit**', fmtWire(ql.miru_artwork_hit_c1), fmtWire(ql.tautulli_artwork_hit_c1), fmtWire(ql.tracearr_artwork_hit_c1)]
			]
		)
	);
	lines.push('');

	// 5. Frontend
	lines.push('## 5. Frontend Load & 30s Live Update Overhead');
	lines.push('');
	const fmtLive = (m) => {
		if (!m) return '—';
		if (m.wsFramesReceived > 0) {
			return `${m.requests} HTTP + ${m.wsFramesReceived} WS frames / ${fmtKiB(m.bytesReceived)}`;
		}
		return `${m.requests} reqs / ${fmtKiB(m.bytesReceived)}`;
	};
	lines.push(
		mdTable(
			['Metric (median)', 'Miru (Svelte 5 SPA)', 'Tautulli (Mako / jQuery)', 'Tracearr (React SPA)'],
			[
				[
					'**Static bundle (JS + CSS gzipped)**',
					fe.miruStaticBundle ? `${fmtKiB(fe.miruStaticBundle.jsGzip)} JS + ${fmtKiB(fe.miruStaticBundle.cssGzip)} CSS` : '—',
					'*Server-rendered*',
					fe.tracearrStaticBundle ? `${fmtKiB(fe.tracearrStaticBundle.jsGzip)} JS + ${fmtKiB(fe.tracearrStaticBundle.cssGzip)} CSS` : '—'
				],
				['**Cold load requests**', fmtNum(fe.miruColdLoad?.requestCount?.median, 0), fmtNum(fe.tautulliColdLoad?.requestCount?.median, 0), fmtNum(fe.tracearrColdLoad?.requestCount?.median, 0)],
				['**Cold load wire transfer**', fmtKiB(fe.miruColdLoad?.transferBytes?.median), fmtKiB(fe.tautulliColdLoad?.transferBytes?.median), fmtKiB(fe.tracearrColdLoad?.transferBytes?.median)],
				['**Script wire transfer**', fmtKiB(fe.miruColdLoad?.scriptTransferBytes?.median), fmtKiB(fe.tautulliColdLoad?.scriptTransferBytes?.median), fmtKiB(fe.tracearrColdLoad?.scriptTransferBytes?.median)],
				['**DOMContentLoaded**', fmtMs(fe.miruColdLoad?.domContentLoadedMs?.median), fmtMs(fe.tautulliColdLoad?.domContentLoadedMs?.median), fmtMs(fe.tracearrColdLoad?.domContentLoadedMs?.median)],
				['**First Contentful Paint (FCP)**', fmtMs(fe.miruColdLoad?.fcpMs?.median), fmtMs(fe.tautulliColdLoad?.fcpMs?.median), fmtMs(fe.tracearrColdLoad?.fcpMs?.median)],
				['**Largest Contentful Paint (LCP)**', fmtMs(fe.miruColdLoad?.lcpMs?.median), fmtMs(fe.tautulliColdLoad?.lcpMs?.median), fmtMs(fe.tracearrColdLoad?.lcpMs?.median)],
				['**30s live overhead (3 streams)**', fmtLive(fe.miruLiveOverhead30s), fmtLive(fe.tautulliLiveOverhead30s), fmtLive(fe.tracearrLiveOverhead30s)]
			]
		)
	);
	lines.push('');

	return lines.join('\n');
}

function pctDelta(baseVal, curVal, lowerIsBetter = true) {
	if (baseVal == null || curVal == null || baseVal === 0) return '—';
	const pct = ((curVal - baseVal) / Math.abs(baseVal)) * 100;
	const sign = pct > 0 ? '+' : '';
	const improved = lowerIsBetter ? pct < -3 : pct > 3;
	const regressed = lowerIsBetter ? pct > 5 : pct < -5;
	const marker = improved ? ' (faster/better)' : regressed ? ' (REGRESSION)' : '';
	return `${sign}${pct.toFixed(1)}%${marker}`;
}

export function renderDiffMarkdown(base, cur, baseLabel = 'Baseline', curLabel = 'Current') {
	const lines = [];
	lines.push(`# Benchmark Diff: ${baseLabel} → ${curLabel}`);
	lines.push('');
	lines.push(`- **${baseLabel}:** \`${base.generatedAt ?? '?'}\` (Miru \`${base.images?.miru?.gitSha ?? '?'}\`)`);
	lines.push(`- **${curLabel}:** \`${cur.generatedAt ?? '?'}\` (Miru \`${cur.images?.miru?.gitSha ?? '?'}\`)`);
	lines.push('');

	const rows = [];
	const allQueryKeys = new Set([
		...Object.keys(base.queryLatency ?? {}),
		...Object.keys(cur.queryLatency ?? {})
	]);
	for (const key of [...allQueryKeys].sort()) {
		const b = base.queryLatency?.[key];
		const c = cur.queryLatency?.[key];
		if (!b?.latencyMs || !c?.latencyMs) continue;
		rows.push([
			`\`${key}\``,
			`${fmtNum(b.latencyMs.p50)} ms`,
			`${fmtNum(c.latencyMs.p50)} ms`,
			pctDelta(b.latencyMs.p50, c.latencyMs.p50, true),
			`${fmtNum(b.rps, 1)} → ${fmtNum(c.rps, 1)} req/s`
		]);
	}

	if (rows.length > 0) {
		lines.push('## Query Latency p50 Diff');
		lines.push('');
		lines.push(mdTable(['Scenario', `${baseLabel} p50`, `${curLabel} p50`, 'Delta', 'Throughput'], rows));
		lines.push('');
	}

	const coldRows = [];
	for (const key of new Set([...Object.keys(base.coldStartMs ?? {}), ...Object.keys(cur.coldStartMs ?? {})])) {
		const b = base.coldStartMs?.[key]?.median;
		const c = cur.coldStartMs?.[key]?.median;
		if (b == null || c == null) continue;
		coldRows.push([`\`${key}\``, fmtMs(b), fmtMs(c), pctDelta(b, c, true)]);
	}
	if (coldRows.length > 0) {
		lines.push('## Cold Start Median Diff');
		lines.push('');
		lines.push(mdTable(['Target', baseLabel, curLabel, 'Delta'], coldRows));
		lines.push('');
	}

	const feRows = [];
	for (const target of ['miru', 'tautulli', 'tracearr']) {
		const b = base.frontend?.[`${target}ColdLoad`];
		const c = cur.frontend?.[`${target}ColdLoad`];
		if (!b || !c) continue;
		feRows.push([`${target} LCP`, fmtMs(b.lcpMs?.median), fmtMs(c.lcpMs?.median), pctDelta(b.lcpMs?.median, c.lcpMs?.median, true)]);
		feRows.push([`${target} wire transfer`, fmtKiB(b.transferBytes?.median), fmtKiB(c.transferBytes?.median), pctDelta(b.transferBytes?.median, c.transferBytes?.median, true)]);
	}
	if (feRows.length > 0) {
		lines.push('## Frontend Cold Load Diff');
		lines.push('');
		lines.push(mdTable(['Metric', baseLabel, curLabel, 'Delta'], feRows));
		lines.push('');
	}

	return lines.join('\n');
}

function cliMain() {
	const args = process.argv.slice(2);
	if (args.length === 0 || args.includes('--help') || args.includes('-h')) {
		console.log(`Miru Benchmark Report & Diff CLI

Usage:
  bun benchmarks/compare.mjs <results.json> [--markdown <out.md>]
  bun benchmarks/compare.mjs --diff <baseline.json> <current.json> [--markdown <out.md>]
`);
		process.exit(0);
	}

	let outMd = null;
	const filtered = [];
	for (let i = 0; i < args.length; i++) {
		if (args[i] === '--markdown' && i + 1 < args.length) {
			outMd = args[++i];
		} else if (args[i].startsWith('--markdown=')) {
			outMd = args[i].slice('--markdown='.length);
		} else {
			filtered.push(args[i]);
		}
	}

	let md;
	if (filtered[0] === '--diff') {
		if (filtered.length < 3) {
			throw new Error('Usage: bun benchmarks/compare.mjs --diff <baseline.json> <current.json>');
		}
		const base = JSON.parse(readFileSync(filtered[1], 'utf8'));
		const cur = JSON.parse(readFileSync(filtered[2], 'utf8'));
		md = renderDiffMarkdown(base, cur, filtered[1], filtered[2]);
	} else {
		const data = JSON.parse(readFileSync(filtered[0], 'utf8'));
		md = renderComparisonMarkdown(data);
	}

	if (outMd) {
		writeFileSync(outMd, md, 'utf8');
		console.log(`Wrote Markdown report to ${outMd}`);
	} else {
		console.log(md);
	}
}

if (import.meta.main) {
	cliMain();
}
