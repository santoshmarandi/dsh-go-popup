import 'dart:async';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../state/phone_state.dart';

/// Simplified Mika-style interactive Pop-up App Window inside DSH Go's chat view.
/// Displays the active background virtual display stream with drag positioning,
/// 3-tier sizing, direct touch/swipe forwarding, and virtual Back button.
class AgentPipLayer extends ConsumerStatefulWidget {
  const AgentPipLayer({super.key});

  @override
  ConsumerState<AgentPipLayer> createState() => _AgentPipLayerState();
}

class _AgentPipLayerState extends ConsumerState<AgentPipLayer> {
  int? _dismissedTaskId;
  int _sizeTier = 1; // 0 = mini (120), 1 = normal (178), 2 = zoom (256)
  bool _touchEnabled = true;
  Offset _offset = const Offset(-1, -1); // -1 means auto top-right default

  static const _widths = <double>[120.0, 178.0, 256.0];

  PhoneTaskStatus? _activeTask(PhoneStatus status) {
    if (!status.ready || !status.background.previewEnabled) return null;
    final hasSlot =
        status.background.parallelism != null ||
        status.task.backgroundSlot != null ||
        status.tasks.any((t) => t.backgroundSlot != null);
    final candidates = hasSlot ? status.tasks : [status.task];
    for (final task in candidates) {
      if (task.active && task.id != null && task.id! > 0 && (!hasSlot || task.backgroundSlot == true)) {
        return task;
      }
    }
    return null;
  }

  @override
  Widget build(BuildContext context) {
    final phoneState = ref.watch(phoneProvider);
    final task = _activeTask(phoneState.status);
    final taskId = task?.id;

    if (taskId == null) {
      if (_dismissedTaskId != null) {
        WidgetsBinding.instance.addPostFrameCallback((_) {
          if (mounted) setState(() => _dismissedTaskId = null);
        });
      }
      return const SizedBox.shrink();
    }
    if (_dismissedTaskId == taskId) {
      return const SizedBox.shrink();
    }

    final size = MediaQuery.sizeOf(context);
    final padding = MediaQuery.paddingOf(context);
    final width = _widths[_sizeTier].clamp(112.0, size.width - 24.0);
    final viewportHeight = (width * 1.48).clamp(150.0, size.height * 0.52);
    final cardHeight = viewportHeight + 34.0;

    final minX = 10.0;
    final maxX = (size.width - width - 10.0).clamp(minX, size.width);
    final minY = padding.top + 60.0;
    final maxY = (size.height - cardHeight - padding.bottom - 88.0).clamp(minY, size.height);

    final posX = (_offset.dx < 0 ? maxX : _offset.dx).clamp(minX, maxX);
    final posY = (_offset.dy < 0 ? minY : _offset.dy).clamp(minY, maxY);

    return Positioned(
      left: posX,
      top: posY,
      width: width,
      child: _AgentPipCard(
        key: ValueKey('agent-pip-$taskId'),
        channel: ref.read(phoneChannelProvider),
        taskId: taskId,
        appName: task?.app ?? 'App',
        viewportHeight: viewportHeight,
        touchEnabled: _touchEnabled,
        sizeTier: _sizeTier,
        onDragDelta: (delta) {
          setState(() {
            _offset = Offset((posX + delta.dx).clamp(minX, maxX), (posY + delta.dy).clamp(minY, maxY));
          });
        },
        onToggleTouch: () => setState(() => _touchEnabled = !_touchEnabled),
        onCycleSize: () => setState(() => _sizeTier = (_sizeTier + 1) % 3),
        onDismiss: () => setState(() => _dismissedTaskId = taskId),
      ),
    );
  }
}

class _AgentPipCard extends StatefulWidget {
  const _AgentPipCard({
    required this.channel,
    required this.taskId,
    required this.appName,
    required this.viewportHeight,
    required this.touchEnabled,
    required this.sizeTier,
    required this.onDragDelta,
    required this.onToggleTouch,
    required this.onCycleSize,
    required this.onDismiss,
    super.key,
  });

  final PhoneChannel channel;
  final int taskId;
  final String appName;
  final double viewportHeight;
  final bool touchEnabled;
  final int sizeTier;
  final ValueChanged<Offset> onDragDelta;
  final VoidCallback onToggleTouch;
  final VoidCallback onCycleSize;
  final VoidCallback onDismiss;

  @override
  State<_AgentPipCard> createState() => _AgentPipCardState();
}

class _AgentPipCardState extends State<_AgentPipCard> {
  late final AppLifecycleListener _lifecycle;
  StreamSubscription<PhonePreviewFrame?>? _subscription;
  Future<void> _transition = Future.value();
  bool _resumed = false;
  bool _routeCurrent = false;
  bool _visible = false;
  int _epoch = 0;
  int _imageRevision = 0;
  int _nativeGeneration = -1;
  int _nativeSequence = -1;
  String _state = 'waiting';
  ui.Image? _image;
  PhonePreviewFrame? _pending;
  bool _decoding = false;

  Offset? _panStartLocal;
  Offset? _panLastLocal;
  Offset? _tapFeedback;
  Timer? _tapTimer;

  @override
  void initState() {
    super.initState();
    _resumed = WidgetsBinding.instance.lifecycleState == AppLifecycleState.resumed;
    _lifecycle = AppLifecycleListener(
      onStateChange: (state) {
        _resumed = state == AppLifecycleState.resumed;
        _syncVisibility();
      },
    );
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    _routeCurrent = ModalRoute.of(context)?.isCurrent == true;
    _syncVisibility();
  }

  @override
  void didUpdateWidget(_AgentPipCard oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.taskId != widget.taskId) {
      _visible = false;
      _syncVisibility();
    }
  }

  void _clearImage() {
    _imageRevision++;
    _pending = null;
    final old = _image;
    _image = null;
    old?.dispose();
  }

  Future<void> _cancelSubscription() async {
    final old = _subscription;
    _subscription = null;
    try {
      await old?.cancel();
    } on MissingPluginException {
      // Native preview channel unavailable.
    } on PlatformException {
      // Preview channel already closed.
    }
  }

  void _syncVisibility() {
    final visible = _resumed && _routeCurrent;
    if (_visible == visible) return;
    _visible = visible;
    final epoch = ++_epoch;
    _clearImage();
    _nativeGeneration = -1;
    _nativeSequence = -1;
    if (mounted) setState(() => _state = 'waiting');
    _transition = _transition.then((_) async {
      await _cancelSubscription();
      if (!mounted || !_visible || _epoch != epoch) return;
      _subscription = widget.channel.previewFrames(widget.taskId).listen(
        (frame) {
          if (mounted && _visible && _epoch == epoch) _receive(frame);
        },
        onError: (Object _) {
          if (!mounted || !_visible || _epoch != epoch) return;
          _clearImage();
          setState(() => _state = 'unavailable');
        },
      );
    });
  }

  void _receive(PhonePreviewFrame? frame) {
    if (frame == null) {
      _clearImage();
      setState(() => _state = 'unavailable');
      return;
    }
    if (frame.taskId != widget.taskId ||
        frame.generation < _nativeGeneration ||
        (frame.generation == _nativeGeneration && frame.sequence <= _nativeSequence)) {
      return;
    }
    if (frame.generation != _nativeGeneration) {
      _clearImage();
      setState(() => _state = 'waiting');
    }
    _nativeGeneration = frame.generation;
    _nativeSequence = frame.sequence;
    if (frame.state != 'frame') {
      _clearImage();
      setState(() => _state = frame.state);
      return;
    }
    _pending = frame;
    unawaited(_decodeLatest());
  }

  Future<void> _decodeLatest() async {
    if (_decoding) return;
    _decoding = true;
    try {
      while (_pending != null) {
        final frame = _pending!;
        _pending = null;
        final epoch = _epoch;
        final revision = _imageRevision;
        ui.Codec? codec;
        ui.Image? decoded;
        try {
          codec = await ui.instantiateImageCodec(
            frame.imageBytes!,
            targetWidth: frame.width,
            targetHeight: frame.height,
            allowUpscaling: false,
          );
          decoded = (await codec.getNextFrame()).image;
        } catch (_) {
          if (mounted && _visible && _epoch == epoch && _imageRevision == revision && _pending == null) {
            _clearImage();
            setState(() => _state = 'unavailable');
          }
        } finally {
          codec?.dispose();
        }
        if (decoded == null) continue;
        if (!mounted || !_visible || _epoch != epoch || _imageRevision != revision) {
          decoded.dispose();
          continue;
        }
        final old = _image;
        setState(() {
          _image = decoded;
          _state = 'frame';
        });
        old?.dispose();
      }
    } finally {
      _decoding = false;
    }
  }

  (double, double) _toNormalized(Offset local, Size box) {
    final fx = (local.dx / box.width.clamp(1.0, 9999.0)).clamp(0.0, 1.0);
    final fy = (local.dy / box.height.clamp(1.0, 9999.0)).clamp(0.0, 1.0);
    return (fx, fy);
  }

  void _showTapFeedback(Offset local) {
    _tapTimer?.cancel();
    setState(() => _tapFeedback = local);
    _tapTimer = Timer(const Duration(milliseconds: 320), () {
      if (mounted) setState(() => _tapFeedback = null);
    });
  }

  @override
  void dispose() {
    _visible = false;
    _epoch++;
    _tapTimer?.cancel();
    _clearImage();
    _lifecycle.dispose();
    _transition = _transition.then((_) => _cancelSubscription());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final isZoom = widget.sizeTier == 2;
    return Material(
      color: const Color(0xEC161A24),
      elevation: 10,
      borderRadius: BorderRadius.circular(14),
      clipBehavior: Clip.antiAlias,
      child: Container(
        decoration: BoxDecoration(
          border: Border.all(
            color: widget.touchEnabled ? const Color(0x9934C759) : const Color(0x44FFFFFF),
            width: 1,
          ),
          borderRadius: BorderRadius.circular(14),
        ),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            // Drag handle + controls header
            GestureDetector(
              behavior: HitTestBehavior.opaque,
              onPanUpdate: (d) => widget.onDragDelta(d.delta),
              child: Container(
                height: 32,
                padding: const EdgeInsets.symmetric(horizontal: 6),
                color: const Color(0xFF1F2533),
                child: Row(
                  children: [
                    Container(
                      width: 7,
                      height: 7,
                      decoration: BoxDecoration(
                        shape: BoxShape.circle,
                        color: widget.touchEnabled ? const Color(0xFF34C759) : const Color(0xFF0A84FF),
                      ),
                    ),
                    const SizedBox(width: 5),
                    Expanded(
                      child: Text(
                        widget.appName,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(color: Colors.white, fontSize: 11, fontWeight: FontWeight.w600),
                      ),
                    ),
                    _PipHeaderButton(
                      icon: widget.touchEnabled ? Icons.touch_app : Icons.pan_tool_alt_outlined,
                      color: widget.touchEnabled ? const Color(0xFF34C759) : const Color(0xFFB8C0D2),
                      tooltip: widget.touchEnabled ? 'Touch On' : 'Touch Off',
                      onTap: widget.onToggleTouch,
                    ),
                    _PipHeaderButton(
                      icon: isZoom ? Icons.close_fullscreen : Icons.open_in_full,
                      color: const Color(0xFFE5EAF5),
                      tooltip: 'Resize',
                      onTap: widget.onCycleSize,
                    ),
                    _PipHeaderButton(
                      icon: Icons.close,
                      color: const Color(0xFFE5EAF5),
                      tooltip: 'Hide',
                      onTap: widget.onDismiss,
                    ),
                  ],
                ),
              ),
            ),
            // Interactive viewport
            SizedBox(
              height: widget.viewportHeight,
              width: double.infinity,
              child: LayoutBuilder(
                builder: (context, constraints) {
                  final box = constraints.biggest;
                  return Stack(
                    fit: StackFit.expand,
                    children: [
                      GestureDetector(
                        behavior: HitTestBehavior.opaque,
                        onTapUp: widget.touchEnabled
                            ? (details) {
                                final (fx, fy) = _toNormalized(details.localPosition, box);
                                _showTapFeedback(details.localPosition);
                                unawaited(
                                  widget.channel.sendBackgroundInput(
                                    taskId: widget.taskId,
                                    kind: 'tap',
                                    fx: fx,
                                    fy: fy,
                                  ),
                                );
                              }
                            : null,
                        onPanStart: widget.touchEnabled
                            ? (details) {
                                _panStartLocal = details.localPosition;
                                _panLastLocal = details.localPosition;
                              }
                            : null,
                        onPanUpdate: widget.touchEnabled
                            ? (details) {
                                _panLastLocal = details.localPosition;
                              }
                            : null,
                        onPanEnd: widget.touchEnabled
                            ? (_) {
                                final start = _panStartLocal;
                                final end = _panLastLocal;
                                _panStartLocal = null;
                                _panLastLocal = null;
                                if (start == null || end == null) return;
                                final dist = (end - start).distance;
                                if (dist < 10) return;
                                final (fx, fy) = _toNormalized(start, box);
                                final (fx2, fy2) = _toNormalized(end, box);
                                unawaited(
                                  widget.channel.sendBackgroundInput(
                                    taskId: widget.taskId,
                                    kind: 'swipe',
                                    fx: fx,
                                    fy: fy,
                                    fx2: fx2,
                                    fy2: fy2,
                                    durationMs: 280,
                                  ),
                                );
                              }
                            : null,
                        child: _image != null
                            ? RawImage(image: _image, fit: BoxFit.contain, filterQuality: FilterQuality.low)
                            : Center(
                                child: Text(
                                  _state == 'waiting' ? 'Loading...' : _state,
                                  style: const TextStyle(color: Color(0xFFB8C0D2), fontSize: 11),
                                ),
                              ),
                      ),
                      if (_tapFeedback case final p?)
                        Positioned(
                          left: p.dx - 12,
                          top: p.dy - 12,
                          child: IgnorePointer(
                            child: Container(
                              width: 24,
                              height: 24,
                              decoration: BoxDecoration(
                                shape: BoxShape.circle,
                                border: Border.all(color: const Color(0xFF0A84FF), width: 2),
                                color: const Color(0x330A84FF),
                              ),
                            ),
                          ),
                        ),
                      if (widget.touchEnabled)
                        Positioned(
                          right: 6,
                          bottom: 6,
                          child: Material(
                            color: const Color(0xBB161A24),
                            borderRadius: BorderRadius.circular(14),
                            child: InkWell(
                              borderRadius: BorderRadius.circular(14),
                              onTap: () => unawaited(
                                widget.channel.sendBackgroundInput(taskId: widget.taskId, kind: 'back'),
                              ),
                              child: const Padding(
                                padding: EdgeInsets.all(5),
                                child: Icon(Icons.arrow_back_ios_new, size: 13, color: Colors.white),
                              ),
                            ),
                          ),
                        ),
                    ],
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }
}

class _PipHeaderButton extends StatelessWidget {
  const _PipHeaderButton({
    required this.icon,
    required this.color,
    required this.tooltip,
    required this.onTap,
  });

  final IconData icon;
  final Color color;
  final String tooltip;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Tooltip(
      message: tooltip,
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(8),
        child: Padding(
          padding: const EdgeInsets.all(4),
          child: Icon(icon, size: 14, color: color),
        ),
      ),
    );
  }
}
