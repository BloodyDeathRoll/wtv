# WTV live pause — plan

Live pause lets the viewer pause a live channel and play on from the same
picture, on the TV app and the desktop app. Behind live, the screen works as
catch-up does today.

This file holds the decisions, the measurements and the TV app's work packages.
The desktop app's work packages are Phases 4 and 5 of `docs/PLAN-DESKTOP.md`.
Status lives in GitHub Issues: the TV packages are on the WTV project board,
tracked by issue #199, and the desktop packages on the WTV-desktop board,
tracked by issue #167. Planned on 2026-11-29. The TV phases continue the
numbering of `docs/PLAN.md`.

## 1. Product

- **Pause on live channels.** Play continues from the paused picture. The
  viewer is then behind live. On the TV, until Phase 8, only on channels with
  an archive.
- **Behind live works like catch-up.** The banner shows how far behind live the
  picture is, and stays while paused. Left and Right step 30 s, or 2 minutes a
  step while held. Back returns to live. A step forward past the newest picture
  returns to live too. The newest picture is the last one the provider has
  sent on the open stream. mpv reports it as `demuxer-cache-time` (D4-1); P7-1
  settles it for Media3.
- **Channels with an archive** (95 of the provider's 584). The pause can last
  as long as the channel's archive: 3 to 32 days.
- **Channels without an archive.** The pause lasts up to an hour, kept on the
  device's disk; then the picture plays on by itself from where it was, and
  says why (O2). Without the disk the player holds about a minute (62 s
  measured with mpv in the app), too short to be of use, so these channels
  have no pause until the disk keeps it: desktop Phase 5, TV Phase 8.
- **Nothing is saved.** A channel change or leaving the screen drops the pause,
  as with catch-up.
- **Both apps.** The TV phases and the desktop phases may run in parallel.

## 2. Architecture

| Part | Choice |
|---|---|
| Short pause | The player's own pause. The live connection stays open and the player keeps what arrives |
| Long pause on an archive channel | When the pause outlasts what the player holds, the live connection closes. Play opens the provider's timeshift address, which catch-up already builds (`timeshiftUrl`), from the minute before the paused picture. The live connection is always closed before the timeshift stream opens, so one channel never counts as 2 of the provider's streams |
| The exact picture | Found by the stream's own timestamps (PTS), which live and the archive share on most channels. The clock picks the minute. On a channel whose archive has timestamps of its own, the clock also picks the picture, to within the provider's loose minute |
| Following live | One request. The provider keeps sending as its archive grows |
| Streams | One at a time. Any new stream, live or timeshift, opens only after the old one is closed: after a long pause, after a step that needs a new address, and on the return to live |
| The provider's clock | From the channel's guide: a programme's start as the provider writes it, against its Unix time. No time zone is guessed. (Planned first: `server_info` of the account call; the guide is already read for the banner) |
| Long pause without an archive (Phase 8) | The app writes the live stream to a file on the device and the player reads the file. On the desktop, mpv's own disk cache if D5-1 proves it |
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
  7 s after it. On the 3 channels of this test live and the archive carried
  the same timestamps; D4-3 found channels where they do not (see D4-3).
- The current minute as the start gives an empty answer. One minute back works.
- One channel is 5.8 Mbit/s: 44 MB a minute.
- The stream server accepts the identities of Media3 and mpv and rejects
  `okhttp`. The account allows 3 streams at once.

### Measured with mpv (D4-1)

On 2026-11-29, with mpv 0.41 on Linux, outside the app, with the options the
app's library (`media_kit`) gives it: the cache on disk, and a cache limit of
32 MiB (`demuxer-max-bytes`). Unless a line says otherwise, a result is from
one channel and one run.

- **The network timeout.** The library sets 5 s. The provider sends a live
  channel in parts of about 6 s with nothing between them, so mpv ended each
  of 6 live channels within 20 s. At 60 s, mpv's own default, 2 of the 6
  channels were measured again and played on. Every measurement below is at
  60 s; the app got 60 s in pull request #215.
- **The paused picture's timestamp.** With `rebase-start-time=no`, mpv's
  `time-pos` is the stream's own timestamp. On one channel the live picture
  was paused and its connection closed. 45 s later the timeshift stream from
  the minute before opened in 0.8 s, and an exact step to the paused timestamp
  showed that picture 1.5 s after the open, 0.000 s off. Play went on from it.
- **A timeshift stream with no end.** mpv reads the address as a file of
  known length unless the stream is opened as not seekable
  (`stream-lavf-o=seekable=0`): as a file it ends at the length it had at the
  open. Opened as not seekable it has no end: mpv played 113 s past the end
  it knew at first, and was still playing when the test stopped.
- **The newest picture.** `demuxer-cache-time` is the timestamp of the newest
  picture mpv holds. On the 5 live channels sampled it grew by each part as the
  part arrived.
- **Steps in it.** mpv steps only inside the part it holds; each step took
  0.1 s. A step past that part does nothing. Of a window that began 90 minutes
  earlier, mpv took 21 minutes ahead of the picture (784 MB on disk, in 10 s)
  and then read on only as the picture moved.
- **The 21 minutes are the cache limit.** `demuxer-max-bytes` was 32 MiB. In
  both tests mpv stopped reading when its own count of the cache ahead of the
  picture reached 33.6 MB, which is 32 MiB. The file on disk then held 784 MB
  and 783 MB: about 23 times mpv's count. Why is not known, and D5-1 finds out.
  The channel of the steps test was not written down. The time the limit gives
  on a channel with another bit rate or frame rate is not measured; a channel
  with a higher bit rate may hold less than 21 minutes.
- **A paused live stream.** On a channel of 4.9 Mbit/s, mpv read on for
  21 minutes of the pause (783 MB on disk) and then stopped reading. The
  provider left the unread connection open for the 9 minutes that remained of
  the 30-minute pause. Play went on from the paused picture. The provider
  closed the stream 3 minutes after play began again; mpv played on from what
  it held.
- **The archive's delay behind live**, on 5 channels: from 15 s ahead of
  live's newest picture to 46 s behind it.

**Corrected in D4-3:** the measurements above gave mpv a cache folder. In the
app, mpv cannot make its cache on disk (`[lavf] Failed to create file cache.`)
and keeps the cache in memory. There the paused stream held 62 s, not
21 minutes, on channel 17734, and mpv then stopped reading. The 21 minutes
below are mpv outside the app only.

What this settles for the desktop app:

- O3: in the app, mpv holds about a minute of a paused live stream (see the
  correction above). That is too short, so channels without an archive get no
  pause (decided on 2026-11-29).
- A step past the part mpv holds opens a new timeshift address, from the
  minute before the picture wanted.
- The timeshift stream of a paused channel opens as not seekable, and its
  timestamps are read with `rebase-start-time=no`.

### Measured in D4-3

On 2026-11-29, with mpv 0.41 and, where a line says so, in the app window.

- **Not every archive shares live's timestamps.** On 16 archive channels,
  13 did, to within 46 s of live's newest picture. The archive of the other 3
  was 18 minutes, 3.3 hours and 4.5 hours away from live's timestamps.
- **The archive's delay behind live**, on 12 channels with shared timestamps:
  from 23 s ahead of live's newest picture to 46 s behind it.
- **Reaching the archive's newest picture.** A window from 1 to 10 minutes
  back reached it within 0.5 to 3.5 s of the open, on one channel.
- **The end of a window on air.** A 2-minute window from the minute before
  ended after 120 s of video (one channel, one run).
- **Finding the picture with mpv's cache in memory.** The cache limit stops
  mpv short of a picture more than about a minute into the window. Raised to
  512 MiB for the search only and set back after, mpv held the picture in
  1.6 s and the step to it was exact (0.000 s off). Played on, mpv then kept
  about 100 s of the stream.
- **In the app window**, on channel 17734: paused, the window hidden for
  250 s, shown again: the archive opened on the paused picture, paused. Play
  went on from it; a step back 30 s and a step forward 30 s landed where
  asked; steps forward reached live.
- **The same address twice.** A step back can open the window that is already
  open. mpv reports the old stream's pictures until the new one has opened, so
  the old stream is stopped first.

### Measured with Media3 (P7-1)

On 2026-11-29, on the TV streamer (GO710FR, Android TV 14), with Media3
1.11.1 as the app builds it, outside the app's screens. Channel 17734, one
run each.

- **The paused picture's timestamp.** Media3 counts positions from the
  stream's first picture. Given a TS extractor with a timestamp adjuster of
  its own, the app can read the stream's own timestamp: the position less the
  adjuster's offset. With `TimestampAdjuster.MODE_NO_OFFSET` the positions are
  the timestamps themselves, as live gives them.
- **How long Media3 holds a paused live stream:** 50 s, its default buffer
  limit (`DefaultLoadControl`); then it stops reading. After a pause of
  3 minutes, play went on from the paused picture: the provider had not closed
  the unread connection.
- **The archive as a stream with no end** (a plain request) cannot be stepped
  in: Media3 takes it as live and not seekable, a seek does nothing, and it
  plays from the window's start.
- **The archive as a file** (asked with `Range: bytes=0-`): Media3 knows its
  length (from the window's start to the request) and can seek in it.
  - With positions from the stream's start, a seek to the paused picture's
    timestamp, less the archive's first one, landed 0.000 s off, 2.7 s after
    the request.
  - Steps of 30 s back and forward and 60 s forward each landed where asked,
    in 1.2 to 3.7 s. A step back past the window's start stopped at it.
  - Play went on past the length known at the open: 7 s past it when the test
    stopped, still playing. How long it goes on is not measured.
  - With raw timestamps (`MODE_NO_OFFSET`) the seeks and the length did not
    agree, so the archive keeps positions from its start.
- **The TV remote** (GOTV RCU, key map `Vendor_0525_Product_0001.kl`) has no
  play or pause key: the D-pad, OK, Back, Home, volume, channel up and down,
  and the numbers. So O1: a pause is OK held (changed on 2026-12-02 to a short
  OK; see O1 in section 3).

What this settles for the TV app: a pause holds 50 s in Media3, about as
long as mpv's memory held (62 s); past that, channels with an archive play on
from the archive as a file asked with a range, found by the timestamp as
above. Media3 stops reading at 50 s but leaves the connection open, so a
paused channel still holds one of the provider's 3 streams. Channels without
an archive get no pause on the TV until Phase 8 keeps it on the device (O3).

### Checked in the TV app (P7-2, P7-3)

On 2026-11-29, on the streamer, channel 9 (Keshet 12). The streamer hides
the screen from screenshots, so the banner was read from a UI dump and the
play state from the audio service.

- OK held paused live; a short OK on live still opened the channel list; on
  a channel without an archive OK held opened the list and did not pause.
- After a pause of 90 s, OK played on from the live stream; Back returned to
  live.
- Paused 3:20 behind live, a step back opened the archive 4:07 behind (the
  step and the time between the two readings), OK played it, and a step
  forward moved 30 s.
- A step back 30 s after a pause, when the archive may not hold that picture
  yet, opened it at the newest picture it surely holds, 2:10 behind live.
- Paused, the app went to the TV's Home for 40 s and came back on the archive
  at the same picture, paused. Steps forward reached live.

### Measured on the TV for Phase 8 (P8-1)

On 2026-11-29, on the streamer (19 GB free, 2 GB of memory), with Media3
1.11.1 and throwaway code, channel 3345. One run each.

- **Writing the stream.** The app's own stream reader wrote the live channel to
  a file in the app's cache folder as it came: 44 to 46 MB a minute, with no
  gap through a pause of 4 minutes.
- **Playing the file as it grows.** Media3 played the file through a data
  source that waits at the file's end for more. Paused for 4 minutes, play
  went on from the paused picture. With no length the file cannot be stepped
  in: a step of 30 s went to its start.
- **The file with its length.** Opened with the length it had then, Media3
  knew the file's duration and could seek: to the paused picture exactly in
  331 ms, steps of 30 s, -30 s and 60 s landed where asked (the extra 2 s are
  the play between a step and its reading), and at that length it ended. So the
  file is opened again, with its new length, at the picture it ended on; that
  reopening itself was not measured here.
- **Memory is not the way.** The streamer has 2 GB of memory for everything,
  and an hour is about 2.7 GB.

What this settles for the TV (O2): the pause on a channel without an archive
is kept in a file on the streamer, up to an hour, as on the desktop. The
pause is offered only while the device has room for the hour (a choice, not a
measurement; P8-2 sets the room needed).

### Not measured

- Media3: how long the archive plays on past the length known at the open.
- P8-1: other channels and bit rates, a pause longer than 4 minutes, and a
  file of a full hour.
- The TV app: the live stream ending during a pause, the 3 channels whose
  archive has its own timestamps (the clock places the picture there, to
  within the provider's loose minute), and a pause longer than the archive's
  2-hour window.

For mpv, D5-1 measured its disk cache (below). Still not measured: what
happens when the disk is full, and a timeshift stream followed for longer
than the 2 minutes of D4-1. In the app window, a pause of an hour on a
channel without an archive played on by itself at the hour, as O2 says; the
provider had closed the stream after 5.6 minutes (see Known costs).

### Measured in D5-1

On 2026-11-29, with mpv 0.41 outside the app, then in the app window.

- **Why the cache was in memory.** mpv keeps its cache on disk only in a
  folder that exists, and in the app it had none. With a folder of the app's
  own (`~/.cache/wtv/mpv` on Linux, `~/Library/Caches/com.wtv.desktop/mpv` on
  the Mac) the cache is on disk.
- **A paused live channel on disk.** On channel 17734, paused for 15 minutes:
  mpv held 60 s more of the stream each minute, with no gap, and wrote 36 MB a
  minute to disk. Play went on from the paused picture, and a step to a
  minute after it landed there.
- **mpv's count.** Against its cache limit mpv counted 1.6 MB a minute, while
  36 MB a minute went to disk. The app lets a live stream count up to 256 MiB:
  on this channel 2.7 hours, more than the hour of O2.
- **Nothing stays on disk.** mpv deletes its file as soon as it is made
  (`demuxer-cache-unlink-files=immediate`); the folder stayed empty, also
  after the stream closed.
- **In the app window**, on channel 17734 as a channel without an archive:
  paused for 3 minutes, the app held 201 s ahead of the picture (62 s before
  the folder), and play went on from the paused picture.

### Known costs

- Each part is built twice: Kotlin with Media3 on the TV, Flutter with mpv on
  the desktop.
- The provider sometimes closes a long live connection. In 4 of 8 runs of 4
  to 30 minutes on 2026-11-29 it closed one after 4 to 27 minutes, each time
  while the account had other streams open; the cause was not found, and a
  second connection to the same channel did not close the first. A paused
  channel without an archive then keeps only what came before the close:
  played on, that part plays to its end and live comes back, with the message.
  The hour of O2 is the most such a pause can last, not a promise.
- Play after a long pause opens a new stream: a short wait, as when catch-up
  starts.
- A paused channel holds one of the provider's 3 streams until its live
  connection closes.
- On the TV, a recording dropped while its connection is still opening keeps
  that connection until Media3's network timeout, so for a few seconds after
  Back and a new pause two streams of the account can be open.
- Returning to live skips the part the archive has not reached yet: up to 49 s
  on the channels measured (49 s in the first measurement, 46 s in D4-1).
- The stream's timestamps start again every 26.5 hours. This comes from the
  MPEG-TS format and was not measured. A pause across that moment cannot be
  matched by timestamp.

## 3. Open points

| # | Point | Decide by |
|---|---|---|
| O1 | Decided on 2026-11-29: the TV remote has no play or pause key (P7-1), so on live a short OK opens the channel list as today, and OK held for about a second pauses. Behind live a short OK plays and pauses, as in catch-up. **Changed 2026-12-02** (Shahar: the hold was not intuitive): a short OK pauses and plays, OK held opens the channel list | Settled |
| O2 | Decided on 2026-11-29: a pause on a channel without an archive lasts up to an hour (2.2 to 2.6 GB on disk on the channels measured), and then the picture plays on by itself. A full disk is not measured yet | Settled |
| O3 | Decided on 2026-11-29: no pause on channels without an archive until the pause is kept on disk. mpv in the desktop app held 62 s of a paused stream in memory, too short to be of use. Desktop: kept on disk since D5-2. TV: Phase 8 | Settled |

## 4. Work packages

Each work package is one GitHub issue, with the id in its title, and one pull
request. A phase is a milestone. These are the TV app's packages; the desktop
app's are D4-1 to D5-3 in `docs/PLAN-DESKTOP.md`.

### Phase 7 — Live pause

| Id | Work package |
|---|---|
| P7-1 | Proof, with throwaway code on the TV. It measures for Media3 what D4-1 measured for mpv, and checks the TV remote's keys (O1). Done on 2026-11-29: see Measured with Media3 (P7-1) |
| P7-2 | Pause on live channels with an archive; none on the others (O3). The pause key, the banner while paused and while behind live, Back to live, and the return to live with a message when the kept part runs out |
| P7-3 | Long pause on archive channels. The timeshift stream from the paused picture, exact by timestamp; steps back and forward; a step forward past the newest picture returns to live. A channel change and the app going to the background follow the catch-up rules |
| P7-4 | Release: the TV build on the Play internal test track |

### Phase 8 — Long pause without an archive

| Id | Work package |
|---|---|
| P8-1 | Proof on the streamer: Media3 playing a file that is still being written, the free space and the write speed. It decides O2 for the TV. Done on 2026-11-29: see Measured on the TV for Phase 8 (P8-1) |
| P8-2 | The live stream goes through a file on the device, and the pause lasts up to the O2 limit. The file is deleted on a channel change, on leaving the screen, at the limit, and at the app's next start |
| P8-3 | Release, as P7-4 |

## 5. Effect on the other plans

- **WTV-public** (`docs/PLAN-PUBLIC.md`). The long pause of Phase 7 needs each
  channel's archive days and the provider's timeshift address. The local
  catalog (G1-2, G1-3) keeps both for Xtream playlists. Channels of an M3U
  playlist have no archive: they get the pause kept on the device, up to an
  hour (Phase 8).
- **WTV-desktop** (`docs/PLAN-DESKTOP.md`). It gets two phases: Phase 4 for
  live pause and Phase 5 for the long pause without an archive. Its earlier
  work packages do not change.

## 6. Later

Not in this plan:

- Playing the programme on air from its start.
- Stepping back from live without pausing first.
- Keeping a pause across a channel change or a restart of the app.
