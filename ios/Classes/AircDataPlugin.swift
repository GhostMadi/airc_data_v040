import Flutter
import UIKit

public class AircDataPlugin: NSObject, FlutterPlugin {
  private var ble: BleCore!

  public static func register(with registrar: FlutterPluginRegistrar) {
    let channel = FlutterMethodChannel(name: "airc_data/methods", binaryMessenger: registrar.messenger())
    let instance = AircDataPlugin()
    registrar.addMethodCallDelegate(instance, channel: channel)

    let peers = FlutterEventChannel(name: "airc_data/peers", binaryMessenger: registrar.messenger())
    let msgs  = FlutterEventChannel(name: "airc_data/messages", binaryMessenger: registrar.messenger())
    let xfers = FlutterEventChannel(name: "airc_data/transfers", binaryMessenger: registrar.messenger())

    instance.ble = BleCore()
    peers.setStreamHandler(instance.ble.peersStream)
    msgs.setStreamHandler(instance.ble.msgStream)
    xfers.setStreamHandler(instance.ble.xferStream)
  }

  public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
    switch call.method {
    case "init":
      if let args = call.arguments as? [String: Any] {
        ble.initCore(app: args["app"] as? [String:Any], user: args["user"] as? [String:Any], options: args["options"] as? [String:Any])
      }
      result(nil)
    case "requestPermissions":
      result(nil)
    case "start":
      ble.start(); result(nil)
    case "stop":
      ble.stop(); result(nil)
    case "send":
      let a = call.arguments as? [String:Any]
      ble.send(kind: a?["kind"] as? String ?? "", peerId: a?["peerId"] as? String ?? "", text: a?["text"] as? String,
               json: a?["json"] as? [String:Any], bytes: a?["bytes"] as? FlutterStandardTypedData,
               messageId: a?["messageId"] as? String, ttl: a?["ttl"] as? NSNumber, result: result)
    case "sendFile":
      let a = call.arguments as? [String:Any]
      ble.sendFile(peerId: a?["peerId"] as? String ?? "", path: a?["path"] as? String ?? "", result: result)
    case "groupCreate":
      result(UUID().uuidString)
    case "sendGroup":
      result(FlutterError(code: "NYI", message: "Use Dart-side group fanout", details: nil))
    case "broadcast":
      result(FlutterError(code: "NYI", message: "Fanout from Dart on iOS", details: nil))
    default:
      result(FlutterMethodNotImplemented)
    }
  }
}
