import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:dsh_client/dsh_client.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../state/attachments.dart';
import '../state/chat_state.dart';
import '../state/connection_state.dart';
import '../state/phone_state.dart';
import '../state/sessions_state.dart';
import 'popup_chat_channel.dart';

final popupChatChannelProvider = Provider<PopupChatChannel>((ref) => PopupChatChannel());

class PopupChatStatusController extends Notifier<PopupChatStatus> {
  @override
  PopupChatStatus build() {
    Future.microtask(refresh);
    return const PopupChatStatus();
  }

  Future<void> refresh() async {
    final next = await ref.read(popupChatChannelProvider).status();
    if (ref.mounted) state = next;
  }

  Future<bool> setEnabled(bool enabled) async {
    final channel = ref.read(popupChatChannelProvider);
    final current = await channel.status();
    if (enabled && !current.canShow) {
      await channel.requestOverlayPermission();
      await refresh();
      return false;
    }
    final ok = await channel.setEnabled(enabled);
    await refresh();
    return ok;
  }

  Future<void> setOpen(bool open) async {
    await ref.read(popupChatChannelProvider).setOpen(open);
    await refresh();
  }

  Future<bool> requestOverlayPermission() async {
    final ok = await ref.read(popupChatChannelProvider).requestOverlayPermission();
    await refresh();
    return ok;
  }

  void updateFromNative(PopupChatStatus next) {
    state = next;
  }
}

final popupChatStatusProvider = NotifierProvider<PopupChatStatusController, PopupChatStatus>(
  PopupChatStatusController.new,
);

/// Bridges DSH Go's active session (DeepSeek / Antigravity / CDP + Phone Control)
/// to the native Android Pop-up Chat overlay.
class _PopupChatBridgeController {
  _PopupChatBridgeController(this.ref) {
    final initialLifecycle = WidgetsBinding.instance.lifecycleState;
    _resumed = initialLifecycle == null || initialLifecycle == AppLifecycleState.resumed;
    _lifecycle = AppLifecycleListener(onStateChange: (state) {
      _resumed = state == AppLifecycleState.resumed;
      _syncPreviewStream();
      _schedulePush(immediate: true);
    });
    _channel.onEvent = _onNativeEvent;
  }

  final Ref ref;
  late final AppLifecycleListener _lifecycle;
  bool _resumed = true;
  bool _disposed = false;
  Timer? _pushTimer;
  bool _pushing = false;
  bool _pushAgain = false;

  int? _previewTaskId;
  StreamSubscription<PhonePreviewFrame?>? _previewSub;
  Uint8List? _latestPreviewBytes;
  int _lastPreviewAtMs = 0;

  PopupChatChannel get _channel => ref.read(popupChatChannelProvider);

  void onStateChanged() {
    _syncPreviewStream();
    _schedulePush();
  }

  void _syncPreviewStream() {
    if (_disposed) return;
    final enabled = ref.read(popupChatStatusProvider).enabled;
    final phoneStatus = ref.read(phoneProvider).status;
    final bgTask = _activeBackgroundTask(phoneStatus);
    final wantTaskId = (enabled && !_resumed && phoneStatus.ready) ? bgTask?.id : null;
    if (wantTaskId == _previewTaskId) return;
    _previewTaskId = wantTaskId;
    unawaited(_previewSub?.cancel());
    _previewSub = null;
    _latestPreviewBytes = null;
    if (wantTaskId == null) return;
    _previewSub = ref.read(phoneChannelProvider).previewFrames(wantTaskId).listen(
      (frame) {
        if (_disposed || _previewTaskId != wantTaskId) return;
        if (frame != null && frame.state == 'frame' && frame.imageBytes != null) {
          final now = DateTime.now().millisecondsSinceEpoch;
          _latestPreviewBytes = frame.imageBytes;
          if (now - _lastPreviewAtMs >= 450) {
            _lastPreviewAtMs = now;
            _schedulePush(immediate: true);
          }
        }
      },
      onError: (_) {},
    );
  }

  void _schedulePush({bool immediate = false}) {
    if (_disposed) return;
    if (immediate) {
      _pushTimer?.cancel();
      _pushTimer = null;
      unawaited(_pushNow());
      return;
    }
    _pushTimer ??= Timer(const Duration(milliseconds: 110), () {
      _pushTimer = null;
      unawaited(_pushNow());
    });
  }

  Future<void> _pushNow() async {
    if (_disposed) return;
    if (_pushing) {
      _pushAgain = true;
      return;
    }
    _pushing = true;
    try {
      final snapshot = _buildSnapshot();
      await _channel.pushState(snapshot);
    } catch (_) {
    } finally {
      _pushing = false;
      if (_pushAgain && !_disposed) {
        _pushAgain = false;
        unawaited(_pushNow());
      }
    }
  }

  Map<String, Object?> _buildSnapshot() {
    final connection = ref.read(activeConnectionProvider).value;
    final connected = connection != null;
    final sessionId = ref.read(currentSessionProvider);
    final sessions = ref.read(sessionsProvider).value ?? const <SessionSummary>[];
    final summary = sessionId == null
        ? null
        : sessions.where((s) => s.sessionId == sessionId).firstOrNull;
    final chat = sessionId == null ? null : ref.read(chatProvider(sessionId));
    final phoneStatus = ref.read(phoneProvider).status;
    final bgTask = _activeBackgroundTask(phoneStatus);

    final modelLabel = _formatModel(chat?.model);
    final running = chat?.running ?? summary?.running ?? false;
    final stopping = chat?.stopping ?? false;
    final statusLine = _formatStatusLine(
      chat: chat,
      running: running,
      stopping: stopping,
      connected: connected,
      modelLabel: modelLabel,
    );

    final approval = chat?.openApproval;
    final question = chat?.singleQuestion;
    final firstQuestion = question?.questions.firstOrNull;

    final chatTitle = chat?.title?.trim();
    final summaryTitle = summary?.title?.trim();
    final rawTitle = (chatTitle != null && chatTitle.isNotEmpty)
        ? chatTitle
        : (summaryTitle != null && summaryTitle.isNotEmpty ? summaryTitle : 'DSH Chat');

    return <String, Object?>{
      'sessionId': sessionId,
      'title': rawTitle,
      'modelLabel': modelLabel,
      'running': running,
      'stopping': stopping,
      'statusLine': statusLine,
      'error': chat?.error,
      'hasBackgroundTask': bgTask != null,
      'previewTitle': bgTask?.app ?? (bgTask != null ? 'Background App' : null),
      'previewBytes': (!_resumed && bgTask != null) ? _latestPreviewBytes : null,
      'messages': _buildMessages(chat),
      if (approval != null)
        'approval': {
          'eventId': approval.eventId,
          'title': 'Allow ${_shortToolName(approval.toolName)}?',
          'detail': approval.reason ?? '',
        },
      if (question != null && firstQuestion != null)
        'question': {
          'eventId': question.eventId,
          'prompt': firstQuestion.question,
          'choices': [for (final opt in firstQuestion.options) opt.label],
        },
      'appForeground': _resumed,
      'connected': connected,
    };
  }

  List<Map<String, Object?>> _buildMessages(ChatState? chat) {
    if (chat == null) return const [];
    final out = <Map<String, Object?>>[];
    for (final item in chat.items) {
      if (item is UserChatItem) {
        final text = _clipText(item.text, 700);
        if (text.isEmpty) continue;
        out.add({'key': item.key, 'user': true, 'text': text, 'streaming': false});
      } else if (item is AssistantChatItem) {
        final text = _clipText(item.text, 900);
        if (text.isEmpty) continue;
        out.add({'key': item.key, 'user': false, 'text': text, 'streaming': item.streaming});
      }
    }
    if (out.length > 14) {
      return out.sublist(out.length - 14);
    }
    return out;
  }

  Future<Object?> _onNativeEvent(MethodCall call) async {
    final args = call.arguments is Map ? call.arguments as Map : const {};
    switch (call.method) {
      case 'statusChanged':
        ref.read(popupChatStatusProvider.notifier).updateFromNative(PopupChatStatus.fromMap(args));
        return null;
      case 'send':
        await _handleSend(args);
        return null;
      case 'stop':
        await _handleStop();
        return null;
      case 'newChat':
        await _handleNewChat();
        return null;
      case 'openApp':
        final sid = ref.read(currentSessionProvider);
        if (sid != null) {
          ref.read(currentSessionProvider.notifier).select(sid);
        }
        return null;
      case 'openBackgroundPopup':
        await ref.read(phoneProvider.notifier).setBackgroundPreview(true);
        return null;
      case 'answerApproval':
        await _handleApproval(args);
        return null;
      case 'answerQuestion':
        await _handleQuestion(args);
        return null;
      default:
        return null;
    }
  }

  Future<void> _handleSend(Map args) async {
    final text = (args['text'] as String?)?.trim() ?? '';
    final imagePath = args['imagePath'] as String?;
    final fresh = args['fresh'] == true;
    if (text.isEmpty && (imagePath == null || imagePath.isEmpty)) return;

    final attachments = <DraftAttachment>[];
    if (imagePath != null && imagePath.isNotEmpty) {
      final file = File(imagePath);
      try {
        if (await file.exists()) {
          final bytes = await file.readAsBytes();
          if (bytes.isNotEmpty) {
            attachments.add(DraftAttachment.sniff('popup_screen.png', bytes));
          }
        }
      } catch (_) {
      } finally {
        unawaited(file.delete().catchError((_) => file));
      }
    }

    var sessionId = ref.read(currentSessionProvider);
    if (fresh || sessionId == null) {
      try {
        sessionId = await ref.read(sessionsProvider.notifier).create();
        if (_disposed) return;
        ref.read(currentSessionProvider.notifier).select(sessionId);
      } catch (_) {
        return;
      }
    }

    final controller = ref.read(chatProvider(sessionId).notifier);
    await controller.waitForSync();
    if (_disposed) return;
    final state = ref.read(chatProvider(sessionId));
    await controller.send(
      text.isEmpty && attachments.isNotEmpty ? 'See attached screen.' : text,
      attachments: attachments,
      mode: state.running ? SendMode.steer : SendMode.now,
    );
  }

  Future<void> _handleStop() async {
    final sessionId = ref.read(currentSessionProvider);
    if (sessionId == null) return;
    await ref.read(chatProvider(sessionId).notifier).cancel();
  }

  Future<void> _handleNewChat() async {
    try {
      final id = await ref.read(sessionsProvider.notifier).create();
      if (_disposed) return;
      ref.read(currentSessionProvider.notifier).select(id);
    } catch (_) {}
  }

  Future<void> _handleApproval(Map args) async {
    final eventId = args['eventId'] as String?;
    final allow = args['allow'] == true;
    final sessionId = ref.read(currentSessionProvider);
    if (eventId == null || sessionId == null) return;
    final chat = ref.read(chatProvider(sessionId));
    final req = chat.approvals.where((a) => a.eventId == eventId).firstOrNull ?? chat.openApproval;
    if (req == null) return;
    await ref
        .read(chatProvider(sessionId).notifier)
        .respond(req, allow ? ApprovalDecision.allowOnce : ApprovalDecision.reject);
  }

  Future<void> _handleQuestion(Map args) async {
    final eventId = args['eventId'] as String?;
    final choice = args['choice'] as String?;
    final sessionId = ref.read(currentSessionProvider);
    if (eventId == null || choice == null || sessionId == null) return;
    final chat = ref.read(chatProvider(sessionId));
    final req = chat.questions.where((q) => q.eventId == eventId).firstOrNull ?? chat.singleQuestion;
    final q = req?.questions.firstOrNull;
    if (req == null || q == null) return;
    await ref.read(chatProvider(sessionId).notifier).answer(req, [QuestionAnswer(q.id, selected: [choice])]);
  }

  void dispose() {
    _disposed = true;
    _pushTimer?.cancel();
    _channel.onEvent = null;
    _lifecycle.dispose();
    unawaited(_previewSub?.cancel());
  }
}

PhoneTaskStatus? _activeBackgroundTask(PhoneStatus status) {
  for (final task in status.tasks) {
    if (task.active && task.id != null && task.id! > 0 && task.backgroundSlot == true) {
      return task;
    }
  }
  if (status.task.active && status.task.id != null && status.task.id! > 0 && status.task.backgroundSlot == true) {
    return status.task;
  }
  return null;
}

String _formatModel(ModelSelection? selection) {
  if (selection == null) return '';
  final p = selection.provider.trim();
  final m = selection.model.trim();
  final effort = selection.reasoningEffort?.trim();
  final lowerP = p.toLowerCase();
  String base = m;
  if (lowerP.contains('antigravity')) {
    base = m.replaceFirst(RegExp(r'^antigravity[-/]?'), '');
    if (base.isEmpty) base = 'Antigravity';
  } else if (m.isEmpty) {
    base = p;
  }
  if (base.length > 22) base = '${base.substring(0, 21)}…';
  if (effort != null && effort.isNotEmpty) {
    final tag = effort[0].toUpperCase();
    return '$base · $tag';
  }
  return base;
}

String _shortToolName(String name) {
  if (name.startsWith('mcp__')) {
    final parts = name.split('__');
    if (parts.length >= 3) {
      return parts.sublist(2).join('__');
    }
  }
  return name;
}

String _formatStatusLine({
  required ChatState? chat,
  required bool running,
  required bool stopping,
  required bool connected,
  required String modelLabel,
}) {
  if (!connected) return 'Connecting...';
  if (stopping) return 'Stopping...';
  if (chat != null) {
    for (var i = chat.items.length - 1; i >= 0; i--) {
      final item = chat.items[i];
      if (item is ToolChatItem &&
          (item.status == ToolStatus.running ||
              item.status == ToolStatus.streaming ||
              item.status == ToolStatus.awaitingApproval)) {
        final short = _shortToolName(item.name);
        if (short.startsWith('cdp_')) {
          return 'CDP: ${_describeTool(short.substring(4), item.arguments)}';
        }
        if (item.name.contains('__phone__') || const {'open', 'screen', 'tap', 'swipe', 'type', 'key'}.contains(short)) {
          return 'Phone: ${_describeTool(short, item.arguments)}';
        }
        return 'Tool: $short';
      }
    }
  }
  if (running) {
    return modelLabel.isNotEmpty ? '$modelLabel thinking...' : 'Thinking...';
  }
  return 'Ready';
}

String _describeTool(String action, String rawArgs) {
  try {
    final parsed = jsonDecode(rawArgs);
    if (parsed is Map) {
      final target = parsed['app'] ?? parsed['url'] ?? parsed['text'] ?? parsed['query'] ?? parsed['action'];
      if (target is String && target.trim().isNotEmpty) {
        final clean = target.trim().replaceAll(RegExp(r'\s+'), ' ');
        final capped = clean.length > 24 ? '${clean.substring(0, 23)}…' : clean;
        return '$action ($capped)';
      }
    }
  } catch (_) {}
  return action;
}

String _clipText(String raw, int maxChars) {
  final trimmed = raw.trim();
  if (trimmed.length <= maxChars) return trimmed;
  return '…${trimmed.substring(trimmed.length - (maxChars - 1))}';
}

final popupChatBridgeProvider = Provider<void>((ref) {
  final controller = _PopupChatBridgeController(ref);
  ref.onDispose(controller.dispose);

  ref.listen(popupChatStatusProvider.select((s) => s.enabled), (_, _) => controller.onStateChanged());
  ref.listen(activeConnectionProvider, (_, _) => controller.onStateChanged());
  ref.listen(sessionsProvider, (_, _) => controller.onStateChanged());
  ref.listen(phoneProvider, (_, _) => controller.onStateChanged());

  final sessionId = ref.watch(currentSessionProvider);
  if (sessionId != null) {
    ref.listen(chatProvider(sessionId), (_, _) => controller.onStateChanged());
  }

  Future.microtask(() {
    controller.onStateChanged();
  });
});
