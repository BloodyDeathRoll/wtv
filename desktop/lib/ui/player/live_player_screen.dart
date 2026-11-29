import 'dart:async';

import 'package:flutter/services.dart';
import 'package:intl/intl.dart' as intl;
import 'package:material_ui/material_ui.dart';

import '../../data/epg.dart';
import '../../data/live.dart';
import '../../data/provider_login.dart';
import '../../l10n/app_localizations.dart';
import '../../player/engine.dart';
import '../../services.dart';
import '../components/badges.dart';
import '../components/pressable.dart';
import '../live/number_entry.dart';
import '../theme.dart';
import 'player_screen.dart' show clock;

/// Live TV, full screen, like a TV box: Left and Right (and a keyboard's
/// channel keys) change channel within `channels`, wrapping at the ends; a
/// channel number typed on the number keys goes to that channel. The banner
/// (number, logo, name, and what is on now and next from the provider's short
/// guide) shows for [bannerFor] on every change; on a radio channel it stays.
/// Enter opens the channel list, Down what is on with the channel's guide.
/// Back leaves. Nothing is saved.
///
/// Pause, on every channel: Space and the keyboard's play key pause the live
/// picture and play it again. The picture is then behind live, and the screen
/// works as in catch-up (below): the banner shows how far behind, Left and
/// Right step, Enter pauses, and Back returns to live. So does a step forward
/// to the newest picture. While paused the engine keeps the stream on disk.
///
/// On a channel that keeps an archive, once the picture is [archiveLag] behind
/// live it comes from the provider's archive of the channel, found by its
/// timestamp: when the part the engine kept has played to its end, on a step
/// back or out of that part, and when the window is shown again. Where that
/// cannot be (no guide gives the provider's clock), the end of the part kept
/// returns to live, and the banner says so.
///
/// On a channel without an archive the pause lasts [keepFor] at most: then the
/// picture plays on by itself from where it was, and the banner says why.
/// Hidden, the window drops the pause, as the stream closes.
///
/// Catch-up, on channels that keep an archive: Up opens the earlier
/// programmes; one chosen plays from its start in place of the live picture.
/// Then Left and Right (and the rewind and fast-forward keys) move
/// [catchupStep], or [catchupHeldStep] a step while held; Enter pauses or
/// plays; the banner shows where in the programme it is, and stays while
/// paused. Back (or a channel change) returns to live.
///
/// The mouse: moving it shows the banner, a click on the picture pauses and
/// plays, a click on the banner opens the channel list, and the rows of a
/// panel can be clicked.
class LivePlayerScreen extends StatefulWidget {
  const LivePlayerScreen({
    super.key,
    required this.channels,
    required this.start,
    required this.login,
    required this.firstFocus,
    required this.all,
    this.now = DateTime.now,
  }) : assert(channels.length > 0, 'A live page needs at least one channel');

  /// The channels Left and Right move through, and the one to start on.
  final List<Channel> channels;
  final int start;
  final ProviderLogin login;
  final FocusNode firstFocus;

  /// Every channel the user can watch, for a number typed that is not in `channels`.
  final List<Channel> all;

  /// The clock a pause is measured by; the tests set it.
  final DateTime Function() now;

  @override
  State<LivePlayerScreen> createState() => _LivePlayerScreenState();
}

/// The full-screen panels: earlier programmes (Up), what is on with the guide (Down), the channel list (Enter).
enum _Panel { earlier, guide, channels }

class _LivePlayerScreenState extends State<LivePlayerScreen> {
  final VideoEngine _engine = services.engine;
  // The channels Left and Right move through: the group watched from, or all of them after a number jump outside it.
  late List<Channel> _list = widget.channels;
  late int _index = widget.start.clamp(0, widget.channels.length - 1);
  int? _stream;
  String? _error;
  var _banner = true;
  Timer? _bannerTimer;
  Timer? _stall;
  late final Timer _clock;
  late final Timer _ticker;
  // The channel's guide, read again each time the banner shows: what is on changes.
  var _guide = const <Programme>[];
  int? _guideFor;
  var _guideRun = 0;
  var _now = _nowSecs();
  // The past programme playing instead of live, if any.
  Programme? _catchup;
  // Live, but behind it: the viewer paused, and the picture comes from the part the engine holds.
  var _behind = false;
  // How far behind: see [_measure].
  var _gap = Duration.zero;
  // On a channel with an archive, from the first pause: the newest picture live had then, and the clock then.
  // Live and the archive carry the same timestamps, so this puts any picture of either on the clock.
  ({Duration pts, DateTime at})? _edge;
  // Where the last stream of the archive that played to its end ended: the next one must get further.
  Duration? _endedAt;
  // Live came back because the part the engine kept ran out: the banner says so until it goes.
  var _ranOut = false;
  // The pause on a channel without an archive reached [keepFor], and the picture played on: the banner says so.
  var _limited = false;
  _Panel? _panel;
  var _panelList = const <Programme>[];
  var _panelLoading = false;
  var _panelFailed = false;
  var _panelRun = 0;
  // The panel's row that takes the focus: its first, or the channel watched.
  final _panelFocus = FocusNode();
  late final _numbers = NumberEntry(_onNumber);
  var _wasBuffering = false;
  var _wasEnded = false;
  var _wasPaused = false;
  var _downAt = Duration.zero;
  var _lastStepAt = Duration.zero;

  Channel get _channel => _list[_index];

  /// Not the live picture: a past programme, or live after a pause.
  bool get _shifted => _catchup != null || _behind;

  @override
  void initState() {
    super.initState();
    _engine.addListener(_onEngine);
    _clock = Timer.periodic(guideTick, (_) => _tick());
    // The time bar moves while it shows.
    _ticker = Timer.periodic(positionTick, (_) {
      // Also with the banner down: the next banner shows the same number.
      _measure();
      if (_behind && _engine.paused && _channel.archiveDays == 0 && _gap >= keepFor) {
        // The engine keeps no more of a channel without an archive: the picture plays on, nothing is lost.
        _engine.play();
        _limited = true;
        _showBanner(read: false);
      }
      if (_banner && _shifted) setState(() {});
    });
    _play();
    _showBanner();
    _lifecycle = AppLifecycleListener(onHide: _hidden, onShow: _shownAgain);
  }

  late final AppLifecycleListener _lifecycle;

  /// Where catch-up was when the window was hidden; null while not hidden.
  Duration? _hiddenAt;

  /// As on the TV: the stream stops while the window is hidden (minimised). Live comes back
  /// at the live edge, catch-up where it was. So does a pause on a channel with an archive.
  void _hidden() {
    final stream = _stream;
    if (stream == null) return;
    _hiddenAt = _engine.position;
    _engine.close(stream);
    _stream = null;
  }

  void _shownAgain() {
    final at = _hiddenAt;
    if (at == null) return;
    _hiddenAt = null;
    // Behind live, the archive from the picture; else catch-up where it was, or live.
    if (_behind && _shift(at)) return _showBanner();
    _play(startSecs: _catchup != null ? at.inSeconds : 0);
  }

  @override
  void dispose() {
    _lifecycle.dispose();
    _engine.removeListener(_onEngine);
    if (_stream case final stream?) _engine.close(stream);
    for (final timer in [_clock, _ticker, _bannerTimer, _stall]) {
      timer?.cancel();
    }
    _numbers.dispose();
    _panelFocus.dispose();
    super.dispose();
  }

  /// Opens the channel's stream: the programme chosen from its archive, or live.
  void _play({int startSecs = 0}) {
    final shifted = switch (_catchup) {
      final programme? => timeshiftUrl(widget.login, _channel.extId, programme),
      null => null,
    };
    // No address for the programme (the list holds only those with one): live, and shown as live.
    if (shifted == null) _catchup = null;
    final url = shifted ?? streamUrl(widget.login, StreamKind.live, _channel.extId, 'ts');
    _fresh();
    // A new stream starts at the live picture: the pause is dropped.
    _behind = _ranOut = _limited = false;
    _gap = Duration.zero;
    _edge = _endedAt = null;
    // A live channel with an archive plays by the stream's own timestamps: its archive is found by them.
    _stream = _engine.open(
      url,
      startSecs: startSecs,
      stamped: shifted == null && _channel.archiveDays > 0,
      keep: shifted == null,
    );
    _onEngine();
  }

  /// Before a stream opens: what the screen knew of the stream before it is dropped.
  void _fresh() {
    _error = null;
    _stall?.cancel();
    _wasBuffering = _wasEnded = _wasPaused = false;
  }

  /// Behind live on a channel with an archive: opens the archive at the picture `to`, paused if the picture is.
  /// False when it cannot: the channel keeps no archive, the provider's clock is not known (no guide), or
  /// `to` is so new that the archive may not hold it yet. Live is then the way on.
  bool _shift(Duration to) {
    final edge = _edge;
    final offset = providerClockOffset(_guide);
    if (edge == null || offset == null) return false;
    // When `to` was the newest picture of live.
    final aired = edge.at.add(to - edge.pts);
    if (widget.now().difference(aired) < archiveLag) return false;
    final paused = _engine.paused;
    _fresh();
    // The start of a window is a whole minute and not exact: the minute before holds the picture.
    final start = aired.millisecondsSinceEpoch ~/ 60000 * 60 - 60;
    final fromStart = aired.difference(DateTime.fromMillisecondsSinceEpoch(start * 1000));
    _stream = _engine.open(
      liveShiftUrl(widget.login, _channel.extId, start, offset),
      stamped: true,
      from: (at: to, fromStart: fromStart),
    );
    if (paused) _engine.pause();
    _onEngine();
    return true;
  }

  void _onEngine() {
    if (!mounted) return;
    final e = _engine;
    if (e.ended && !_wasEnded) {
      _wasEnded = true;
      if (_catchup != null) {
        // A past programme played to its end: back to live.
        return _toLive();
      }
      if (_behind) {
        // The provider closed the stream during the pause, and the part the engine kept played to its end.
        // Or the archive's window did. With an archive the picture goes on from there, on the next window;
        // not from a stream that ended before it played or got no further than the last, which would end again.
        final last = _endedAt;
        _endedAt = e.position;
        if (e.started && (last == null || e.position > last + catchupEndMargin) && _shift(e.position)) {
          return _showBanner();
        }
        return _toLive(ranOut: true);
      }
      // A live stream has no end: the provider closed it.
      _error = _ended;
    }
    _wasEnded = e.ended;
    if (e.failure != null) _error = e.failure;
    if (e.buffering != _wasBuffering) {
      _wasBuffering = e.buffering;
      _stall?.cancel();
      // A stream that never starts shows no error of its own: after a while it counts as failed.
      if (e.buffering) _stall = Timer(stallAfter, () => setState(() => _error = stalled));
    }
    // A stall that ends: the picture is back, so the failed banner goes (after its usual few seconds).
    if (!e.buffering && e.started && _error == stalled) {
      _error = null;
      _showBanner();
    }
    _measure();
    // The banner stays while paused, and goes soon after playing again.
    if (e.paused != _wasPaused) {
      _wasPaused = e.paused;
      _showBanner(read: false);
    }
    setState(() {});
  }

  /// Shows the banner, for [bannerFor]; `read`: with the guide read again.
  void _showBanner({bool read = true}) {
    _bannerTimer?.cancel();
    _banner = true;
    _now = _nowSecs();
    if (!_channel.isRadio && !(_shifted && _engine.paused)) {
      _bannerTimer = Timer(bannerFor, () => setState(() => _banner = _ranOut = _limited = false));
    }
    if (read) _readGuide();
    if (mounted) setState(() {});
  }

  /// A nicety: without a guide the banner shows the channel only.
  Future<void> _readGuide() async {
    final run = ++_guideRun;
    final channel = _channel;
    if (_guideFor != channel.id) {
      _guide = const [];
      _guideFor = channel.id;
    }
    try {
      final guide = await shortEpg(services.http, widget.login, channel.extId);
      if (mounted && run == _guideRun) setState(() => _guide = guide);
    } on Exception catch (e) {
      debugPrint('No guide for the channel: $e');
    }
  }

  /// The banner's clock: while it is up (on radio it stays), the line and the bar move on.
  void _tick() {
    if (!_banner) return;
    setState(() => _now = _nowSecs());
    // The programme on air ended: the guide is read again for the one after.
    if (_guide.isNotEmpty && nowAndNext(_guide, _now).$1 == null) _readGuide();
  }

  void _move(int step) {
    _catchup = null;
    _index = (_index + step) % _list.length;
    _play();
    _showBanner();
  }

  void _toLive({bool ranOut = false}) {
    _catchup = null;
    _play();
    _ranOut = ranOut;
    _showBanner();
  }

  void _toggle() {
    if (_engine.paused) {
      _engine.play();
    } else if (_catchup == null && _channel.archiveDays == 0 && (!_engine.keepsOnDisk || (_behind && _gap >= keepFor))) {
      // A channel without an archive pauses only on disk, and for [keepFor] at most: that says so.
      if (_behind) _limited = true;
    } else if (_catchup != null || _engine.started) {
      // A live channel that has not started has no picture to pause on.
      // Live, paused: from here the picture is behind live.
      if (_catchup == null && !_behind) {
        _behind = true;
        _edge = (pts: _engine.newest ?? _engine.position, at: widget.now());
      }
      _engine.pause();
    }
    _showBanner();
  }

  /// Sets [_gap]: how far the picture is behind live, by the clock since the pause. Not by the newest picture
  /// the engine holds: it does not hold the archive's stream up to live, and stops reading a paused live
  /// stream when its cache is full.
  void _measure() {
    final edge = _edge;
    if (!_behind || edge == null) return;
    final gap = widget.now().difference(edge.at) - (_engine.position - edge.pts);
    _gap = gap > Duration.zero ? gap : Duration.zero;
  }

  /// A number typed goes to that channel, from wherever the screen is.
  bool _onNumber(int number) {
    final found = channelByNumber(number, _list, widget.all);
    if (found == null) return false;
    final (list, index) = found;
    // The same channel keeps its programme.
    final same = list[index].id == _channel.id;
    _closePanel();
    _list = list;
    _index = index;
    if (!same) {
      _catchup = null;
      _play();
    }
    _showBanner();
    return true;
  }

  /// Catch-up, and live after a pause: back or forward a step, a bigger one once the key has been held
  /// [heldAfter]. False at the live picture.
  bool _seek(KeyEvent event, {required bool forward}) {
    if (!_shifted) return false;
    if (event is KeyUpEvent) return true;
    final now = event.timeStamp;
    if (event is KeyDownEvent) {
      _downAt = now;
    } else if (now - _lastStepAt < catchupStepGap) {
      // A held key repeats many times a second: the steps are spaced out.
      return true;
    }
    _lastStepAt = now;
    final e = _engine;
    final held = now - _downAt >= heldAfter;
    if (_catchup == null) {
      // Behind live the engine steps only inside the part it holds, about a minute each way, and a step past
      // that part does nothing. So a step out of it, and a step after a failed read, are a new stream: the
      // archive from there, if the picture is in it. If not, a step forward is live again, and a step back is
      // left to the engine, which stops at the oldest picture it holds.
      final to = nextPosition(e.position, null, forward: forward, held: held);
      final newest = e.newest;
      final oldest = e.oldest;
      final failed = e.failure != null;
      final out = forward ? newest == null || to >= newest - catchupEndMargin : oldest == null || to < oldest;
      if (failed || out) {
        if (_shift(to)) {
          _showBanner();
          return true;
        }
        if (failed || forward) {
          _toLive();
          return true;
        }
      }
      _gap = Duration.zero;
      e.seek(to);
      _showBanner();
      return true;
    }
    final to = nextPosition(e.position, e.length, forward: forward, held: held);
    if (e.failure != null) {
      // After a failed read the stream is closed: a step tries again from the new place.
      _play(startSecs: to.inSeconds);
    } else if (to != e.position) {
      e.seek(to);
    }
    _showBanner();
    return true;
  }

  KeyEventResult _onKey(FocusNode node, KeyEvent event) {
    if (_numbers.key(event)) return KeyEventResult.handled;
    // With a panel open, its list has the keys.
    if (_panel != null) return KeyEventResult.ignored;
    final down = event is KeyDownEvent;
    final shifted = _shifted;
    final key = event.logicalKey;
    switch (key) {
      case LogicalKeyboardKey.arrowRight || LogicalKeyboardKey.arrowLeft:
        final forward = key == LogicalKeyboardKey.arrowRight;
        // Left and Right change channel; in catch-up and behind live they move through the programme.
        // A held key changes channel once: each change opens a stream at the provider.
        if (!_seek(event, forward: forward) && down) _move(forward ? 1 : -1);
      case LogicalKeyboardKey.channelUp || LogicalKeyboardKey.channelDown:
        if (down) _move(key == LogicalKeyboardKey.channelUp ? 1 : -1);
      case LogicalKeyboardKey.arrowUp:
        if (down) _channel.archiveDays > 0 ? _open(_Panel.earlier) : _showBanner();
      case LogicalKeyboardKey.arrowDown:
        if (down) _open(_Panel.guide);
      case LogicalKeyboardKey.enter || LogicalKeyboardKey.numpadEnter || LogicalKeyboardKey.select:
        if (down) shifted ? _toggle() : _open(_Panel.channels);
      case LogicalKeyboardKey.space || LogicalKeyboardKey.mediaPlayPause:
        if (down) _toggle();
      case LogicalKeyboardKey.info:
        if (down) shifted ? _toggle() : _showBanner();
      // The keyboard's own play and pause keys set the state rather than toggle it.
      case LogicalKeyboardKey.mediaPlay || LogicalKeyboardKey.mediaPause:
        if (!down) return KeyEventResult.handled;
        // As on the TV: the banner shows even when the key changes nothing.
        if (_engine.paused == (key == LogicalKeyboardKey.mediaPlay)) {
          _toggle();
        } else {
          _showBanner();
        }
      case LogicalKeyboardKey.mediaFastForward || LogicalKeyboardKey.mediaRewind:
        if (!_seek(event, forward: key == LogicalKeyboardKey.mediaFastForward)) return KeyEventResult.ignored;
      default:
        return KeyEventResult.ignored;
    }
    return KeyEventResult.handled;
  }

  /// Opens a panel; its list is read now (the channel list is at hand).
  Future<void> _open(_Panel kind) async {
    final run = ++_panelRun;
    final wait = kind != _Panel.channels;
    setState(() {
      _panel = kind;
      _panelList = const [];
      _panelFailed = false;
      // From the first frame, not "nothing to show".
      _panelLoading = wait;
    });
    void focusRow() => WidgetsBinding.instance.addPostFrameCallback((_) {
      if (mounted && run == _panelRun && _panelFocus.context != null) _panelFocus.requestFocus();
    });
    if (!wait) return focusRow();
    final http = services.http;
    final id = _channel.extId;
    try {
      final list = kind == _Panel.earlier
          ? await archive(http, widget.login, id, _nowSecs())
          : await shortEpg(http, widget.login, id, limit: guideLimit);
      if (!mounted || run != _panelRun) return;
      setState(() {
        _panelList = list;
        _panelLoading = false;
      });
      focusRow();
    } on Exception {
      if (!mounted || run != _panelRun) return;
      setState(() {
        _panelFailed = true;
        _panelLoading = false;
      });
    }
  }

  void _closePanel() {
    if (_panel == null) return;
    // A list still on its way is dropped.
    _panelRun++;
    setState(() => _panel = null);
    widget.firstFocus.requestFocus();
  }

  /// Back: off the panel, then from catch-up or a pause to live, then out.
  void _back() {
    if (_panel != null) {
      _closePanel();
    } else if (_shifted) {
      _toLive();
    } else {
      // The app frame's Back, above this page.
      Actions.invoke(context, const DismissIntent());
    }
  }

  @override
  Widget build(BuildContext context) {
    final e = _engine;
    final channel = _channel;
    final catchup = _catchup;
    final error = _error;
    return Actions(
      actions: {DismissIntent: CallbackAction<DismissIntent>(onInvoke: (_) => _back())},
      child: Focus(
        focusNode: widget.firstFocus,
        // Not a stop for the arrow keys: in a panel they stay on its rows.
        skipTraversal: true,
        onKeyEvent: _onKey,
        child: MouseRegion(
          cursor: _banner || _panel != null ? SystemMouseCursors.basic : SystemMouseCursors.none,
          onHover: (_) {
            if (!_banner && _panel == null) _showBanner();
          },
          child: Stack(
            fit: StackFit.expand,
            children: [
              GestureDetector(
                behavior: HitTestBehavior.opaque,
                onTap: _panel != null ? null : _toggle,
                child: ColoredBox(color: Colors.black, child: e.view()),
              ),
              if (e.buffering && error == null)
                const Center(
                  child: SizedBox.square(
                    dimension: 36,
                    child: CircularProgressIndicator(color: WtvColors.textPrimary, strokeWidth: 3),
                  ),
                ),
              // Not under a panel: it would show through.
              if ((_banner || error != null) && _panel == null)
                _Banner(
                  channel,
                  error: error,
                  onAir: catchup != null ? (catchup, null) : nowAndNext(_guide, _now),
                  now: _now,
                  // The stream's own length once known; the guide's until then.
                  place: catchup == null
                      ? null
                      : (position: e.position, length: e.length ?? Duration(seconds: catchup.end - catchup.start), paused: e.paused),
                  behind: _behind ? (by: _gap, paused: e.paused) : null,
                  ranOut: _ranOut,
                  limited: _limited,
                  onTap: () => _open(_Panel.channels),
                  onPicture: _toggle,
                ),
              switch (_panel) {
                _Panel.earlier => _EarlierPanel(
                  channel,
                  _panelList,
                  loading: _panelLoading,
                  failed: _panelFailed,
                  first: _panelFocus,
                  onPlay: (programme) {
                    _closePanel();
                    _catchup = programme;
                    _play();
                    _showBanner();
                  },
                ),
                _Panel.guide => _GuidePanel(channel, _panelList, playing: catchup, loading: _panelLoading, failed: _panelFailed, first: _panelFocus),
                _Panel.channels => _ChannelsPanel(
                  _list,
                  _index,
                  current: _panelFocus,
                  onPick: (i) {
                    _closePanel();
                    // The same channel keeps its programme.
                    if (i != _index) {
                      _catchup = null;
                      _index = i;
                      _play();
                    }
                    _showBanner();
                  },
                ),
                null => const SizedBox.shrink(),
              },
              NumberOverlay(_numbers),
            ],
          ),
        ),
      ),
    );
  }
}

/// A panel over the whole picture, dark enough to read on but letting the programme show through.
class _FullPanel extends StatelessWidget {
  const _FullPanel({required this.children});

  final List<Widget> children;

  @override
  Widget build(BuildContext context) => Container(
    color: const Color(0xD9000000),
    padding: const EdgeInsets.symmetric(horizontal: 96, vertical: 48),
    child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: children),
  );
}

/// A row of a panel: light when focused, marked when `selected`. `leading` gets the row's text colour.
class _PanelRow extends StatelessWidget {
  const _PanelRow(this.headline, {required this.onPressed, this.leading, this.supporting, this.supportingLines = 1, this.selected = false, this.focusNode});

  final String headline;
  final VoidCallback onPressed;
  final Widget Function(Color color)? leading;
  final String? supporting;
  final int supportingLines;
  final bool selected;
  final FocusNode? focusNode;

  @override
  Widget build(BuildContext context) => Pressable(
    onPressed: onPressed,
    focusNode: focusNode,
    selected: selected,
    builder: (context, focused) {
      final text = Theme.of(context).textTheme;
      final color = focused ? WtvColors.background : WtvColors.textPrimary;
      return Container(
        padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
        decoration: BoxDecoration(
          color: focused
              ? WtvColors.textPrimary
              : selected
              ? WtvColors.chip
              : null,
          borderRadius: BorderRadius.circular(8),
        ),
        child: Row(
          spacing: 16,
          children: [
            ?leading?.call(color),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                mainAxisSize: MainAxisSize.min,
                children: [
                  ContentText(headline, style: text.titleMedium!.copyWith(color: color), maxLines: 1),
                  if (supporting != null)
                    ContentText(supporting!, style: text.bodySmall!.copyWith(color: color.withValues(alpha: 0.7)), maxLines: supportingLines),
                ],
              ),
            ),
          ],
        ),
      );
    },
  );
}

Widget _note(BuildContext context, String message, {bool muted = false}) =>
    Text(message, style: Theme.of(context).textTheme.bodyLarge!.copyWith(color: muted ? WtvColors.textMuted : WtvColors.textSecondary));

Widget _rows(int count, Widget Function(int i) row) => Expanded(
  child: ListView.separated(
    padding: const EdgeInsets.only(bottom: 40),
    itemCount: count,
    separatorBuilder: (_, _) => const SizedBox(height: 6),
    itemBuilder: (_, i) => row(i),
  ),
);

/// The earlier programmes of a catch-up channel, newest first. Enter plays one; Back closes.
class _EarlierPanel extends StatelessWidget {
  const _EarlierPanel(this.channel, this.programmes, {required this.loading, required this.failed, required this.first, required this.onPlay});

  final Channel channel;
  final List<Programme> programmes;
  final bool loading;
  final bool failed;
  final FocusNode first;
  final ValueChanged<Programme> onPlay;

  @override
  Widget build(BuildContext context) {
    final l = AppLocalizations.of(context)!;
    final text = Theme.of(context).textTheme;
    final day = intl.DateFormat('EEE d.M', Localizations.localeOf(context).toLanguageTag());
    return _FullPanel(
      children: [
        // Title and channel apart: a Hebrew channel name inside an English line comes out in the wrong order.
        Text(l.liveEarlier, style: text.headlineSmall),
        ContentText(channel.name, style: text.titleMedium!.copyWith(color: WtvColors.textSecondary)),
        const SizedBox(height: 16),
        if (failed)
          _note(context, l.liveArchiveFailed)
        else if (loading)
          _note(context, l.loading, muted: true)
        else if (programmes.isEmpty)
          _note(context, l.liveNoArchive)
        else
          _rows(programmes.length, (i) {
            final p = programmes[i];
            return _PanelRow(
              p.title,
              supporting: '${day.format(_local(p.start))}   ${_time(p.start)}–${_time(p.end)}',
              focusNode: i == 0 ? first : null,
              onPressed: () => onPlay(p),
            );
          }),
      ],
    );
  }
}

/// What is on (or the catch-up programme playing) with its description, then the channel's guide after it.
/// Rows take the focus only so the keys can scroll the list.
class _GuidePanel extends StatelessWidget {
  const _GuidePanel(this.channel, this.programmes, {required this.playing, required this.loading, required this.failed, required this.first});

  final Channel channel;
  final List<Programme> programmes;
  final Programme? playing;
  final bool loading;
  final bool failed;
  final FocusNode first;

  @override
  Widget build(BuildContext context) {
    final l = AppLocalizations.of(context)!;
    final text = Theme.of(context).textTheme;
    final (lead, after) = guideOf(programmes, playing, _nowSecs());
    return _FullPanel(
      children: [
        ContentText(channel.name, style: text.titleMedium!.copyWith(color: WtvColors.textSecondary)),
        const SizedBox(height: 12),
        if (lead != null) ...[
          ContentText(lead.title, style: text.headlineMedium, maxLines: 2),
          Text('${_time(lead.start)}–${_time(lead.end)}', style: text.titleMedium!.copyWith(color: WtvColors.accent)),
          if (lead.description case final description?) ...[
            const SizedBox(height: 8),
            ContentText(description, style: text.bodyLarge!.copyWith(color: WtvColors.textSecondary), maxLines: 5),
          ],
          const SizedBox(height: 24),
        ],
        Text(l.liveGuide, style: text.titleLarge),
        const SizedBox(height: 8),
        if (failed)
          _note(context, l.liveGuideFailed)
        else if (loading)
          _note(context, l.loading, muted: true)
        else if (after.isEmpty)
          _note(context, l.liveNoGuide)
        else
          _rows(after.length, (i) {
            final p = after[i];
            return _PanelRow(
              p.title,
              // Time and title apart: a Hebrew title in one line with the time swaps their order.
              leading: (color) => Text(_time(p.start), style: text.titleMedium!.copyWith(color: color)),
              supporting: p.description,
              supportingLines: 2,
              focusNode: i == 0 ? first : null,
              onPressed: () {},
            );
          }),
      ],
    );
  }
}

/// A channel row's height in the list, and the gap under it.
const _channelRow = 56.0;
const _channelGap = 6.0;

/// The channels Left and Right move through, the one watched marked and focused. Enter switches to one; Back closes.
class _ChannelsPanel extends StatefulWidget {
  const _ChannelsPanel(this.channels, this.index, {required this.current, required this.onPick});

  final List<Channel> channels;
  final int index;
  final FocusNode current;
  final ValueChanged<int> onPick;

  @override
  State<_ChannelsPanel> createState() => _ChannelsPanelState();
}

class _ChannelsPanelState extends State<_ChannelsPanel> {
  // Opens with the channel watched a few rows down, so it is built and can take the focus.
  late final _scroll = ScrollController(initialScrollOffset: (widget.index - 3).clamp(0, widget.channels.length) * (_channelRow + _channelGap));

  @override
  void dispose() {
    _scroll.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final text = Theme.of(context).textTheme;
    return _FullPanel(
      children: [
        Text(AppLocalizations.of(context)!.liveChannels, style: text.headlineSmall),
        const SizedBox(height: 16),
        Expanded(
          child: ListView.builder(
            controller: _scroll,
            padding: const EdgeInsets.only(bottom: 40),
            itemExtent: _channelRow + _channelGap,
            itemCount: widget.channels.length,
            itemBuilder: (context, i) {
              final c = widget.channels[i];
              return Padding(
                padding: const EdgeInsets.only(bottom: _channelGap),
                child: _PanelRow(
                  c.name,
                  selected: i == widget.index,
                  focusNode: i == widget.index ? widget.current : null,
                  onPressed: () => widget.onPick(i),
                  leading: (color) => Row(
                    mainAxisSize: MainAxisSize.min,
                    spacing: 16,
                    children: [
                      SizedBox(width: 56, child: Text(c.num?.toString() ?? '', style: text.titleMedium!.copyWith(color: color))),
                      SizedBox(
                        width: 64,
                        height: 36,
                        child: c.logo == null
                            ? null
                            : Image.network(c.logo!, fit: BoxFit.contain, excludeFromSemantics: true, errorBuilder: (_, _, _) => const SizedBox.shrink()),
                      ),
                    ],
                  ),
                ),
              );
            },
          ),
        ),
      ],
    );
  }
}

/// Where catch-up is in its programme, and whether it is paused.
typedef _Place = ({Duration position, Duration length, bool paused});

/// The channel strip along the bottom: number, logo, name, the error if the channel failed, and what is on.
/// A click on it opens the channel list; on its see-through top, the picture's click.
class _Banner extends StatelessWidget {
  const _Banner(
    this.channel, {
    required this.error,
    required this.onAir,
    required this.now,
    required this.place,
    required this.behind,
    required this.ranOut,
    required this.limited,
    required this.onTap,
    required this.onPicture,
  });

  final Channel channel;
  final String? error;
  final (Programme?, Programme?) onAir;
  final int now;
  final _Place? place;

  /// Live after a pause: how far behind live the picture is, and whether it is paused. Null at the live picture.
  final ({Duration by, bool paused})? behind;

  /// Live came back because the part the engine kept ran out.
  final bool ranOut;

  /// The pause reached [keepFor] and the picture played on.
  final bool limited;
  final VoidCallback onTap;
  final VoidCallback onPicture;

  @override
  Widget build(BuildContext context) {
    final l = AppLocalizations.of(context)!;
    final text = Theme.of(context).textTheme;
    final (onNow, next) = onAir;
    final place = this.place;
    final behind = this.behind;
    final secondary = WtvColors.textSecondary;
    return Align(
      alignment: Alignment.bottomCenter,
      child: _clickable(
        l.liveChannels,
        Container(
          width: double.infinity,
          // Dark enough to read over any picture, channels' own graphics included.
          decoration: const BoxDecoration(
            gradient: LinearGradient(
              begin: Alignment.topCenter,
              end: Alignment.bottomCenter,
              stops: [0, 0.3, 1],
              colors: [Colors.transparent, Color(0xCC000000), Color(0xF2000000)],
            ),
          ),
          padding: const EdgeInsets.fromLTRB(64, _fade, 64, 40),
          child: Row(
            spacing: 20,
            children: [
              if (channel.num case final number?) Text('$number', style: text.displaySmall),
              if (channel.logo case final logo?)
                Container(
                  width: 120,
                  height: 68,
                  padding: const EdgeInsets.all(8),
                  decoration: BoxDecoration(color: WtvColors.surface, borderRadius: BorderRadius.circular(6)),
                  child: Image.network(logo, fit: BoxFit.contain, excludeFromSemantics: true, errorBuilder: (_, _, _) => const SizedBox.shrink()),
                ),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    ContentText(channel.name, style: text.headlineSmall),
                    if (error != null) Text('${l.liveFailed} ($error)', style: text.bodyMedium!.copyWith(color: secondary)),
                    if (ranOut) Text(l.livePauseRanOut, style: text.bodyMedium!.copyWith(color: secondary)),
                    if (limited) Text(l.livePauseLimit, style: text.bodyMedium!.copyWith(color: secondary)),
                    if (place != null)
                      Text(place.paused ? l.liveCatchupPaused : l.liveCatchup, style: text.labelLarge!.copyWith(color: WtvColors.accent))
                    else if (behind != null)
                      Text(
                        behind.paused ? l.livePausedBehind(clock(behind.by)) : l.liveBehind(clock(behind.by)),
                        style: text.labelLarge!.copyWith(color: WtvColors.accent),
                      ),
                    if (onNow != null) ...[
                      // Times and title apart: in one line, a Hebrew title turns the line right-to-left and swaps the times.
                      Row(
                        spacing: 16,
                        children: [
                          Text('${_time(onNow.start)}–${_time(onNow.end)}', style: text.titleMedium),
                          Flexible(child: ContentText(onNow.title, style: text.titleMedium, maxLines: 1)),
                        ],
                      ),
                      if (place != null)
                        // Left to right in Hebrew too, like a clock.
                        Directionality(
                          textDirection: TextDirection.ltr,
                          child: Padding(
                            padding: const EdgeInsets.symmetric(vertical: 6),
                            child: Row(
                              mainAxisSize: MainAxisSize.min,
                              spacing: 14,
                              children: [
                                Text(clock(place.position), style: text.titleSmall),
                                _bar(440, 4, place.length > Duration.zero ? place.position.inMilliseconds / place.length.inMilliseconds : 0),
                                Text(clock(place.length), style: text.titleSmall!.copyWith(color: secondary)),
                              ],
                            ),
                          ),
                        )
                      else
                        Padding(
                          padding: const EdgeInsets.symmetric(vertical: 6),
                          child: _bar(420, 3, (now - onNow.start) / (onNow.end - onNow.start)),
                        ),
                    ],
                    Text(
                      place != null || behind != null
                          ? l.liveCatchupHint
                          : channel.archiveDays > 0
                          ? l.liveEarlierHint
                          : l.liveGuideHint,
                      style: text.bodySmall!.copyWith(color: WtvColors.textMuted),
                    ),
                    if (next != null)
                      Text(
                        l.liveNext(_time(next.start), next.title),
                        style: text.bodyMedium!.copyWith(color: secondary),
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  /// The strip's top, where the picture still shows through: a click there is a click on the picture.
  static const _fade = 64.0;

  Widget _clickable(String label, Widget child) => Semantics(
    button: true,
    label: label,
    child: GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTapUp: (tap) => tap.localPosition.dy < _fade ? onPicture() : onTap(),
      child: child,
    ),
  );

  Widget _bar(double width, double height, double done) => SizedBox(
    width: width,
    height: height,
    child: ColoredBox(
      color: WtvColors.surface,
      child: FractionallySizedBox(
        alignment: AlignmentDirectional.centerStart,
        widthFactor: done.clamp(0, 1),
        child: const ColoredBox(color: WtvColors.accent, child: SizedBox.expand()),
      ),
    ),
  );
}

/// Where a catch-up step lands: [catchupStep] ([catchupHeldStep] when `held`) back or forward, never before the
/// start, and forward never into the last [catchupEndMargin] (the end returns to live) nor backward from there.
Duration nextPosition(Duration position, Duration? length, {required bool forward, required bool held}) {
  final step = held ? catchupHeldStep : catchupStep;
  if (!forward) return position > step ? position - step : Duration.zero;
  if (length == null) return position + step;
  final end = length > catchupEndMargin ? length - catchupEndMargin : Duration.zero;
  final to = position + step < end ? position + step : end;
  return to > position ? to : position;
}

int _nowSecs() => DateTime.now().millisecondsSinceEpoch ~/ 1000;

DateTime _local(int unixSeconds) => DateTime.fromMillisecondsSinceEpoch(unixSeconds * 1000);

/// "20:00" in the computer's time zone.
String _time(int unixSeconds) => intl.DateFormat('HH:mm').format(_local(unixSeconds));

const bannerFor = Duration(seconds: 4);
const guideTick = Duration(seconds: 30);
const stallAfter = Duration(seconds: 20);

/// What the banner gives as the reason when a stream never started, and when a live stream ended.
const stalled = 'TIMEOUT';
const _ended = 'ENDED';
const catchupStep = Duration(seconds: 30);
const catchupHeldStep = Duration(minutes: 2);

/// A key held this long steps [catchupHeldStep].
const heldAfter = Duration(seconds: 1);

/// While a key is held, at most one step in this time.
const catchupStepGap = Duration(milliseconds: 400);

/// A forward step stops this far before the end: the end returns to live.
const catchupEndMargin = Duration(seconds: 10);

/// A picture newer than this may not be in the channel's archive yet, and is not asked of it. On the 12
/// channels measured the archive was at most 49 s behind live.
const archiveLag = Duration(minutes: 2);
const positionTick = Duration(milliseconds: 500);

/// Programmes asked for the guide panel: the provider's short guide stops at what it has.
const guideLimit = 30;
