import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/widgets.dart';
import 'package:media_kit/media_kit.dart';
import 'package:media_kit_video/media_kit_video.dart';

import 'engine.dart';

/// mpv, through `media_kit`.
///
/// Streams are loaded with mpv's own `loadfile`, not the library's `open`:
/// that one writes the address (which holds the provider login) to a file in
/// the temporary folder. `loadfile replace` also closes the open stream before
/// it opens the next. So the library's `playing` and `completed` do not run;
/// this class reads mpv's state itself whenever mpv says something changed.
///
/// Never print a log line or an address from here: both hold the login.
class MpvEngine extends VideoEngine {
  MpvEngine() {
    MediaKit.ensureInitialized();
    _player = Player(
      configuration: const PlayerConfiguration(title: 'WTV', logLevel: MPVLogLevel.warn),
    );
    _controller = VideoController(_player);
    // The library starts its video output after the next frame, and every command waits for that:
    // ask for a frame, so a still screen does not hold the first stream back.
    WidgetsBinding.instance.ensureVisualUpdate();
    _player.stream.position.listen((_) {
      _gotPosition = _opened;
      if (_sought) _seeking = null;
      _readHeld();
    });
    _player.stream.duration.listen((_) {
      _gotLength = _opened;
      notifyListeners();
    });
    _player.stream.buffer.listen((_) => _gotNewest = _opened);
    _player.stream.tracks.listen(_onTracks);
    _player.stream.log.listen((log) {
      _messages.add(log.text);
      if (_messages.length > 20) _messages.removeAt(0);
    });
    _work = _setUp();
  }

  late final Player _player;
  late final VideoController _controller;

  NativePlayer get _mpv => _player.platform! as NativePlayer;

  // The engine's commands, one after another.
  late Future<void> _work;

  // The number of the stream wanted now; 0 before the first, and after a close a number no stream has.
  var _stream = 0;
  // A stream is wanted (opened and not closed).
  var _wanted = false;
  // mpv has taken the stream's address: its state is this stream's from here on.
  var _opened = false;
  String? _url;
  var _start = Duration.zero;
  // What is added to mpv's timestamps of this stream to put them on the time line asked for: see [_find].
  var _base = Duration.zero;
  var _gotPosition = false;
  var _gotLength = false;
  var _gotNewest = false;
  // Where a seek is going, until mpv reports a position after it: the time line does not jump back meanwhile.
  Duration? _seeking;
  var _sought = false;
  var _paused = false;
  var _started = false;
  var _waiting = true;
  var _ended = false;
  String? _failure;
  var _speed = 1.0;
  var _audio = const <MediaTrack>[];
  var _subtitles = const <MediaTrack>[];
  String? _audioTrack;
  String? _subtitleTrack;
  // mpv's last messages, for [failureReason] only. They quote the address: they never leave this class.
  final _messages = <String>[];

  Future<void> _setUp() async {
    for (final (name, value) in const [
      // A file's own default subtitle only: not the first track, not the system's language.
      ('subs-fallback', 'default'),
      ('subs-match-os-language', 'no'),
      // The end does not pause: after a seek back the film plays on.
      ('keep-open-pause', 'no'),
      // mpv's own default. The library sets 5 s, and the provider sends a live channel in parts of
      // about 6 s with nothing between them: at 5 s mpv ended each of the 6 channels measured within 20 s.
      ('network-timeout', '60'),
    ]) {
      await _mpv.setProperty(name, value);
    }
    // Read after the options above, none of which is it: the library's limit, for every stream but a kept one.
    _defaultBytes = await _mpv.getProperty('demuxer-max-bytes');
    // mpv keeps its cache on disk only in a folder that exists, and it has none of its own here.
    // Its files are deleted as soon as they are made (measured on Linux). Where a crash left one, as it may
    // on a system that does not delete an open file, it goes now: the folder is the app's own.
    try {
      final dir = _cacheDir();
      if (dir != null) {
        final folder = Directory(dir)..createSync(recursive: true);
        for (final file in folder.listSync().whereType<File>()) {
          try {
            file.deleteSync();
          } on FileSystemException {
            // Another copy of the app has it open.
          }
        }
        await _mpv.setProperty('demuxer-cache-dir', dir);
        _keepsOnDisk = true;
      }
    } catch (_) {
      // No folder: the cache stays in memory, and [keepsOnDisk] says so.
    }
    for (final name in const [
      'idle-active',
      'path',
      'core-idle',
      'eof-reached',
      'current-tracks/audio/id',
      'current-tracks/sub/id',
    ]) {
      await _mpv.observeProperty(name, (_) => _sync());
    }
  }

  void _queue(Future<void> Function() command) => _work = _work.then((_) => command()).catchError((Object _) {});

  @override
  int open(
    String url, {
    int startSecs = 0,
    bool stamped = false,
    ({Duration at, Duration fromStart})? from,
    bool keep = false,
  }) {
    final stream = ++_stream;
    _wanted = true;
    _opened = false;
    _url = url;
    _start = from?.at ?? Duration(seconds: startSecs);
    _base = Duration.zero;
    _oldest = null;
    _gotPosition = _gotLength = _gotNewest = false;
    // Until the engine is on the picture asked for, that picture is the position.
    _seeking = from?.at;
    _sought = false;
    _paused = _started = _ended = false;
    _waiting = true;
    _failure = null;
    // Each video starts at normal speed.
    _speed = 1.0;
    _audio = _subtitles = const [];
    _audioTrack = _subtitleTrack = null;
    _messages.clear();
    _queue(() async {
      // Replaced before its turn came: its stream is never opened.
      if (stream != _stream) return;
      await _mpv.setProperty('start', startSecs > 0 ? '$startSecs' : 'none');
      await _mpv.setProperty('rebase-start-time', stamped ? 'no' : 'yes');
      // Not as a file of known length: read that way, the archive of a programme on air ends where it ended at the open.
      await _mpv.setProperty('stream-lavf-o', from == null ? '' : 'seekable=0');
      // Paused while it reads up to the picture asked for: nothing before that picture is shown.
      await _mpv.setProperty('pause', from == null ? 'no' : 'yes');
      await _mpv.setProperty('speed', '1');
      // On disk only for a live channel: a film or a programme read that far ahead would take far more of
      // the provider's stream than is watched.
      final onDisk = keep && _keepsOnDisk;
      await _mpv.setProperty('cache-on-disk', onDisk ? 'yes' : 'no');
      await _mpv.setProperty('demuxer-max-bytes', onDisk ? '$_keepBytes' : _defaultBytes);
      final limit = from == null ? null : _defaultBytes;
      double? picture;
      try {
        if (limit != null) {
          await _mpv.setProperty('demuxer-max-bytes', '$_findBytes');
          // The stream before may have the same address, and mpv reports it until the new one has opened:
          // [_find] would read its pictures. So it is closed first, and the new one opens on an idle mpv.
          await _mpv.command(['stop']);
          for (var i = 0; i < 40 && await _mpv.getProperty('idle-active') != 'yes'; i++) {
            await Future<void>.delayed(const Duration(milliseconds: 50));
          }
          if (stream != _stream) return;
        }
        await _mpv.command(['loadfile', url, 'replace']);
        if (stream != _stream) return;
        // The command has run, and with it every message mpv sent before it: what comes now is this stream's.
        _opened = true;
        await _sync();
        if (from == null) return;
        picture = await _find(stream, from.at, from.fromStart);
      } finally {
        if (limit != null) await _mpv.setProperty('demuxer-max-bytes', limit);
      }
      if (stream != _stream || _failure != null) return;
      if (picture != null) await _mpv.command(['seek', picture.toStringAsFixed(3), 'absolute+exact']);
      // Not when a step was asked for meanwhile: that step is where the time line is going now.
      if (_seeking == from.at) {
        _sought = true;
        if (picture == null) _seeking = null;
      }
      if (!_paused) await _mpv.setProperty('pause', 'no');
      await _sync();
    });
    notifyListeners();
    return stream;
  }

  /// Reads the stream until mpv holds the picture `at`: mpv steps only inside the part it holds. Gives the
  /// picture's timestamp in the stream; null when [_findWait] passed without it, and the stream then plays
  /// from its first picture.
  ///
  /// Where the stream's timestamps are not on the time line of `at`, the picture is the one `fromStart` after
  /// the stream's first, and [_base] is set.
  Future<double?> _find(int stream, Duration at, Duration fromStart) async {
    final until = DateTime.now().add(_findWait);
    double? target;
    while (stream == _stream && _failure == null && DateTime.now().isBefore(until)) {
      final first = double.tryParse(await _mpv.getProperty('demuxer-start-time'));
      final held = double.tryParse(await _mpv.getProperty('demuxer-cache-time'));
      if (target == null && first != null) {
        final wanted = at.inMicroseconds / 1e6;
        final byClock = first + fromStart.inMicroseconds / 1e6;
        // The provider's minute is loose, so on one time line the two still differ, by less than a minute
        // where measured. Other time lines were more than a quarter of an hour apart.
        target = (wanted - byClock).abs() <= _sameLine.inSeconds ? wanted : byClock;
        _base = Duration(microseconds: ((wanted - target) * 1e6).round());
      }
      // A second more: the step needs the pictures around its target.
      if (target != null && held != null && held >= target + 1) return target;
      await Future<void>.delayed(const Duration(milliseconds: 100));
    }
    return null;
  }

  // Less than the screens wait before they call a stream stalled.
  static const _findWait = Duration(seconds: 15);
  static const _sameLine = Duration(minutes: 3);

  // The library's limit of what mpv reads ahead.
  var _defaultBytes = '${32 * 1024 * 1024}';

  @override
  bool get keepsOnDisk => _keepsOnDisk;
  var _keepsOnDisk = false;

  // What mpv may keep of a paused live channel, by its own count: on the channel measured that count grew
  // by 1.6 MB a minute while 36 MB a minute went to disk, so 2.7 hours, more than [keepFor]. On a channel of
  // a much higher bit rate it may run out first: mpv then stops reading the paused stream, and when the
  // provider closes it, what was kept plays to its end and the live screen returns to live with its message
  // (`_onEngine`, the stream ended while behind live). Not measured.
  static const _keepBytes = 256 * 1024 * 1024;

  // What mpv may hold while it looks for a picture: the stream from its start to the picture, up to 2 minutes
  // and more of a channel. Its usual limit is about one minute.
  static const _findBytes = 512 * 1024 * 1024;

  /// The app's own cache folder for mpv; null when the system names none.
  static String? _cacheDir() {
    final env = Platform.environment;
    final home = env['HOME'];
    if (Platform.isMacOS) return home == null ? null : '$home/Library/Caches/com.wtv.desktop/mpv';
    if (Platform.isWindows) return env['LOCALAPPDATA'] == null ? null : '${env['LOCALAPPDATA']}\\wtv\\mpv';
    final cache = env['XDG_CACHE_HOME'] ?? (home == null ? null : '$home/.cache');
    return cache == null ? null : '$cache/wtv/mpv';
  }

  @override
  void close(int stream) {
    if (stream != _stream || !_wanted) return;
    _wanted = _opened = false;
    // An open still waiting its turn is dropped: its stream would take one of the provider's places only to be stopped.
    _stream++;
    _queue(() => _mpv.command(['stop']));
    notifyListeners();
  }

  /// Reads mpv's state. mpv only says that something changed; the values are read here, as they are now.
  Future<void> _sync() async {
    if (!_opened) return;
    final stream = _stream;
    final idle = await _mpv.getProperty('idle-active');
    final path = await _mpv.getProperty('path');
    final coreIdle = await _mpv.getProperty('core-idle');
    final end = await _mpv.getProperty('eof-reached');
    final audio = await _mpv.getProperty('current-tracks/audio/id');
    final subtitle = await _mpv.getProperty('current-tracks/sub/id');
    if (stream != _stream || !_opened) return;
    if (idle == 'yes') {
      // No file after the address was taken: it did not open, or it broke.
      _failure ??= failureReason(_messages);
    } else if (path == _url) {
      // Until mpv is on this stream's address, the stream before it may still be closing.
      _ended = end == 'yes';
      _waiting = coreIdle != 'no';
      if (!_waiting) _started = true;
      _audioTrack = audio.isEmpty ? null : audio;
      _subtitleTrack = subtitle.isEmpty ? null : subtitle;
    }
    notifyListeners();
  }

  void _onTracks(Tracks tracks) {
    if (!_opened) return;
    bool real(String id) => id != 'auto' && id != 'no';
    _audio = [
      for (final (i, t) in tracks.audio.where((t) => real(t.id)).indexed)
        MediaTrack(
          t.id,
          trackLabel(i + 1, language: t.language, title: t.title, channels: t.channelscount ?? t.audiochannels),
          language: t.language,
        ),
    ];
    _subtitles = [
      for (final (i, t) in tracks.subtitle.where((t) => real(t.id)).indexed)
        MediaTrack(
          t.id,
          trackLabel(i + 1, language: t.language, title: t.title),
          language: t.language,
        ),
    ];
    _sync();
  }

  @override
  Duration get position => _seeking ?? (_gotPosition ? _player.state.position + _base : _start);

  @override
  Duration? get length => _gotLength && _player.state.duration > Duration.zero ? _player.state.duration : null;

  @override
  Duration? get oldest => _oldest;
  Duration? _oldest;
  var _heldAt = DateTime(0);

  /// Reads [oldest] from mpv's cache state, at most once a second: the start of the part held that holds the
  /// picture.
  Future<void> _readHeld() async {
    if (!_opened || DateTime.now().difference(_heldAt) < const Duration(seconds: 1)) return;
    _heldAt = DateTime.now();
    final stream = _stream;
    try {
      final state = jsonDecode(await _mpv.getProperty('demuxer-cache-state'));
      // mpv's own time line, as its ranges are; [_base] puts the result on the one asked for.
      final at = _player.state.position.inMicroseconds / 1e6;
      Duration? oldest;
      for (final range in (state as Map)['seekable-ranges'] as List) {
        final (start, end) = ((range as Map)['start'] as num, range['end'] as num);
        if (start <= at && at <= end) oldest = Duration(microseconds: (start * 1e6).round()) + _base;
      }
      // No part holds the picture: not known, so a step back asks the archive.
      if (stream == _stream) _oldest = oldest;
    } catch (_) {
      // Not known now: no state yet, or a stream with no cache.
    }
  }

  // mpv's `demuxer-cache-time`, which the library calls the buffer.
  @override
  Duration? get newest => _gotNewest ? _player.state.buffer + _base : null;

  @override
  bool get paused => _paused;

  @override
  bool get started => _started;

  @override
  bool get buffering => _wanted && _failure == null && !_ended && !_paused && _waiting;

  @override
  bool get ended => _ended;

  @override
  String? get failure => _failure;

  @override
  List<MediaTrack> get audioTracks => _audio;

  @override
  List<MediaTrack> get subtitleTracks => _subtitles;

  @override
  String? get audioTrack => _audioTrack;

  @override
  String? get subtitleTrack => _subtitleTrack;

  @override
  double get speed => _speed;

  void _set(String name, String value) => _queue(() async {
    await _mpv.setProperty(name, value);
    await _sync();
  });

  @override
  void play() {
    _paused = false;
    _set('pause', 'no');
    notifyListeners();
  }

  @override
  void pause() {
    _paused = true;
    _set('pause', 'yes');
    notifyListeners();
  }

  @override
  void seek(Duration to) {
    _seeking = to;
    _sought = false;
    // shortcut: a seek mpv refuses is not told apart, so while paused the time line stays on `to` until playback moves on.
    _queue(() async {
      await _mpv.command(['seek', ((to - _base).inMilliseconds / 1000).toStringAsFixed(3), 'absolute']);
      _sought = _seeking == to;
    });
    notifyListeners();
  }

  @override
  void setSpeed(double speed) {
    _speed = speed;
    _set('speed', '$speed');
    notifyListeners();
  }

  @override
  void setAudioTrack(String id) => _set('aid', id);

  @override
  void setSubtitleTrack(String? id) => _set('sid', id ?? 'no');

  // shortcut: subtitles are the library's text over the picture, so picture subtitles (PGS, DVD) do not show;
  // switch the library to libass drawing if a title needs them.
  @override
  Widget view() => ExcludeFocus(
    child: IgnorePointer(
      child: Video(controller: _controller, controls: NoVideoControls),
    ),
  );
}
