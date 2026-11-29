# WTV live pause — plan

Live pause lets the viewer pause a live channel and play on from the same
picture, on the TV app and the desktop app. Behind live, the screen works as
catch-up does today.

Status lives in GitHub Issues and the WTV project board; issue #199 tracks the
whole plan. This file holds the decisions and the work packages. Planned on
2026-11-29. The phases continue the numbering of `docs/PLAN.md`.

## 1. Product

- **Pause on every live channel.** Play continues from the paused picture. The
  viewer is then behind live.
- **Behind live works like catch-up.** The banner shows how far behind live the
  picture is, and stays while paused. Left and Right step 30 s, or 2 minutes a
  step while held. Back returns to live. A step forward past the newest picture
  returns to live too.
- **Channels with an archive** (95 of the provider's 584). The pause can last
  as long as the channel's archive: 3 to 32 days.
- **Channels without an archive.** In Phase 7 the pause is short: as long as
  the player itself holds the stream, which P7-1 measures. When that part runs
  out, the picture returns to live and says so. Phase 8 makes the pause long,
  kept in a file on the device.
- **Nothing is saved.** A channel change or leaving the screen drops the pause,
  as with catch-up.
- **Both apps.** In each phase the TV app comes first, then the desktop app.

## 2. Architecture

| Part | Choice |
|---|---|
| Short pause | The player's own pause. The live connection stays open and the player keeps what arrives |
| Long pause on an archive channel | When the pause outlasts what the player holds, the live connection closes. Play opens the provider's timeshift address, which catch-up already builds (`timeshiftUrl`), from the minute before the paused picture |
| The exact picture | Found by the stream's own timestamps (PTS), which live and the archive share. The clock only picks the minute |
| Following live | One request. The provider keeps sending as its archive grows |
| The provider's clock | `server_info.time_now` and `timestamp_now` of the account call. No time zone is guessed |
| Long pause without an archive (Phase 8) | The app writes the live stream to a file on the device and the player reads the file. On the desktop, mpv's own disk cache if P8-1 proves it |
| Server and database | Unchanged |

### Rejected

- **The guide's archive flag.** It marks the programme on air as not archived
  (`has_archive` 0), although the timeshift address for it works.
- **Finding the paused picture by the clock.** The archive's minute and the
  live picture differ by a different amount on each channel (see Measured).
- **Keeping a long pause in memory.** One channel measured 44 MB a minute.

### Measured

On 2026-11-29, with a script against the provider. No player was used.

- 95 of the 584 live channels keep an archive, of 3 to 32 days.
- A timeshift address works for a window that is still on air. On 3 channels,
  a window that began 5 minutes earlier gave video 294 to 348 s behind live.
- A plain request for such a window does not end. On one channel it sent the
  archived part at once (118 MB in 2 s) and then went on at the speed of live,
  for the 75 s the test ran. Windows of 30, 120, 600 and 1440 minutes all
  answered.
- With a byte range, the answer is the part archived so far, with its length.
  Asked again 5 s later the same address was 4.5 MB longer, and the picture at
  the old end continued with the next frame.
- The newest archived picture was 49 s behind live on the one channel measured.
- The start of a window is a whole minute and is not exact. On one channel the
  first frame of a minute had been on live 47 s before that minute; on another,
  7 s after it. On each channel live and the archive carry the same timestamps.
- The current minute as the start gives an empty answer. One minute back works.
- One channel is 5.8 Mbit/s: 44 MB a minute.
- The stream server accepts the identities of Media3 and mpv and rejects
  `okhttp`. The account allows 3 streams at once.

### Not measured

P7-1 measures these before any app code is written:

- The paused picture's timestamp, as Media3 and mpv give it.
- Steps back and forward in a timeshift stream that has no end and no known
  length. Catch-up today steps in a file of known length.
- How long each player holds a paused live stream, and what the provider does
  to a connection nobody reads.
- The archive's delay behind live on more channels.

### Known costs

- Each part is built twice: Kotlin with Media3 on the TV, Flutter with mpv on
  the desktop.
- Play after a long pause opens a new stream: a short wait, as when catch-up
  starts.
- A paused channel holds one of the provider's 3 streams until its live
  connection closes.
- Returning to live skips the part the archive has not reached yet: 49 s on the
  channel measured.

## 3. Open points

| # | Point | Decide by |
|---|---|---|
| O1 | The pause key on the TV. The remote's play/pause key is used if the remote has one. The remote's keys are not checked yet: the TV streamer could not be reached on 2026-11-29, and P7-1 checks them. On live, OK opens the channel list today, so a remote without that key needs another way | P7-2 |
| O2 | The longest pause on a channel without an archive, and what happens at the limit: play on by itself, or return to live | P8-1 |
| O3 | Pause on channels without an archive in Phase 7. If P7-1 finds that the player holds a paused stream for a few seconds only, these channels may get no pause until Phase 8 | P7-2 |

## 4. Work packages

Each work package is one GitHub issue, with the id in its title, and one pull
request. A phase is a milestone.

### Phase 7 — Live pause

| Id | Work package |
|---|---|
| P7-1 | Proof, with throwaway code on the TV and the desktop. It measures the list under Not measured and checks the TV remote's keys (O1). The results go into section 2 |
| P7-2 | TV: pause on every live channel. The pause key, the banner while paused and while behind live, Back to live, and the return to live with a message when the kept part runs out |
| P7-3 | TV: long pause on archive channels. The timeshift stream from the paused picture, exact by timestamp; steps back and forward; a step forward past the newest picture returns to live. A channel change and the app going to the background follow the catch-up rules |
| P7-4 | Desktop: the same as P7-2, with Space, the keyboard's play key and the mouse |
| P7-5 | Desktop: the same as P7-3 |
| P7-6 | Release. Both apps are compared screen by screen; then the TV build goes to the Play internal test track and the desktop builds to the draft release |

### Phase 8 — Long pause without an archive

| Id | Work package |
|---|---|
| P8-1 | Proof. On the streamer: Media3 playing a file that is still being written, the free space and the write speed. On the desktop: mpv's disk cache. It decides O2 |
| P8-2 | TV: the live stream goes through a file on the device, and the pause lasts up to the O2 limit. The file is deleted on a channel change, on leaving the screen, and at the app's next start |
| P8-3 | Desktop: the same, by the method P8-1 proved |
| P8-4 | Release, as P7-6 |

## 5. Effect on the other plans

- **WTV-public** (`docs/PLAN-PUBLIC.md`). The long pause of Phase 7 needs each
  channel's archive days and the provider's timeshift address. The local
  catalog (G1-2, G1-3) keeps both for Xtream playlists. Channels of an M3U
  playlist have no archive: they get the short pause, and the long pause of
  Phase 8.
- **WTV-desktop** (`docs/PLAN-DESKTOP.md`). Its work packages do not change.
  The desktop part of live pause is P7-4, P7-5 and P8-3 here.

## 6. Later

Not in this plan:

- Playing the programme on air from its start.
- Stepping back from live without pausing first.
- Keeping a pause across a channel change or a restart of the app.
