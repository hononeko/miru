# Tautulli API

Miru can answer the part of [Tautulli's API](https://docs.tautulli.com/extending-tautulli/api-reference) that [Kometa](https://kometa.wiki), [Seerr](https://docs.seerr.dev) and Maintainerr use, so that they can read from Miru instead of Tautulli. It is off by default.

- [Setup](#setup)
  - [Kometa](#kometa)
  - [Seerr](#seerr)
  - [Maintainerr](#maintainerr)
- [Commands](#commands)
- [Differences from Tautulli](#differences-from-tautulli)

## Setup

1. Set `ENABLE_TAUTULLI_COMPAT_API=true` and restart Miru.
2. Create an API key with the role `ADMIN` on the Admin page. Keys with the role `USER` are refused, because tools take the answers to be about everyone.
3. Set up the tool as below.

Tools send the key in the URL. Miru does not log it, but reverse proxies usually do, so use an address that reaches Miru directly. The key is also accepted in the `X-Api-Key` header.

The shows of episodes and the artists of tracks come from Miru's library scan. After an upgrade from a version without this API, Miru scans the libraries once when it starts; until that is done, shows and artists are missing from the statistics.

### Kometa

In Kometa's `config.yml`, use Miru's URL and the key:

```yaml
tautulli:
  url: http://miru:8080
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
| URL Base | Empty, unless a reverse proxy serves Miru under a path such as `/miru` |
| API Key | The `ADMIN` key |
| External URL | Miru's public URL (for example `https://miru.example.com`), or empty to omit the link |

Seerr then shows how often a movie or show was played and by whom in its media pages (for administrators), and the play count and recently watched titles in its user pages. Seerr matches users by their Plex account ID, as Miru does, so Seerr users without a Plex account have no watch data. Miru's tests repeat the requests that Seerr's code makes and what it does with the answers, as of Seerr's `develop` branch of November 2026.

Seerr uses **External URL** for its "Open in Tautulli" button, linking to `{External URL}/info?rating_key=…`. Miru handles `/info?rating_key=…` and opens the item's media details modal on the Playback History page (preserving the destination across login if needed).

### Maintainerr

In Maintainerr's Tautulli settings, enter the direct Miru URL and an
administrator API key. Use a Miru instance connected to the same Plex server
as Maintainerr. Verify watch-based rule results with deletion disabled before
relying on them.

Show and season history follows the current Plex episode hierarchy. Episodes
removed from Plex may be absent from these grouped results. A Plex hierarchy
request that fails or returns an incomplete page fails the API request.

## Commands

`GET /api/v2?apikey=<key>&cmd=<command>`, with answers like `{"response": {"result": "success", "message": null, "data": …}}`.

| Command | Parameters | Used by |
| --- | --- | --- |
| `get_home_stats` | `time_range` (days, default 30), `stats_count` (default 10, up to 10,000), `stats_start`, `stats_type` (`plays` or `duration`), `stat_id`, `section_id`, `user_id` | Kometa |
| `get_history` | `section_id`, `user_id`, `rating_key`, `parent_rating_key`, `grandparent_rating_key`, `media_type`, `after`, `before`, `order_column` (`date`, `started`, `stopped`, `duration` or `full_title`), `order_dir`, `start`, `length` (default 25, up to 1,000), `draw` | Kometa, Seerr, Maintainerr |
| `get_metadata` | `rating_key` (required) | Maintainerr |
| `get_children_metadata` | `rating_key` (required) | Maintainerr |
| `get_users` | | Maintainerr |
| `get_item_watch_time_stats` | `rating_key` (required), `query_days` | Seerr |
| `get_item_user_stats` | `rating_key` (required) | Seerr |
| `get_user_watch_time_stats` | `user_id` (required), `query_days` | Seerr |
| `get_tautulli_info` | | Kometa, Seerr |
| `status` | | |
| `arnold` | | |

- `stat_id` is `top_movies`, `popular_movies`, `top_tv`, `popular_tv`, `top_music` or `popular_music`. Without it, all of them are answered.
- `user_id` is the ID of a Plex account. `user_id`, and in `get_history` also `section_id`, `rating_key` and `media_type`, accept up to 100 comma-separated values (`parent_rating_key` and `grandparent_rating_key` accept up to 50).
- `rating_key` of the item commands is the key of a movie, episode or track, or of a show or artist, whose plays are those of its episodes or tracks.
- `query_days` is a list of days separated by commas (at most 50 values), by default `1,7,30,0`. Each window counts the plays that stopped in the last that many days, and `0` is all time. There is one answer per value, in that order.
- `get_tautulli_info` answers the version of Tautulli that this follows, 2.19.1.

## Differences from Tautulli

- **Refused parameters:** a filter that Tautulli has and Miru does not, such as `user` or `search` in `get_history`, or `media_type=collection` in the item commands, is an error (400). Without it, the answer would be about more plays than the tool asked for.
- **Media server:** answers are about the Plex server Miru is connected to.
- **Plays:** Miru keeps a resumed play as one, so `grouping` has no effect and `group_count` is always 1. `include_archived` has no effect either, as Miru does not archive users or libraries.
- **Watch time:** `total_time` and `total_duration` are the time a play was watched. Tautulli's `total_time` is the time from start to stop without the time paused, which is usually close.
- **Shows and artists:** plays of those that are no longer in the library are left out of `get_home_stats` and of the item commands, as there is no rating key to report them with. So are episodes that are gone if several shows in the library have their title.
- **Seasons and albums:** Miru does not know their rating keys, so the item commands have no plays for them.
- **Live TV** is only in the history.
- **Dates** are in UTC.
- **Empty fields:** what Miru does not know, such as `art`, `guid`, `labels`, `parent_rating_key` and `originally_available_at`, is there but empty. The IDs of plays (`row_id`, `reference_id`) are text. `get_history` has no `filter_duration` and `total_duration`.
