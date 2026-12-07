import 'dart:async';

import 'package:flutter/services.dart';

class PopupChatStatus {
  const PopupChatStatus({
    this.enabled = false,
    this.open = false,
    this.showing = false,
    this.accessibility = false,
    this.canDraw = false,
    this.canShow = false,
  });

  factory PopupChatStatus.fromMap(Map<Object?, Object?> m) => PopupChatStatus(
    enabled: m['enabled'] == true,
    open: m['open'] == true,
    showing: m['showing'] == true,
    accessibility: m['accessibility'] == true,
    canDraw: m['canDraw'] == true,
    canShow: m['canShow'] == true,
  );

  final bool enabled;
  final bool open;
  final bool showing;
  final bool accessibility;
  final bool canDraw;
  final bool canShow;

  @override
  bool operator ==(Object other) =>
      other is PopupChatStatus &&
      other.enabled == enabled &&
      other.open == open &&
      other.showing == showing &&
      other.accessibility == accessibility &&
      other.canDraw == canDraw &&
      other.canShow == canShow;

  @override
  int get hashCode => Object.hash(enabled, open, showing, accessibility, canDraw, canShow);
}

/// MethodChannel bridge (`dsh/popup_chat`) to Android's native Pop-up Chat overlay.
class PopupChatChannel {
  PopupChatChannel() {
    _channel.setMethodCallHandler(_handleCall);
  }

  static const _channel = MethodChannel('dsh/popup_chat');

  Future<Object?> Function(MethodCall call)? onEvent;

  Future<Object?> _handleCall(MethodCall call) async {
    final handler = onEvent;
    if (handler == null) return null;
    return handler(call);
  }

  Future<PopupChatStatus> status() async {
    try {
      final raw = await _channel.invokeMapMethod<Object?, Object?>('status');
      return raw == null ? const PopupChatStatus() : PopupChatStatus.fromMap(raw);
    } on MissingPluginException {
      return const PopupChatStatus();
    } on PlatformException {
      return const PopupChatStatus();
    }
  }

  Future<bool> setEnabled(bool enabled) async {
    try {
      final raw = await _channel.invokeMethod<Object?>('setEnabled', {'enabled': enabled});
      if (raw is bool) return raw;
      if (raw is Map) {
        return raw['enabled'] == true && (!enabled || raw['canShow'] == true);
      }
      return false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }

  Future<void> setOpen(bool open) async {
    try {
      await _channel.invokeMethod<void>('setOpen', {'open': open});
    } on MissingPluginException {
      // Native overlay unavailable in tests.
    } on PlatformException {
      // Native overlay call failed.
    }
  }

  Future<void> pushState(Map<String, Object?> snapshot) async {
    try {
      await _channel.invokeMethod<void>('pushState', snapshot);
    } on MissingPluginException {
      // Native overlay unavailable in tests.
    } on PlatformException {
      // Native overlay call failed.
    }
  }

  Future<bool> requestOverlayPermission() async {
    try {
      return await _channel.invokeMethod<bool>('requestOverlayPermission') ?? false;
    } on MissingPluginException {
      return false;
    } on PlatformException {
      return false;
    }
  }
}
