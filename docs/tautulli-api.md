# Tautulli API

Miru can answer the part of [Tautulli's API](https://docs.tautulli.com/extending-tautulli/api-reference) that [Kometa](https://kometa.wiki), [Seerr](https://docs.seerr.dev), Maintainerr, [Homepage](https://gethomepage.dev), [Homarr](https://homarr.dev), and [Home Assistant](https://www.home-assistant.io/integrations/tautulli/) use, so that they can read from Miru instead of Tautulli. It is off by default.

> [!TIP]
> Building a new integration, dashboard, or multi-server tool (Plex, Jellyfin, Silo, and future providers)? Use Miru's native `/api/v1` REST & SSE API instead — see [`docs/integrating.md`](integrating.md) for recipes, SSE/webhook examples, and a full Tautulli → `/api/v1` cheat sheet.

- [Setup](#setup)
  - [Kometa](#kometa)
  - [Seerr](#seerr)
  - [Maintainerr](#maintainerr)
  - [Homepage](#homepage)
  - [Homarr](#homarr)
  - [Home Assistant](#home-assistant)
- [Commands](#commands)
- [Differences from Tautulli](#differences-from-tautulli)

## Setup

> [!IMPORTANT]
> **Upgrading from Miru 1.x?** Bare `/api/v2` was removed in Miru 2.0. Update every client (Kometa, Seerr, Maintainerr, Homepage, Homarr, Home Assistant) and any reverse-proxy bypass rules to use each Plex server's `/tautulli/<slug>` base path — see [`docs/upgrading/2.0.md`](upgrading/2.0.md#1-tautulli-compatibility-api-kometa-seerr-maintainerr-homepage-homarr-home-assistant).

1. Set `ENABLE_TAUTULLI_COMPAT_API=true` and restart Miru.
2. Create an API key with the role `ADMIN` on the Admin page. Keys with the role `USER` are refused, because tools take the answers to be about everyone.
3. Find each Plex server's persistent **slug** (e.g. `plex-main`) and copyable base path (`/tautulli/<slug>`) on the **Admin → Servers** page (you can customize a stored server's slug via **Edit**). You can also address a server by its immutable UUID (`/tautulli/<id>`).
4. Set up the tool as below using `/tautulli/<slug>` as the base URL or URL base.

Tools send the key in the URL (`?apikey=...`). Miru does not log it, but reverse proxies usually do, so use an address that reaches Miru directly. The key is also accepted in the `X-Api-Key` header. All `/tautulli/{serverRef}/api/v2` responses include `Cache-Control: no-store`.

The shows of episodes and the artists of tracks come from Miru's library scan. After an upgrade from a version without this API, Miru scans the libraries once when it starts; until that is done, shows and artists are missing from the statistics.

### Kometa

In Kometa's `config.yml`, use Miru's per-server URL (`/tautulli/<slug>`, Kometa appends `/api/v2`) and the key:

```yaml
tautulli:
  url: http://miru:8080/tautulli/plex-main
  apikey: miru_...
```

The builders `tautulli_popular`, `tautulli_watched` and `tautulli_top` then work as before. This is tested with Kometa 2.5.5.

### Seerr

In Seerr, open **Settings → Plex → Tautulli Settings**:

| Field | Value |
| --- | --- |
| Hostname or IP Address | Miru's host, for example `miru` |
| Port | Miru's port, `8080` by default |
| Use SSL | Only when Miru itself is served over HTTPS at that address |
| URL Base | `/tautulli/<slug>` (for example `/tautulli/plex-main`, or `/miru/tautulli/plex-main` if a reverse proxy serves Miru under `/miru`) |
| API Key | The `ADMIN` key |
| External URL | Miru's public per-server URL (for example `https://miru.example.com/tautulli/plex-main`), or empty to omit the link |

Seerr then shows how often a movie or show was played and by whom in its media pages (for administrators), and the play count and recently watched titles in its user pages. Seerr matches users by their Plex account ID, as Miru does, so Seerr users without a Plex account have no watch data. Miru's tests repeat the requests that Seerr's code makes and what it does with the answers, as of Seerr's `develop` branch of November 2026.

Seerr uses **External URL** for its "Open in Tautulli" button, linking to `{External URL}/info?rating_key=…`. Miru handles `/tautulli/<slug>/info?rating_key=…` and redirects to `/history?media=…&serverId=…` so the item's media details modal opens on the exact Plex server (preserving the destination across login if needed).

### Maintainerr

In Maintainerr's Tautulli settings, enter the direct Miru per-server URL (`http://miru:8080/tautulli/<slug>`, or `/tautulli/<slug>/api/v2` depending on the field) and an administrator API key. Point Maintainerr at the slug of the Plex server it manages. Verify watch-based rule results with deletion disabled before relying on them.

Show and season history follows the current Plex episode hierarchy. Episodes removed from Plex may be absent from these grouped results. A Plex hierarchy request that fails or returns an incomplete page fails the API request.

### Homepage

In Homepage's `services.yaml`, point the built-in `tautulli` widget at Miru's per-server base path (`/tautulli/<slug>`):

```yaml
- Miru:
    href: https://miru.example.com
    icon: mdi-television-play
    widget:
      type: tautulli
      url: http://miru:8080/tautulli/plex-main
      key: miru_...
      enableUser: true
      showEpisodeNumber: true
      expandOneStreamToTwoRows: true
```

When no streams are playing, `get_activity` returns a complete idle activity object (`stream_count: 0`, `sessions: []`), and episode indices (`media_index`, `parent_media_index`) are always non-null so `showEpisodeNumber: true` renders cleanly.

### Homarr

Homarr does not ship a native Tautulli integration, so connect Miru using a **Custom Widget** (`homarr-custom-widget-v2`).

Import the template below in Homarr (**Board → Add Widget → Custom Widget → Import JSON**) and replace `http://miru:8080/tautulli/plex-main` and `miru_...` with your Miru server base URL and `ADMIN` API key:

```json
{
  "schema": "homarr-custom-widget-v2",
  "name": "Miru Live Activity (Tautulli API)",
  "request": {
    "url": "http://miru:8080/tautulli/plex-main/api/v2?cmd=get_activity",
    "method": "GET",
    "headers": {
      "X-Api-Key": "miru_..."
    }
  },
  "refreshIntervalSeconds": 15,
  "fields": [
    {
      "label": "Active Streams",
      "path": "$.response.data.stream_count"
    },
    {
      "label": "Direct Play",
      "path": "$.response.data.stream_count_direct_play"
    },
    {
      "label": "Direct Stream",
      "path": "$.response.data.stream_count_direct_stream"
    },
    {
      "label": "Transcoding",
      "path": "$.response.data.stream_count_transcode"
    },
    {
      "label": "Total Bandwidth (kbps)",
      "path": "$.response.data.total_bandwidth"
    }
  ]
}
```

For library counts and playback summaries in a second custom widget, query `get_libraries` or `get_libraries_table`:

```text
GET http://miru:8080/tautulli/plex-main/api/v2?cmd=get_libraries_table&order_column=plays&order_dir=desc
Header: X-Api-Key: miru_...
```

Each entry in `$.response.data.data[]` includes `section_name`, `section_type`, `count`, `parent_count`, `child_count`, `plays`, `duration`, and `last_played`.

### Home Assistant

Miru works with Home Assistant's built-in **Tautulli** integration (`pytautulli`):

1. Open **Settings → Devices & Services → Add Integration → Tautulli**.
2. Enter Miru's per-server URL (for example `http://miru:8080/tautulli/plex-main`) and your `ADMIN` API key.
3. Home Assistant validates credentials via `get_server_info` (returning HTTP `401` on invalid keys so re-authentication triggers cleanly) and polls `get_activity`, `get_home_stats`, and `get_users`.

Supported sensors in Home Assistant:

- **Global activity sensors:** active stream count, direct play count, direct stream count, transcode count, total bandwidth, LAN bandwidth, and WAN bandwidth (`get_activity`).
- **Home statistics sensors:** top movie, top TV show, top artist, and top user (`get_home_stats`, including `top_users`).
- **Per-user sensors:** registered for each active Plex user returned by `get_users`, matching live playback state, title, progress, and transcode metadata by `user_id` against `get_activity`.

## Commands

`GET /tautulli/{serverRef}/api/v2?apikey=<key>&cmd=<command>`, where `{serverRef}` is a Plex server's persistent `slug` (preferred) or immutable `id` (UUID), with answers like `{"response": {"result": "success", "message": null, "data": …}}`.

| Command | Parameters | Used by |
| --- | --- | --- |
| `get_activity` | `session_key`, `session_id` | Homepage, Homarr, Home Assistant |
| `get_users` | | Home Assistant, Maintainerr |
| `get_server_info` | | Home Assistant |
| `get_home_stats` | `time_range` (days, default 30), `stats_count` (default 10, up to 10,000), `stats_start`, `stats_type` (`plays` or `duration`), `stat_id`, `section_id`, `user_id` | Kometa, Home Assistant |
| `get_history` | `section_id`, `user_id`, `rating_key`, `parent_rating_key`, `grandparent_rating_key`, `media_type`, `after`, `before`, `order_column` (`date`, `started`, `stopped`, `duration` or `full_title`), `order_dir`, `start`, `length` (default 25, up to 1,000), `draw` | Kometa, Seerr, Maintainerr |
| `get_libraries` | | Homarr, homelab dashboards |
| `get_library_names` | | Homarr, homelab dashboards |
| `get_libraries_table` | `draw`, `start`, `length` (default 25, up to 1,000), `order_column` (`section_name`, `section_type`, `count`, `parent_count`, `child_count`, `last_accessed`, `last_played`, `plays` or `duration`), `order_dir` (`asc` or `desc`), `search` | Homarr, homelab dashboards |
| `get_metadata` | `rating_key` (required) | Maintainerr |
| `get_children_metadata` | `rating_key` (required) | Maintainerr |
| `get_item_watch_time_stats` | `rating_key` (required), `query_days` | Seerr |
| `get_item_user_stats` | `rating_key` (required) | Seerr |
| `get_user_watch_time_stats` | `user_id` (required), `query_days` | Seerr |
| `get_tautulli_info` | | Kometa, Seerr |
| `status` | | Health checks |
| `arnold` | | Diagnostics |

- `stat_id` is `top_movies`, `popular_movies`, `top_tv`, `popular_tv`, `top_music`, `popular_music`, or `top_users`. Without it, all seven are answered.
- `user_id` is the ID of a Plex account. `user_id`, and in `get_history` also `section_id`, `rating_key` and `media_type`, accept up to 100 comma-separated values (`parent_rating_key` and `grandparent_rating_key` accept up to 50).
- `rating_key` of the item commands is the key of a movie, episode or track, or of a show or artist, whose plays are those of its episodes or tracks.
- `query_days` is a list of days separated by commas (at most 50 values), by default `1,7,30,0`. Each window counts the plays that stopped in the last that many days, and `0` is all time. There is one answer per value, in that order.
- `get_activity` returns the full activity summary (including when idle with `stream_count: 0` and `sessions: []`). Passing `session_key` and/or `session_id` returns the matching session object directly, or `{}` when no matching session is active.
- `get_tautulli_info` answers the version of Tautulli that this follows, 2.19.1.

## Differences from Tautulli

- **Refused parameters:** a filter that Tautulli has and Miru does not, such as `user` or `search` in `get_history`, `json_data` in `get_history` or `get_libraries_table`, or `media_type=collection` in the item commands, is an error (400). Without it, the answer would be about more plays than the tool asked for.
- **Plex-only scope:** `/tautulli/{serverRef}/api/v2` answers strictly for the Plex server identified by `{serverRef}` (persistent `slug` or immutable `id`). Unknown servers return `404`; invalid references or non-Plex servers (such as Jellyfin, whose non-numeric GUIDs are incompatible with Tautulli's numeric Plex contract) return `400`. Bare `/api/v2` was removed in 2.0.
- **Cached/fallback `get_server_info`:** `pms_version` and `pms_platform` come from a short-TTL cached live health check against Plex. If Plex is temporarily unreachable, Miru degrades gracefully to the stored server record in its database with empty `pms_version` and `pms_platform`. `pms_url_manual`, `pms_is_remote`, and `pms_plexpass` default to `0`.
- **Library metadata defaults:** Miru does not store Plex library agents, thumbnails, artwork paths, or per-library archival/history flags. In `get_libraries`, `get_library_names`, and `get_libraries_table`, `agent`, `thumb`, and `art` are `""`, `is_active` and `keep_history` are `1`, and `is_archived` is `0`.
- **User metadata defaults:** `get_users` returns only active (non-deactivated) users on the connected Plex server. `shared_libraries` reflects synced Plex library access; `is_home_user`, `is_allow_sync`, `is_restricted`, and `allow_guest` default to `0`, while `is_active`, `do_notify`, and `keep_history` default to `1`.
- **Plays:** Miru keeps a resumed play as one, so `grouping` has no effect and `group_count` is always 1. `include_archived` has no effect either, as Miru does not archive libraries.
- **Watch time:** `total_time` and `total_duration` are the time a play was watched. Tautulli's `total_time` is the time from start to stop without the time paused, which is usually close.
- **Shows and artists:** plays of those that are no longer in the library are left out of `get_home_stats` and of the item commands, as there is no rating key to report them with. So are episodes that are gone if several shows in the library have their title.
- **Seasons and albums:** Miru does not know their rating keys, so the item commands have no plays for them.
- **Live TV** is reported with `live: 1` and `media_type: "episode"` in `get_history` and `get_activity`, and is excluded from `get_home_stats` and watch-time totals.
- **Dates** are in UTC.
- **Empty fields:** what Miru does not know, such as `art`, `guid`, `labels`, `parent_rating_key` and `originally_available_at`, is there but empty. The IDs of plays (`row_id`, `reference_id`) in `get_history` are text. `get_history` has no `filter_duration` and `total_duration`.
