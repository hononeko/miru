# Playback History Filtering

The Playback History log supports multi-select facet filters in the UI, `key:value` shorthand in the search bar, and repeated query parameters on `GET /api/v1/history`.

- [Multi-select facets](#multi-select-facets)
- [Search-bar shorthand](#search-bar-shorthand)
  - [Supported keys and aliases](#supported-keys-and-aliases)
  - [Partial matching and ambiguity](#partial-matching-and-ambiguity)
  - [Live filtering, promotion, and colon titles](#live-filtering-promotion-and-colon-titles)
- [HTTP API parameters](#http-api-parameters)

## Multi-select facets

Open **Filter** in the Playback Log toolbar to add one or more facet pills. Each pill lets you check multiple values:

- **Within a facet (`OR`):** selecting multiple values in one pill matches plays matching any of them (for example, `Decision: Direct Stream +1` matches both `direct_stream` and `transcode`). Hovering a multi-value pill shows all selected labels.
- **Across facets (`AND`):** distinct facets, the server selector, the time window, and the text search box `q` all combine with `AND`.

Available facets:

| Facet | Query parameter | Access | Notes |
| --- | --- | --- | --- |
| **User** | `userId` | Admin only | Hidden for `USER` accounts, which are scoped to their own linked media profiles. |
| **Media Type** | `mediaType` | All | UI offers `movie`, `episode`, `track`, and `live_tv`; `clip` is also accepted by the API and `type:` shorthand. |
| **Stream Decision** | `decision` | All | `direct_play`, `direct_stream`, `hw_transcode`, `sw_transcode`, `transcode`, `audio_transcode`. |
| **Transcode Cause** | `transcodeCause` | All | Canonical transcode root-cause codes (matches persisted causes and legacy rows). |
| **Player** | `player` | All | Normalized player display names seen on `/api/v1/stats/clients`. |
| **Platform** | `platform` | All | Normalized platform / OS names seen on `/api/v1/stats/clients`. |

**Decision and transcode-cause coupling:** selecting a video-only cause (`subtitle_burn_in`, `hdr_tone_mapping`, `resolution_or_bitrate`, `video_codec`) drops `direct_play` if active (and switches to `transcode` when no compatible decision remains). Removing decisions automatically clears causes that cannot occur under the remaining selection.

**How transcode root causes are derived:** Miru's `TranscodeCauseClassifier` records a primary cause and all contributing causes across the 9 codes above (also aggregated with HW vs. CPU splits, client attribution, affected formats, and automated takeaways on `GET /api/v1/stats/transcode-causes`). On **Jellyfin** and **Silo**, classification combines explicit server `TranscodeReasons` with source-vs-output stream inspection; on **Plex**, it deterministically diffs source vs. transcoded session telemetry (subtitle burn-in, HDR tone-mapping, resolution downscaling, codec changes, audio channel downmix, and container remuxing) rather than parsing Plex Media Server `MDE` log files.

**URL deep-links:** `/history` hydrates active pills from repeated URL query parameters on load, for example:

```text
/history?decision=direct_stream&decision=transcode&mediaType=movie&mediaType=episode
```

## Search-bar shorthand

You can type structured `key:value` tokens directly into the Playback History search input alongside free-text title queries:

```text
decision:direct_stream,transcode type:movie,episode player:"Apple TV" Dune
```

- **Comma-separated lists:** join multiple values for one key with commas (no spaces around commas), e.g. `is:remux,tc` or `player:"apple tv","Plex Web"`. Every value in the list must resolve for the token to apply.
- **Quoted values with spaces:** wrap values containing spaces in double quotes, e.g. `player:"Apple TV"` or `user:"Alice Smith"`. Tokens with unclosed quotes stay unpromoted.

### Supported keys and aliases

Keys are case-insensitive. Value aliases normalize case, spaces, and hyphens to underscores (`_`):

| Key | Aliases | Mapped parameter | Value aliases & resolution |
| --- | --- | --- | --- |
| `decision:` | `is:` | `decision` | `direct_play` (`directplay`, `direct`, `dp`), `direct_stream` (`directstream`, `remux`, `ds`), `hw_transcode` (`hwtranscode`, `hw`, `hardware`), `sw_transcode` (`swtranscode`, `sw`, `software`), `transcode` (`video_transcode`, `tc`), `audio_transcode` (`audiotranscode`, `audio`) |
| `type:` | `media:` | `mediaType` | `movie` (`movies`), `episode` (`episodes`, `tv`, `show`, `shows`), `track` (`tracks`, `music`), `clip` (`clips`), `live_tv` (`livetv`, `live`) |
| `cause:` | — | `transcodeCause` | `subtitle_burn_in` (`burn_in`, `burnin`, `subtitles`), `hdr_tone_mapping` (`hdr`, `tone_mapping`), `resolution_or_bitrate` (`resolution`, `bitrate`), `video_codec` (`video`), `audio_channels` (`channels`), `audio_codec` (`audio`), `subtitle_transcode`, `container_remux` (`remux`, `container`), `other` |
| `player:` | — | `player` | Matched against known players from `/api/v1/stats/clients`; falls back to the literal value (min 2 chars) if no known player matches. |
| `platform:` | — | `platform` | Matched against known platforms from `/api/v1/stats/clients`; falls back to the literal value (min 2 chars) if no known platform matches. |
| `user:` | — | `userId` | **Admin only.** Matches exact user ID, `username`, or `displayName`. Left as literal text for `USER` accounts. |

### Partial matching and ambiguity

When a value does not hit an exact alias, Miru resolves it against candidates in four tiers (case-insensitive):

1. **Exact match** (raw text, space-normalized phrase, or underscore-normalized key — wins even if another candidate shares the prefix, e.g. `platform:android` selects `Android` rather than `Android TV`).
2. **Unique full-string prefix** (minimum 2 characters, e.g. `decision:tr` → `transcode`, `user:ali` → `alice`).
3. **Unique word-start prefix** (minimum 2 characters, e.g. `user:smith` → `Alice Smith`, `player:apple` → `Plex for Apple TV`).
4. **Unique substring** (minimum 2 characters, e.g. `player:fuse` → `Infuse`, `platform:tv` → `tvOS`).

Values shorter than **2 characters** do not trigger partial matching. If more than one candidate matches at the winning tier (for example `platform:and`, `player:plex`, `cause:sub`, or `decision:direct_`), the token is treated as **ambiguous** and left unpromoted instead of guessing.

### Live filtering, promotion, and colon titles

- **Live filtering cooldown (`500 ms`):** pausing for `500 ms` without pressing Space or Enter evaluates unambiguous `>= 2`-character tokens and updates the log immediately **without mutating the search input** so you can keep typing. Incomplete or ambiguous trailing recognized tokens (such as `decision:`, `decision:d`, `decision:di`, or `player:pl`) are held out of the literal `q` query while you finish typing.
- **Pill promotion (`Space` / `Enter`):** typing whitespace after a resolved token or pressing **Enter** strips the shorthand token from the search input, adds the resolved values to the corresponding facet pills, and keeps any remaining title text in the search box.
- **Impossible closed-set values:** for closed-set facets (`decision:`, `type:`, `cause:`, and `user:` once users are loaded), a value of 2 or more characters that cannot match any known option (such as `user:nobody` or `decision:bogus`) suppresses the query and shows **0 plays** in live mode instead of returning unfiltered results.
- **Titles containing colons:** unrecognized prefixes (such as `Star Wars: Episode IV`, `2001: A Space Odyssey`, `Mission: Impossible`, or `Spider-Man: No Way Home`) and leading-quoted phrases (`"decision: transcode"`) are never treated as shorthand and pass straight through to `q`.

## HTTP API parameters

`GET /api/v1/history` accepts repeated `style: form` (`explode: true`) query parameters for all six multi-select facets, remaining 100% compatible with single-value requests:

```text
GET /api/v1/history?decision=direct_stream&decision=transcode&mediaType=movie&player=Apple%20TV&q=Dune
```

- **Repeatable parameters:** `userId`, `mediaType`, `decision`, `transcodeCause`, `player`, `platform`.
- **Per-facet limit:** at most **50** values per parameter. Exceeding 50 values returns `400 Bad Request` (`application/problem+json`).
- **Evaluation semantics:** values repeated for the same parameter are combined with `OR`; different parameters (`serverId`, `libraryId`, `userId`, `mediaType`, `decision`, `transcodeCause`, `player`, `platform`, `from`, `to`, `q`) are combined with `AND`.
- **`userId` resolution & RBAC:** accepts either a canonical Miru `accountId` or a media-server `users.id` and expands linked accounts across all linked profiles. Non-admin `USER` callers are restricted to their own linked profiles and receive `403 Forbidden` if requesting another user.
- **`player` & `platform` matching:** deduplicated and matched case-insensitively against normalized player and platform names.

See [`miru-api/src/main/resources/openapi/openapi.yaml`](../miru-api/src/main/resources/openapi/openapi.yaml) (`listPlaybackHistory`) for the full request and response schema.
