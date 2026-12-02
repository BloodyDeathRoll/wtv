# WTV-public — plan

WTV-public turns WTV into a general IPTV player: the user adds their own
Xtream account or M3U link, and WTW becomes an optional layer on top. It is a
separate app, built from the same code in the same repository (decided
2026-11-30): **WTV** (`com.wtv.app`, Gradle flavor `wtv`) stays one provider
through our server, with WTW and no playlists; **WTV Player**
(`com.wtv.player`, flavor `player`) has only the playlists the user adds, with
no sign-in and no WTW. `docs/PLAN.md` describes WTV as built, with
one provider that our server syncs.

Status lives in GitHub Issues and the WTV-public project board. This file holds
the decisions and the work packages. Decided on 2026-11-23 unless a line says
otherwise.

## 1. Product

Two goals, in order:

- **Goal 1 — plain IPTV player.** It works with any Xtream account or M3U
  link, with no sign-in, and looks and works like today's WTV: titles get TMDB
  text and images, genres and cast (O1, decided 2026-11-30). Where no match is
  found, the provider's own text and images are shown.
- **Goal 2 — the same, with WTW.** After Google sign-in the app adds the WTW
  recommendations WTV has today. Decided 2026-12-01: in WTV Player it is one
  "Connect WTW" button in Settings. One Google code on the phone signs in to
  both our server and WTW; there is never a second code. "Disconnect WTW" ends
  both.

Terms and rules:

- A **playlist** is an Xtream login or an M3U link. Several can be saved; one
  is active.
- WTW is opt-in. Without it the app is the Goal 1 player.
- Today's mode, where our server syncs one provider, is the WTV app. WTV
  Player never shows it, and WTV never shows playlists.
- The look, the player and Live TV stay as they are.
- Google sign-in is in WTV's Settings only. WTV Player has none until
  Goal 2, and then only behind "Connect WTW" (G2-6).

## 2. Architecture

| Part | Goal 1 | Goal 2 adds |
|---|---|---|
| TV app | A local database, filled straight from the user's provider, with the TMDB data of each title beside it. `data/Catalog.kt` is the one read path the screens use; it gets a local implementation with the same methods | WTW scores stored next to the local catalog |
| Server | A match function: title names, years and the provider's TMDB ids in, TMDB data out, from a shared cache. No sign-in | Ranking, Viewers also liked and ratings by TMDB key |
| Scheduled sync | Unchanged, for today's mode only | Retired in G2-5 |

Rules that carry over from WTV:

- Provider logins stay on the device, encrypted. The server never receives
  them, and the match function stores nothing per user.
- WTW is read-only (`docs/PLAN.md`, section 2).

Why the match function, decided 2026-11-30 (O1): the look of today's WTV rests
on TMDB posters, backdrops, English and Hebrew text and cast. The server's
matching (`server/src/details.ts`, `enrich.ts`) is already tested against real
provider names, the TMDB key stays on the server, and a shared cache matches
each title once for all users. Rejected: the TV calling TMDB itself. The key
would be inside the app, the matching would need a Kotlin port, and every new
user's first run would fetch about 20,000 titles from TMDB.

Rejected: our server syncs every user's provider. It would store users'
provider passwords, and a catalog copy of about 20 MB per user (the estimate
in issue #89).

### Known costs

- The first run of a new playlist fills in TMDB details for every title.
  Measured by G1-5 on the streamer, 2026-11-30, 23,000 titles: 53 minutes when
  the server's cache held none of them (2 provider reads at a time), 29 minutes
  when it held them (4 at a time). Most of it is reading each series' seasons
  from the provider, one call per series (7,162 here): the match function finds
  a series by its seasons. 83% of titles matched (87% of movies, 76% of series).
  Until a title's match arrives, it shows the provider's text and images; Home
  reads in 10–20 ms meanwhile.
- The TMDB data takes room on the TV: the file grew from 23 to 80 MB, mostly
  cast and crew (326,000 credits, 139,000 people).
- The match function needs no sign-in, only the app's public key, so anyone
  with that key can call it. G1-4 bounds its cost with a limit on titles per
  call, a limit on calls per address, and the shared cache.
- The titles a TV sends name its playlist's library, though never its login.
  The privacy policy of G1-12 says so.
- Matching by name and year is less exact than a provider's TMDB id. When the
  provider gives the id, it is used.
- English category names work only for name patterns the app recognises.

## 3. Open points

| # | Point | Decide by |
|---|---|---|
| O1 | TMDB text and images in Goal 1 or Goal 2. **Decided 2026-11-30: Goal 1**, through our server's match function (section 2) | Done |
| O2 | Programme guide for M3U playlists (XMLTV). Not in Goal 1: M3U channels have no now-and-next until it is added | G1-7 |

## 4. Work packages

Each work package is one GitHub issue, with the id in its title. A goal is a
milestone.

### Goal 1 — Plain IPTV player

| Id | Work package |
|---|---|
| G1-1 | Local database on the TV: playlists, categories, titles, episodes, channels, each title's TMDB data, and the user's data. Platform SQLite, no new library |
| G1-2 | Xtream client on the TV: a Kotlin port of `server/src/xtream.ts`. Lists refresh when the app opens and every few hours; movie details and episodes load when a title opens |
| G1-3 | `Catalog` reads the local database: rows, grids, sorts, search, HD/4K copies, live groups. The screens stay as they are |
| G1-4 | Match function on the server: title names, years and provider TMDB ids in, never logins; TMDB data out (English and Hebrew text, images, genres, cast, crew), from a shared cache. It stores nothing per user, and limits titles per call and calls per address (was G2-1) |
| G1-5 | The TV applies the matches in background batches and stores them in the local database. Cast, person pages, genres and search by cast and crew work as today. The app is usable while matching runs: Home, the grids and playback work on the provider's text from the first refresh (was G2-2) |
| G1-6 | User data on the device: resume, Continue watching, watchlist, favourites, hidden channels and groups, the radio switch |
| G1-7 | M3U playlists: parse, and sort entries into movies, series and channels. A link that carries an Xtream login is used as an Xtream account, and stored encrypted like one |
| G1-8 | First run and Settings: an "Add playlist" screen, the saved playlists, a per-category hide. The app opens with no sign-in |
| G1-9 | No single-provider rules in the local path: no Hebrew category table, no Israel-specific live groups, no Turkish Series skip, and live output in a format the account allows. The server keeps these rules for today's mode until G2-5 |
| G1-10 | Hide what needs WTW: Home picks, Recommended sort, % match, Viewers also liked, Love / Like / Dislike. Cast, person pages and genres stay |
| G1-11 | Release on the Play internal test track |
| G1-12 | Play Store public listing for TV: store listing, TV banner, privacy policy (it names what the match function receives), review (issue #41, left out of P6-4) |

The ids were renumbered on 2026-11-30, when O1 moved the match function into
Goal 1; each issue's title carries its current id.

### Goal 2 — WTW on top

Order: G2-6, then G2-3 (the ranking reads its ratings), G2-1, G2-2. G2-4 and
G2-5 remove WTV's server-backed mode, which the split of 2026-11-30 keeps as
the WTV app: on hold since 2026-12-01, until Shahar decides.

| Id | Work package |
|---|---|
| G2-1 | Ranking by TMDB key: `rank` and `wtw-scores` take keys sent by the TV, and the TV stores the scores. Recommended sort, Home picks and % match return |
| G2-2 | Viewers also liked and Watch again, by TMDB key |
| G2-3 | Ratings on the server by TMDB key, because the ranking reads them |
| G2-6 | WTV Player: "Connect WTW" in Settings, under Playlists. One Google code; its ID token signs in to our server and to WTW (as WTV's sign-in already does). Both or neither: a failed WTW sign-in ends the server session at once, and a server session found without WTW is ended. Connected, the parts G1-10 hides come back; not connected (the default), G1-10 still hides them. "Disconnect WTW" signs out of both. The player flavor ships the Google and WTW keys again, from the same `local.properties` or CI secrets as WTV |
| G2-4 | Move current testers' data (progress, watchlist, ratings, favourites, hidden channels) to the new keys; then remove today's server-backed mode from the app |
| G2-5 | Retire the 4-hourly sync and the server's copy of the catalog; keep the TMDB cache. This deletes data: the issue lists what goes, and it runs only on Shahar's explicit go-ahead, and not while the desktop app still reads that copy (`docs/PLAN-DESKTOP.md`, section 5) |

## 5. Later

Not in either goal:

- Several playlists active at the same time.
- Catch-up on M3U channels.
- Desktop app (`docs/PLAN-DESKTOP.md`).
- Pausing live TV (`docs/PLAN-LIVE-PAUSE.md`).
- Search by director and writer (`docs/PLAN-CREW-SEARCH.md`).
