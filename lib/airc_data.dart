library airc_data;

export 'src/models.dart';
export 'src/options.dart';

import 'dart:async';
import 'dart:typed_data';
import 'package:flutter/services.dart';
import 'src/models.dart';
import 'src/options.dart';
import 'src/channels.dart';

class AircData {
  static final AircData _i = AircData._();
  AircData._();
  factory AircData() => _i;

  final MethodChannel _m = const MethodChannel(AircChannels.methods);
  final EventChannel _peers = const EventChannel(AircChannels.peers);
  final EventChannel _messages = const EventChannel(AircChannels.messages);
  final EventChannel _transfers = const EventChannel(AircChannels.transfers);

  Stream<List<AircPeer>>? _peersStream;
  Stream<AircIncoming>? _messagesStream;
  Stream<AircTransferEvent>? _transfersStream;

  late AircUserProfile _user;
  late AircOptions _options;
  late AircAppConfig _app;

  final Map<String, AircGroup> _groups = {};
  final Map<String, Completer<void>> _acks = {};
  final Set<String> _seenIds = {};

  Future<void> init({
    required AircAppConfig app,
    required AircUserProfile user,
    required AircOptions options,
  }) async {
    _user = user; _options = options; _app = app;
    await _m.invokeMethod('init', {'app': app.toJson(), 'user': user.toJson(), 'options': options.toJson()});
    messagesStream.listen((m) {
      if (m.kind == "ack" && m.payload is String) {
        final id = m.payload as String;
        final c = _acks.remove(id);
        c?.complete();
      }
    });
  }

  Future<void> requestPermissions() => _m.invokeMethod('requestPermissions');
  Future<void> start() => _m.invokeMethod('start');
  Future<void> stop() => _m.invokeMethod('stop');

  Stream<List<AircPeer>> get peersStream {
    _peersStream ??= _peers.receiveBroadcastStream().map((e) => (e as List).map((m) => AircPeer.fromJson(Map.from(m))).toList());
    return _peersStream!;
  }
  Stream<AircIncoming> get messagesStream {
    _messagesStream ??= _messages.receiveBroadcastStream().map((m) => AircIncoming.fromJson(Map<String, dynamic>.from(m)));
    return _messagesStream!;
  }
  Stream<AircTransferEvent> get transfersStream {
    _transfersStream ??= _transfers.receiveBroadcastStream().map((m) => AircTransferEvent.fromJson(Map<String, dynamic>.from(m)));
    return _transfersStream!;
  }

  Future<void> _sendWithAck(Map<String, dynamic> args, {int retries = 3, Duration timeout = const Duration(seconds: 3)}) async {
    final id = args['messageId'] as String? ?? _newId();
    args['messageId'] = id;
    for (var a = 0; a <= retries; a++) {
      final c = Completer<void>(); _acks[id] = c;
      await _m.invokeMethod('send', args);
      try { await c.future.timeout(timeout); return; } catch (_) { if (a == retries) rethrow; } finally { _acks.remove(id); }
    }
  }

  String _newId() => DateTime.now().millisecondsSinceEpoch.toString() + "-"+ hashCode.toString();

  // Send API
  Future<void> sendText({required String peerId, required String text, int ttl = 2}) async =>
    _sendWithAck({'kind':'text', 'peerId': peerId, 'text': text, 'ttl': ttl});
  Future<void> sendJson({required String peerId, required Map<String, dynamic> data, int ttl = 2}) async =>
    _sendWithAck({'kind':'json', 'peerId': peerId, 'json': data, 'ttl': ttl});
  Future<void> sendBytes({required String peerId, required Uint8List bytes, int ttl = 2}) async =>
    _sendWithAck({'kind':'bytes', 'peerId': peerId, 'bytes': bytes, 'ttl': ttl});

  Future<String> sendFile({ required String peerId, required String filePath }) async =>
    (await _m.invokeMethod('sendFile', {'peerId': peerId, 'path': filePath})) as String;

  // Groups
  Future<String> createGroup({required String name, required List<String> members}) async {
    final gid = await _m.invokeMethod('groupCreate', {'name': name, 'members': members}) as String;
    _groups[gid] = AircGroup(id: gid, name: name, members: members); return gid;
  }
  Future<void> addMember(String groupId, String peerId) async { final g = _groups[groupId]; if (g!=null && !g.members.contains(peerId)) g.members.add(peerId); }
  Future<void> removeMember(String groupId, String peerId) async { final g = _groups[groupId]; g?.members.remove(peerId); }
  Future<void> sendTextToGroup({required String groupId, required String text, int ttl = 2}) async {
    final g = _groups[groupId]; if (g==null) return; for (final id in g.members) { await sendText(peerId: id, text: text, ttl: ttl); } }
  Future<void> sendJsonToGroup({required String groupId, required Map<String,dynamic> data, int ttl = 2}) async {
    final g = _groups[groupId]; if (g==null) return; for (final id in g.members) { await sendJson(peerId: id, data: data, ttl: ttl); } }

  // Broadcast
  Future<void> broadcastText(String text) async {
    try { await _m.invokeMethod('broadcast', {'kind':'text','text': text}); }
    catch (_) { final subs = await peersStream.first; for (final p in subs) { await sendText(peerId: p.id, text: text); } }
  }
  Future<void> broadcastFile({required String filePath}) async {
    try { await _m.invokeMethod('broadcast', {'kind':'file', 'path': filePath}); }
    catch (_) { final subs = await peersStream.first; for (final p in subs) { await sendFile(peerId: p.id, filePath: filePath); } }
  }

  // Relay
  StreamSubscription<AircIncoming>? _relaySub;
  void enableRelay({bool enabled = true}) {
    _relaySub?.cancel(); if (!enabled) return;
    _relaySub = messagesStream.listen((m) async {
      if (m.kind == "ack") return;
      if (m.messageId != null) { if (_seenIds.contains(m.messageId!)) return; _seenIds.add(m.messageId!); }
      if ((m.ttl ?? 0) <= 0) return;
      final peers = await peersStream.first;
      for (final p in peers) { if (p.id == m.fromPeerId) continue;
        if (m.kind == "text") await _m.invokeMethod('send', {'kind':'text','peerId':p.id,'text': m.payload,'messageId': m.messageId, 'ttl': (m.ttl ?? 1)-1});
        if (m.kind == "json") await _m.invokeMethod('send', {'kind':'json','peerId':p.id,'json': m.payload,'messageId': m.messageId, 'ttl': (m.ttl ?? 1)-1});
      }
    });
  }
}

class AircGroup {
  final String id;
  final String name;
  final List<String> members;
  AircGroup({required this.id, required this.name, required this.members});
}
