import Foundation
import CoreBluetooth
import Flutter
import CryptoKit

class StreamHandler: NSObject, FlutterStreamHandler {
  var sink: FlutterEventSink?
  func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? { sink = events; return nil }
  func onCancel(withArguments arguments: Any?) -> FlutterError? { sink = nil; return nil }
}

class BleCore: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate, CBPeripheralManagerDelegate {

  let peersStream = StreamHandler()
  let msgStream = StreamHandler()
  let xferStream = StreamHandler()

  private var central: CBCentralManager!
  private var peripheralMgr: CBPeripheralManager!
  private var scanning = false
  private var advertising = false

  let SERVICE_UUID = CBUUID(string: "3f0a0001-8c30-4d64-88e8-3f6e1b8ce5c0")
  let CH_PROFILE   = CBUUID(string: "3f0a1001-8c30-4d64-88e8-3f6e1b8ce5c0")
  let CH_CTRL      = CBUUID(string: "3f0a1002-8c30-4d64-88e8-3f6e1b8ce5c0")
  let CH_DATA      = CBUUID(string: "3f0a1003-8c30-4d64-88e8-3f6e1b8ce5c0")

  private var peers: [String: [String: Any]] = [:]
  private var peripherals: [String: CBPeripheral] = [:]

  private var profileData: Data = "{}".data(using: .utf8)!

  // Crypto: session key per peer (AES-GCM key)
  private var sessionKeys: [String: SymmetricKey] = [:]

  // File assembly state
  private var fileStates: [String: (url: URL, received: Int, total: Int, sha256: String)] = [:]

  func initCore(app: [String:Any]?, user: [String:Any]?, options: [String:Any]?) {
    central = CBCentralManager(delegate: self, queue: nil, options: [CBCentralManagerOptionRestoreIdentifierKey: "airc.central"])
    peripheralMgr = CBPeripheralManager(delegate: self, queue: nil, options: [CBPeripheralManagerOptionRestoreIdentifierKey: "airc.periph"])
    if let u = user { profileData = try! JSONSerialization.data(withJSONObject: u, options: []) }
  }

  func start() {
    if central.state == .poweredOn && !scanning {
      scanning = true
      central.scanForPeripherals(withServices: [SERVICE_UUID], options: [CBCentralManagerScanOptionAllowDuplicatesKey: true])
    }
    if peripheralMgr.state == .poweredOn && !advertising {
      setupGattAndAdvertise()
    }
  }

  func stop() {
    if scanning { central.stopScan(); scanning = false }
    if advertising { peripheralMgr.stopAdvertising(); advertising = false }
  }

  // Restoration
  func centralManager(_ central: CBCentralManager, willRestoreState dict: [String : Any]) {
    if let ps = dict[CBCentralManagerRestoredStatePeripheralsKey] as? [CBPeripheral] {
      for p in ps { peripherals[p.identifier.uuidString] = p }
    }
  }

  func centralManagerDidUpdateState(_ central: CBCentralManager) {}

  func centralManager(_ central: CBCentralManager, didDiscover p: CBPeripheral, advertisementData: [String : Any], rssi RSSI: NSNumber) {
    let id = p.identifier.uuidString
    peripherals[id] = p
    var m = peers[id] ?? ["id": id]
    m["rssi"] = RSSI.intValue; m["lastSeen"] = Int64(Date().timeIntervalSince1970 * 1000)
    m["name"] = advertisementData[CBAdvertisementDataLocalNameKey] as? String
    peers[id] = m
    emitPeers()
  }

  private func emitPeers() { peersStream.sink?(Array(peers.values)) }

  private var svc: CBMutableService?
  private var chProfile: CBMutableCharacteristic?
  private var chCtrl: CBMutableCharacteristic?
  private var chData: CBMutableCharacteristic?

  private func setupGattAndAdvertise() {
    if svc == nil {
      svc = CBMutableService(type: SERVICE_UUID, primary: true)
      chProfile = CBMutableCharacteristic(type: CH_PROFILE, properties: [.read], value: nil, permissions: [.readable])
      chCtrl = CBMutableCharacteristic(type: CH_CTRL, properties: [.write, .notify], value: nil, permissions: [.writeable])
      chData = CBMutableCharacteristic(type: CH_DATA, properties: [.write, .notify, .writeWithoutResponse], value: nil, permissions: [.writeable])
      svc!.characteristics = [chProfile!, chCtrl!, chData!]
      peripheralMgr.add(svc!)
    }
    if !advertising {
      peripheralMgr.startAdvertising([CBAdvertisementDataServiceUUIDsKey: [SERVICE_UUID],
                                      CBAdvertisementDataLocalNameKey: UIDevice.current.name])
      advertising = true
    }
  }

  func peripheralManagerDidUpdateState(_ peripheral: CBPeripheralManager) { if peripheral.state == .poweredOn { setupGattAndAdvertise() } }

  func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveRead request: CBATTRequest) {
    if request.characteristic.uuid == CH_PROFILE {
      request.value = profileData.subdata(in: request.offset..<profileData.count)
      peripheral.respond(to: request, withResult: .success)
    } else { peripheral.respond(to: request, withResult: .attributeNotFound) }
  }

  func peripheralManager(_ peripheral: CBPeripheralManager, didReceiveWrite requests: [CBATTRequest]) {
    for r in requests {
      if r.characteristic.uuid == CH_DATA, let v = r.value { handleIncoming(v, from: r.central.identifier.uuidString) }
    }
    peripheral.respond(to: requests[0], withResult: .success)
  }

  private func sendAck(to peerId: String, id: String) {
    guard let ch = chData else { return }
    var payload = Data([0x0F]); payload.append(id.data(using: .utf8)!)
    peripheralMgr.updateValue(payload, for: ch, onSubscribedCentrals: nil)
  }

  private func decrypt(_ peerId: String, _ data: Data) -> Data {
    guard let key = sessionKeys[peerId] else { return data }
    let iv = data.prefix(12); let ct = data.dropFirst(12)
    let sealed = try! AES.GCM.SealedBox(nonce: AES.GCM.Nonce(data: iv), ciphertext: ct.dropLast(16), tag: ct.suffix(16))
    let p = try! AES.GCM.open(sealed, using: key)
    return p
  }
  private func handleIncoming(_ data: Data, from peerId: String) {
    guard let first = data.first else { return }
    if first == 0x01 {
      // receive ECDH peer pubkey and derive session
      #if swift(>=5.1)
      if #available(iOS 13.0, *) {
        let priv = P256.KeyAgreement.PrivateKey()
        let pubData = data.dropFirst()
        if let theirPub = try? P256.KeyAgreement.PublicKey(x963Representation: pubData) {
          let secret = try? priv.sharedSecretFromKeyAgreement(with: theirPub)
          if let ss = secret {
            let sym = ss.hkdfDerivedSymmetricKey(using: SHA256.self, salt: Data(), sharedInfo: "airc".data(using: .utf8)!, outputByteCount: 16)
            sessionKeys[peerId] = sym
          }
        }
      }
      #endif
      return
    }
    if first == 0x0F {
      let id = String(data: data.dropFirst(), encoding: .utf8) ?? ""
      msgStream.sink?(["fromPeerId": peerId, "kind": "ack", "payload": id, "messageId": id]); return
    }
    if first == 0x11 || first == 0x12 {
      let dec = decrypt(peerId, data.dropFirst())
      if let s = String(data: dec, encoding: .utf8) {
        let parts = s.split(separator: "|", maxSplits: 2, omittingEmptySubsequences: false)
        if parts.count == 3 {
          let id = String(parts[0]); let ttl = Int(parts[1]) ?? 0; let body = String(parts[2])
          let kind = (first == 0x11) ? "text" : "json"
          msgStream.sink?(["fromPeerId": peerId, "kind": kind, "payload": body, "messageId": id, "ttl": ttl])
          sendAck(to: peerId, id: id); return
        }
      }
    }
    if first == 0x14 {
      let dec = decrypt(peerId, data.dropFirst())
      if let s = String(data: dec, encoding: .utf8) {
        let parts = s.split(separator: "|", omittingEmptySubsequences: false)
        if parts.count >= 5 {
          let id = String(parts[0]); let name = String(parts[2]); let total = Int(parts[3]) ?? 0; let sha = String(parts[4])
          let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("airc_\(id)_\(name)")
          FileManager.default.createFile(atPath: url.path, contents: Data(), attributes: nil)
          fileStates[id] = (url, 0, total, sha)
          xferStream.sink?(["type":"request","transferId":id,"total":total,"messageId":id])
          sendAck(to: peerId, id: id)
        }
      }
      return
    }
    if first == 0x15 {
      let dec = decrypt(peerId, data.dropFirst())
      if let index = dec.firstIndex(of: 0x7C) { // |
        let rest = dec
        let idData = rest.prefix(upTo: index)
        let id = String(data: idData, encoding: .utf8) ?? ""
        let rest2 = rest.suffix(from: rest.index(after: index))
        if let index2 = rest2.firstIndex(of: 0x7C) {
          let offData = rest2.prefix(upTo: index2)
          let off = Int(String(data: offData, encoding: .utf8) ?? "0") ?? 0
          let chunk = rest2.suffix(from: rest2.index(after: index2))
          if var st = fileStates[id] {
            if let h = try? FileHandle(forWritingTo: st.url) {
              h.seekToEndOfFile(); h.write(chunk); try? h.close()
            }
            st.received = off + chunk.count; fileStates[id] = st
            xferStream.sink?(["type":"progress","transferId":id,"sent":st.received,"total":st.total])
            if st.received >= st.total {
              let calc = sha256(path: st.url.path)
              xferStream.sink?(["type":"received","transferId":id,"path": st.url.path, "total": st.total, "sha256": calc])
              fileStates.removeValue(forKey: id)
            }
          }
        }
      }
      return
    }
  }

  private func sha256(path: String) -> String {
    if let d = try? Data(contentsOf: URL(fileURLWithPath: path)) {
      var h = SHA256(); h.update(data: d); let dig = h.finalize()
      return dig.map { String(format:"%02x", $0) }.joined()
    }
    return ""
  }

  // Sending
  func send(kind: String, peerId: String, text: String?, json: [String:Any]?, bytes: FlutterStandardTypedData?, messageId: String?, ttl: NSNumber?, result: @escaping FlutterResult) {
    guard let p = peripherals[peerId] else { result(FlutterError(code:"NO_PEER", message:"peer not seen", details:nil)); return }
    SelfConnect.shared.enqueue(peer: p, wantService: SERVICE_UUID, wantChar: CH_DATA) { ch, err in
      if let err = err { result(FlutterError(code:"CONNECT", message: err, details:nil)); return }
      guard let ch = ch else { result(FlutterError(code:"CONNECT", message:"no char", details:nil)); return }
      let id = messageId ?? UUID().uuidString; let t = ttl?.intValue ?? 2
      var plain = Data()
      if kind == "text" { plain.append("\(id)|\(t)|".data(using: .utf8)!); plain.append((text ?? "").data(using: .utf8)!) }
      else if kind == "json" { plain.append("\(id)|\(t)|".data(using: .utf8)!); plain.append(try! JSONSerialization.data(withJSONObject: json ?? [:], options: [])) }
      else if kind == "bytes" { plain.append("\(id)|\(t)|".data(using: .utf8)!); plain.append(bytes?.data ?? Data()) }
      let tag: UInt8 = (kind == "text") ? 0x11 : (kind == "json" ? 0x12 : 0x13)
      let enc = encrypt(peerId: peerId, data: plain)
      var frame = Data([tag]); frame.append(enc)
      p.writeValue(frame, for: ch, type: .withoutResponse); result(nil)
    }
  }

  private func encrypt(peerId: String, data: Data) -> Data {
    if #available(iOS 13.0, *) {
      if let key = sessionKeys[peerId] {
        let nonce = AES.GCM.Nonce(); let sealed = try! AES.GCM.seal(data, using: key, nonce: nonce)
        return nonce.data + sealed.ciphertext + sealed.tag
      }
    }
    return data
  }

  func sendFile(peerId: String, path: String, result: @escaping FlutterResult) {
    guard let p = peripherals[peerId] else { result(FlutterError(code:"NO_PEER", message:"peer not seen", details:nil)); return }
    let data = (try? Data(contentsOf: URL(fileURLWithPath: path))) ?? Data()
    let transferId = UUID().uuidString; let name = URL(fileURLWithPath: path).lastPathComponent; let total = data.count
    let sha = sha256(path: path)
    SelfConnect.shared.enqueue(peer: p, wantService: SERVICE_UUID, wantChar: CH_DATA) { ch, err in
      if let err = err { result(FlutterError(code:"CONNECT", message: err, details:nil)); return }
      guard let ch = ch else { result(FlutterError(code:"CONNECT", message:"no char", details:nil)); return }
      let mtuPayload = 160
      var man = Data([0x14])
      let manifest = "\(transferId)|2|\(name)|\(total)|\(sha)".data(using: .utf8)!
      man.append(encrypt(peerId: peerId, data: manifest))
      p.writeValue(man, for: ch, type: .withoutResponse)
      var sent = 0
      func sendNext() {
        if sent >= total { self.xferStream.sink?(["type":"done","transferId":transferId,"sent":sent,"total":total]); result(transferId); return }
        let n = min(mtuPayload, total - sent)
        var chunk = Data([0x15])
        var plain = Data("\(transferId)|\(sent)|".data(using: .utf8)!); plain.append(data[sent..<(sent+n)])
        chunk.append(encrypt(peerId: peerId, data: plain))
        p.writeValue(chunk, for: ch, type: .withoutResponse)
        sent += n
        self.xferStream.sink?(["type":"progress","transferId":transferId,"sent":sent,"total":total])
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.008) { sendNext() }
      }
      sendNext()
    }
  }
}

// Connection helper
class SelfConnect: NSObject, CBCentralManagerDelegate, CBPeripheralDelegate {
  static let shared = SelfConnect()
  private var central: CBCentralManager!
  private var queue: [(CBPeripheral, CBUUID, CBUUID, (CBCharacteristic?, String?)->Void)] = []

  override init() { super.init(); central = CBCentralManager(delegate: self, queue: nil) }
  func enqueue(peer: CBPeripheral, wantService: CBUUID, wantChar: CBUUID, done: @escaping (CBCharacteristic?, String?)->Void) {
    peer.delegate = self; queue.append((peer, wantService, wantChar, done)); central.connect(peer, options: nil)
  }
  func centralManagerDidUpdateState(_ central: CBCentralManager) {}
  func centralManager(_ central: CBCentralManager, didConnect peripheral: CBPeripheral) { peripheral.discoverServices(nil) }
  func peripheral(_ peripheral: CBPeripheral, didDiscoverServices error: Error?) {
    if let err = error { complete(peripheral, nil, "DISCOVER \(err.localizedDescription)"); return }
    guard let svc = peripheral.services?.first(where: { $0.uuid == CBUUID(string:"3f0a0001-8c30-4d64-88e8-3f6e1b8ce5c0") }) else { complete(peripheral, nil, "NO_SERVICE"); return }
    peripheral.discoverCharacteristics(nil, for: svc)
  }
  func peripheral(_ peripheral: CBPeripheral, didDiscoverCharacteristicsFor service: CBService, error: Error?) {
    if let err = error { complete(peripheral, nil, "CHAR \(err.localizedDescription)"); return }
    let c = service.characteristics?.first(where: { $0.uuid == CBUUID(string:"3f0a1003-8c30-4d64-88e8-3f6e1b8ce5c0") })
    complete(peripheral, c, c == nil ? "NO_CHAR" : nil)
  }
  private func complete(_ p: CBPeripheral, _ ch: CBCharacteristic?, _ err: String?) {
    if let idx = queue.firstIndex(where: { $0.0.identifier == p.identifier }) {
      let cb = queue[idx].3; queue.remove(at: idx); cb(ch, err)
    }
  }
}
