# WTV search by director and writer — plan

Search finds directors and writers, as it finds actors today, on the TV app and
the desktop app.

This file holds the decisions, the measurements and the work packages of the
server and the TV app. The desktop app's work packages are Phase 6 of
`docs/PLAN-DESKTOP.md`. Status lives in GitHub Issues: the server and TV
packages are on the WTV project board, tracked by issue #210, and the desktop
packages on the WTV-desktop board, tracked by issue #167. Planned on
2026-11-29. The phase continues the numbering of `docs/PLAN.md`.

## 1. Product

- **Search finds people in four roles:** actor, as today, and director, writer
  and series creator.
- **A role tag.** A person in the results and in the suggestions carries one
  role: Actor, Director, Writer or Creator. It is the role the person has in
  the most titles here; a tie goes to the first of them in that order. Today
  the tag is always Actor.
- **The person page lists every role.** Every title here the person acted in,
  directed, wrote or created, under a heading per role.
- **The rest of Search stays.** Names are matched as today, and the Movies and
  Series scopes work as today.

## 2. Architecture

| Part | Choice |
|---|---|
| Source | The TMDB answer the sync already reads for each title: `credits` for a movie, `aggregate_credits` and `created_by` for a series. A new title costs no extra TMDB call |
| What is kept | Movies: the directors, and the writers: every job in TMDB's Writing department, the author of the book included. Series: the creators, and the directors and the writers with the most episodes, up to 10 of each; a tie goes to the lower TMDB person id, so a later sync keeps the same people |
| Storage | A new table, `title_crew`, beside `title_cast`: one row per title with the TMDB person ids of its directors, its writers and its creators. The sync replaces a title's row whole in one write. The people go into `people`. The cast table and its readers do not change |
| Search | `search_people` counts a person's titles from the cast and the crew, each title once, and returns the person's roles |
| Person page | Reads the cast links and the crew rows |
| Titles already synced | A one-time backfill: the "enriched" mark of the titles already synced is cleared once, and the sync reads each of them again over its next runs and saves the crew with the rest. Its TMDB client waits when TMDB asks it to. A title is marked again when it is saved, so each run goes on from where the last one stopped |
| Apps | The TV app in P9-2, the desktop app in D6-1. Both read the same server |

### Rejected

- **`titles.wtw_crew`.** It holds directors and writers with TMDB ids, but only
  for the titles WTW knows: 11,511 of 21,561.
- **`titles.director`.** The provider's text, on 14,386 titles. It has no
  person id and no writers.
- **A role column in `title_cast`.** Its key is one row per title and person,
  so a person who acts in a title and directs it would not fit, and every
  reader of the cast would need a filter.

### Measured

On 2026-11-29, in the WTV database and against TMDB:

- Search reads `people` and `title_cast`: 110,475 people and 257,537 cast
  links, the 15 leading actors of each title.
- 21,561 titles are shown (available, one card each). 18,582 of them have a
  TMDB id.
- The backfill covers the 19,196 available rows with a TMDB id. That is more
  than the 18,582 titles shown, because a title the provider lists more than
  once (its copies, for example HD and 4K) has a row per copy and one card.
  They are 14,315 movies and 4,881 series with 10,020 seasons: 39,236 TMDB
  calls, one for a movie, and for a series one and two more per season.
- The TMDB answer the sync requests carries the crew. A movie's `credits` gave
  188 crew members with a job and a department. A series' `aggregate_credits`
  gave 91, each with jobs and an episode count, and `created_by` gave the
  creator.

### Known costs

- The apps' part is built twice: Kotlin on the TV, Flutter on the desktop.
- A series keeps 10 directors and 10 writers at most, so a person with few
  episodes of a long series is not found through it.
- 2,979 of the titles shown have no TMDB id. They have no cast today and get
  no crew.

## 3. Open points

None.

## 4. Work packages

Each work package is one GitHub issue, with the id in its title, and one pull
request. A phase is a milestone. The desktop app's packages are D6-1 and D6-2
in `docs/PLAN-DESKTOP.md`.

### Phase 9 — Search by director and writer

| Id | Work package |
|---|---|
| P9-1 | Server: the crew table with the cast table's access rules; the sync saves directors, writers and creators; `search_people` counts them and returns the roles; the one-time backfill of the titles already synced, which skips a title whose crew is saved |
| P9-2 | TV: the role tag on people in Search, and the person page with a heading per role. Needs P9-1 |
| P9-3 | Release: the TV build on the Play internal test track |

## 5. Effect on the other plans

- **WTV-public** (`docs/PLAN-PUBLIC.md`). G2-1 returns TMDB data for a title
  and G2-2 stores its cast on the TV. The crew goes the same way.
- **WTV-desktop** (`docs/PLAN-DESKTOP.md`). It gets Phase 6. Its earlier work
  packages do not change.

## 6. Later

Not in this plan:

- Other crew roles, such as producers, composers and cinematographers.
- A link from a title page to its director and writers.
- Searching people by a Hebrew name.
