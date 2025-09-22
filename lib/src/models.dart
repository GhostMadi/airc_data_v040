class AircUserProfile {
  final String id;
  final String name;
  final String? avatar;
  final Map<String, dynamic>? meta;

  AircUserProfile({required this.id, required this.name, this.avatar, this.meta});
  Map<String, dynamic> toJson() => {'id': id, 'name': name, 'avatar': avatar, 'meta': meta};
}

class AircAppConfig {
  final String packageName;
  final String androidNotificationChannel;
  AircAppConfig({required this.packageName, required this.androidNotificationChannel});
  Map<String, dynamic> toJson() => {
    'packageName': packageName,
    'androidNotificationChannel': androidNotificationChannel,
  };
}

class AircOptions {
  final bool advertise;
  final bool scan;
  final bool backgroundAllowed;
  final bool autoAcceptFiles;
  final bool relayEnabled;
  final bool encryption;   // enable E2E
  final bool persistQueue; // enable store-and-forward

  AircOptions({
    required this.advertise,
    required this.scan,
    required this.backgroundAllowed,
    this.autoAcceptFiles = false,
    this.relayEnabled = false,
    this.encryption = true,
    this.persistQueue = true,
  });

  Map<String, dynamic> toJson() => {
    'advertise': advertise,
    'scan': scan,
    'backgroundAllowed': backgroundAllowed,
    'autoAcceptFiles': autoAcceptFiles,
    'relayEnabled': relayEnabled,
    'encryption': encryption,
    'persistQueue': persistQueue,
  };
}

class AircPeer {
  final String id;
  final String? name;
  final String? avatar;
  final int? rssi;
  final DateTime lastSeen;

  AircPeer({required this.id, this.name, this.avatar, this.rssi, required this.lastSeen});
  factory AircPeer.fromJson(Map<String, dynamic> m) => AircPeer(
    id: m['id'],
    name: m['name'],
    avatar: m['avatar'],
    rssi: m['rssi'],
    lastSeen: DateTime.fromMillisecondsSinceEpoch(m['lastSeen']),
  );
  Map<String, dynamic> toJson() => {
    'id': id, 'name': name, 'avatar': avatar, 'rssi': rssi, 'lastSeen': lastSeen.millisecondsSinceEpoch,
  };
}

class AircIncoming {
  final String fromPeerId;
  final String? toGroupId;
  final String kind;             // json/text/bytes/file/ack
  final dynamic payload;         // String / Map / file-manifest / etc
  final String? messageId;
  final int? ttl;

  AircIncoming({required this.fromPeerId, this.toGroupId, required this.kind, this.payload, this.messageId, this.ttl});
  factory AircIncoming.fromJson(Map<String, dynamic> m) => AircIncoming(
    fromPeerId: m['fromPeerId'],
    toGroupId: m['toGroupId'],
    kind: m['kind'],
    payload: m['payload'],
    messageId: m['messageId'],
    ttl: m['ttl'],
  );
}

class AircTransferEvent {
  final String type; // progress | done | error | request | received
  final String transferId;
  final int? sent;
  final int? total;
  final String? path;
  final String? error;
  final String? messageId;
  final String? sha256;

  AircTransferEvent({
    required this.type, required this.transferId,
    this.sent, this.total, this.path, this.error, this.messageId, this.sha256,
  });

  factory AircTransferEvent.fromJson(Map<String, dynamic> m) => AircTransferEvent(
    type: m['type'],
    transferId: m['transferId'],
    sent: m['sent'],
    total: m['total'],
    path: m['path'],
    error: m['error'],
    messageId: m['messageId'],
    sha256: m['sha256'],
  );
}
