package com.airc.airc_data.ble

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Base64
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.security.*
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

class BleCore(private val ctx: Context) {

  companion object {
    val SERVICE_UUID: UUID = UUID.fromString("3f0a0001-8c30-4d64-88e8-3f6e1b8ce5c0")
    val CH_PROFILE:  UUID = UUID.fromString("3f0a1001-8c30-4d64-88e8-3f6e1b8ce5c0")
    val CH_CTRL:     UUID = UUID.fromString("3f0a1002-8c30-4d64-88e8-3f6e1b8ce5c0")
    val CH_DATA:     UUID = UUID.fromString("3f0a1003-8c30-4d64-88e8-3f6e1b8ce5c0")
    const val NOTIF_CHANNEL = "airc_channel"
  }

  private val peersSink = arrayListOf<EventChannel.EventSink>()
  private val msgSink = arrayListOf<EventChannel.EventSink>()
  private val xferSink = arrayListOf<EventChannel.EventSink>()

  val peersStreamHandler = object: EventChannel.StreamHandler {
    override fun onListen(args: Any?, events: EventChannel.EventSink?) { if (events!=null) peersSink.add(events) }
    override fun onCancel(args: Any?) {}
  }
  val messagesStreamHandler = object: EventChannel.StreamHandler {
    override fun onListen(args: Any?, events: EventChannel.EventSink?) { if (events!=null) msgSink.add(events) }
    override fun onCancel(args: Any?) {}
  }
  val transfersStreamHandler = object: EventChannel.StreamHandler {
    override fun onListen(args: Any?, events: EventChannel.EventSink?) { if (events!=null) xferSink.add(events) }
    override fun onCancel(args: Any?) {}
  }

  private val peers = ConcurrentHashMap<String, MutableMap<String, Any>>() // peerId -> map
  private val connections = ConcurrentHashMap<String, BluetoothGatt>()     // peerId -> GATT

  private lateinit var bt: BluetoothAdapter
  private var scanner: BluetoothLeScanner? = null
  private var advertiser: BluetoothLeAdvertiser? = null
  private var scanning = false
  private var advertising = false

  private var user: Map<String, Any?> = emptyMap()
  private var options: Map<String, Any?> = emptyMap()

  // GATT server
  private var gattServer: BluetoothGattServer? = null
  private lateinit var gattManager: BluetoothManager

  // Security: ephemeral ECDH session keys per connection (peerId -> key)
  private val sessionKeys = ConcurrentHashMap<String, ByteArray>()

  // File assembly: messageId -> (file, received, total, sha256)
  private data class FState(val file: File, var received: Int, var total: Int, var sha256: String)
  private val fileState = ConcurrentHashMap<String, FState>()

  // Persisted queue
  private val queueFile: File by lazy { File(ctx.filesDir, "airc_queue.json") }

  private val main = Handler(Looper.getMainLooper())

  fun init(app: Map<String, Any>?, user: Map<String, Any>?, options: Map<String, Any>?) {
    gattManager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    bt = gattManager.adapter
    scanner = bt.bluetoothLeScanner
    advertiser = bt.bluetoothLeAdvertiser
    this.user = user ?: emptyMap()
    this.options = options ?: emptyMap()
    ensureNotifChannel()
    setupGattServer()
  }

  private fun ensureNotifChannel() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
      nm.createNotificationChannel(NotificationChannel(NOTIF_CHANNEL, "Airc Messages", NotificationManager.IMPORTANCE_DEFAULT))
    }
  }

  private fun notifyIncoming(title: String, text: String) {
    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      Notification.Builder(ctx, NOTIF_CHANNEL).setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setContentTitle(title).setContentText(text).build()
    } else Notification()
    nm.notify((Math.random()*1_000_000).toInt(), n)
  }

  private fun setupGattServer() {
    gattServer = gattManager.openGattServer(ctx, object: BluetoothGattServerCallback() {
      override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
        if (characteristic.uuid == CH_PROFILE) {
          val profile = JSONObject(user.mapValues { it.value ?: JSONObject.NULL as Any }).toString().toByteArray(Charsets.UTF_8)
          gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, profile)
        } else gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
      }
      override fun onCharacteristicWriteRequest(device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
                                                preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?) {
        if (characteristic.uuid == CH_DATA && value!=null) { handleIncomingPayload(device, value); if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null) }
        else { if (responseNeeded) gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null) }
      }
    })
    val service = BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
    val profileCh = BluetoothGattCharacteristic(CH_PROFILE, BluetoothGattCharacteristic.PROPERTY_READ, BluetoothGattCharacteristic.PERMISSION_READ)
    val ctrlCh = BluetoothGattCharacteristic(CH_CTRL, BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_WRITE)
    val dataCh = BluetoothGattCharacteristic(CH_DATA, BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_WRITE)
    service.addCharacteristic(profileCh); service.addCharacteristic(ctrlCh); service.addCharacteristic(dataCh)
    gattServer?.addService(service)
  }

  // ---- Crypto helpers (ECDH P-256 + HKDF-SHA256 -> AES-128-GCM) ----
  private fun deriveSession(peerId: String, theirPub: ByteArray): ByteArray {
    val kpg = KeyPairGenerator.getInstance("EC")
    kpg.initialize(ECGenParameterSpec("secp256r1"))
    val kp = kpg.generateKeyPair()
    val ka = KeyAgreement.getInstance("ECDH")
    ka.init(kp.private)
    val kf = java.security.spec.X509EncodedKeySpec(theirPub)
    val kfPub = KeyFactory.getInstance("EC").generatePublic(kf)
    ka.doPhase(kfPub, true)
    val shared = ka.generateSecret()
    // HKDF-SHA256 to 16 bytes
    return hkdf(shared, "airc".toByteArray(Charsets.UTF_8), 16)
  }
  private fun hkdf(ikm: ByteArray, info: ByteArray, len: Int): ByteArray {
    val prk = hmacSha256(ByteArray(32), ikm) // salt=0
    var out = ByteArray(0)
    var t = ByteArray(0)
    var c: Byte = 1
    while (out.size < len) {
      val mac = Mac.getInstance("HmacSHA256")
      mac.init(SecretKeySpec(prk, "HmacSHA256"))
      mac.update(t); mac.update(info); mac.update(byteArrayOf(c))
      t = mac.doFinal()
      out += t
      c = (c + 1).toByte()
    }
    return out.copyOf(len)
  }
  private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
  }
  private fun aesGcmEncrypt(key: ByteArray, plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    val iv = ByteArray(12); SecureRandom().nextBytes(iv)
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    val ct = cipher.doFinal(plain)
    return iv + ct
  }
  private fun aesGcmDecrypt(key: ByteArray, cipherText: ByteArray): ByteArray {
    val iv = cipherText.copyOfRange(0, 12)
    val ct = cipherText.copyOfRange(12, cipherText.size)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    return cipher.doFinal(ct)
  }

  // ---- Incoming frames ----
  private fun handleIncomingPayload(device: BluetoothDevice, bytes: ByteArray) {
    if (bytes.isEmpty()) return
    val kind = bytes[0].toInt()
    when (kind) {
      0x01 -> { // ECDH pubkey exchange (their pubkey)
        val key = deriveSession(device.address, bytes.copyOfRange(1, bytes.size))
        sessionKeys[device.address] = key
      }
      0x0F -> { val id = String(bytes, 1, bytes.size-1, Charsets.UTF_8); val msg = mapOf("fromPeerId" to device.address, "kind" to "ack", "payload" to id, "messageId" to id); msgSink.forEach { it.success(msg) } }
      0x11, 0x12, 0x13 -> { // encrypted payloads
        val key = sessionKeys[device.address]
        val dec = if (key != null) aesGcmDecrypt(key, bytes.copyOfRange(1, bytes.size)) else bytes.copyOfRange(1, bytes.size)
        val s = String(dec, Charsets.UTF_8)
        if (kind == 0x13) {
          val parts = s.split("|", limit=2)
          val id = parts[0]; val ttl = parts.getOrNull(1)?.toIntOrNull() ?: 0
          val msg = mapOf("fromPeerId" to device.address, "kind" to "bytes", "payload" to "", "messageId" to id, "ttl" to ttl)
          msgSink.forEach { it.success(msg) }
          sendAck(device, id)
        } else {
          val firstSep = s.indexOf('|'); val secondSep = s.indexOf('|', firstSep+1)
          val id = s.substring(0, firstSep); val ttl = s.substring(firstSep+1, secondSep).toIntOrNull() ?: 0
          val body = s.substring(secondSep+1)
          val kk = if (kind == 0x11) "text" else "json"
          msgSink.forEach { it.success(mapOf("fromPeerId" to device.address, "kind" to kk, "payload" to body, "messageId" to id, "ttl" to ttl)) }
          sendAck(device, id)
        }
      }
      0x14 -> { // file manifest: id|ttl|name|total|sha256 (encrypted)
        val key = sessionKeys[device.address]
        val dec = if (key != null) aesGcmDecrypt(key, bytes.copyOfRange(1, bytes.size)) else bytes.copyOfRange(1, bytes.size)
        val s = String(dec, Charsets.UTF_8)
        val parts = s.split("|")
        if (parts.size >= 5) {
          val id = parts[0]; val ttl = parts[1].toIntOrNull()?:0; val name = parts[2]; val total = parts[3].toIntOrNull()?:0; val sha = parts[4]
          val out = File(ctx.cacheDir, "airc_"+id+"_"+name)
          fileState[id] = FState(out, 0, total, sha)
          xferSink.forEach { it.success(mapOf("type":"request","transferId":id,"total":total,"messageId":id)) }
          sendAck(device, id)
        }
      }
      0x15 -> { // file chunk: id|offset|<bytes> (encrypted)
        val key = sessionKeys[device.address]
        val dec = if (key != null) aesGcmDecrypt(key, bytes.copyOfRange(1, bytes.size)) else bytes.copyOfRange(1, bytes.size)
        val pipe = dec.indexOf('|'.code.toByte())
        val pipe2 = dec.indexOf('|'.code.toByte(), pipe+1)
        val id = String(dec, 0, pipe, Charsets.UTF_8)
        val off = String(dec, pipe+1, pipe2-(pipe+1), Charsets.UTF_8).toIntOrNull()?:0
        val st = fileState[id] ?: return
        val chunk = dec.copyOfRange(pipe2+1, dec.size)
        val fos = FileOutputStream(st.file, true); fos.write(chunk); fos.close()
        st.received = off + chunk.size
        xferSink.forEach { it.success(mapOf("type":"progress","transferId":id,"sent":st.received,"total":st.total)) }
        if (st.received >= st.total) {
          val calc = sha256(st.file.readBytes())
          val ok = calc.equals(st.sha256, ignoreCase = true)
          xferSink.forEach { it.success(mapOf("type":"received","transferId":id,"path": st.file.absolutePath, "total": st.total, "sha256": calc, "ok": ok)) }
          fileState.remove(id)
        }
      }
      else -> { /* ignore legacy */ }
    }
  }

  private fun sha256(b: ByteArray): String {
    val md = MessageDigest.getInstance("SHA-256"); val d = md.digest(b)
    return d.joinToString("") { String.format("%02x", it) }
  }

  private fun sendAck(device: BluetoothDevice, id: String) {
    val ch = gattServer?.getService(SERVICE_UUID)?.getCharacteristic(CH_DATA) ?: return
    ch.value = byteArrayOf(0x0F) + id.toByteArray(Charsets.UTF_8)
    gattServer?.notifyCharacteristicChanged(device, ch, false)
  }

  fun requestPermissions(activity: Activity?, result: MethodChannel.Result) {
    if (activity == null) { result.error("NO_ACTIVITY", "No activity", null); return }
    val need = mutableListOf<String>()
    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.BLUETOOTH_SCAN)
    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.BLUETOOTH_CONNECT)
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.R && ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.ACCESS_FINE_LOCATION)
    if (need.isEmpty()) { result.success(null); return }
    ActivityCompat.requestPermissions(activity, need.toTypedArray(), 9001)
    result.success(null)
  }

  fun start() {
    if (!scanning) {
      val filters = listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE_UUID)).build())
      val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
      scanner?.startScan(filters, settings, callback); scanning = true
    }
    if (!advertising) {
      val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setConnectable(true).build()
      val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE_UUID)).setIncludeDeviceName(true).build()
      advertiser?.startAdvertising(settings, data, advCallback); advertising = true
    }
  }

  fun stop() {
    if (scanning) { scanner?.stopScan(callback); scanning = false }
    if (advertising) { advertiser?.stopAdvertising(advCallback); advertising = false }
  }

  private val callback = object: ScanCallback() {
    override fun onScanResult(callbackType: Int, result: ScanResult) {
      val dev = result.device ?: return
      val id = dev.address ?: return
      val rssi = result.rssi
      val map = peers.getOrPut(id) { mutableMapOf("id" to id) }
      map["rssi"] = rssi; map["lastSeen"] = System.currentTimeMillis(); map["name"] = result.scanRecord?.deviceName
      emitPeers()
      // try flush queue for this peer
      flushQueueToPeer(id)
    }
  }
  private val advCallback = object: AdvertiseCallback() {}
  private fun emitPeers() { val list = peers.values.map { it.toMap() }; peersSink.forEach { it.success(list) } }

  private fun getOrConnect(peerId: String, onReady: (BluetoothGatt, BluetoothGattCharacteristic) -> Unit, onError: (String)->Unit) {
    val existing = connections[peerId]; if (existing != null) {
      val ch = findDataCharacteristic(existing); if (ch != null) { onReady(existing, ch); return }
    }
    val dev = bt.getRemoteDevice(peerId)
    dev.connectGatt(ctx, false, object: BluetoothGattCallback() {
      override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (newState == BluetoothProfile.STATE_CONNECTED) { gatt.discoverServices() } else if (newState == BluetoothProfile.STATE_DISCONNECTED) { connections.remove(peerId) }
      }
      override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (status == BluetoothGatt.GATT_SUCCESS) {
          connections[peerId] = gatt; val ch = findDataCharacteristic(gatt)
          if (ch != null) { // send our ECDH pubkey first time
            if (!sessionKeys.containsKey(peerId)) {
              val kp = KeyPairGenerator.getInstance("EC"); kp.initialize(ECGenParameterSpec("secp256r1"))
              val pub = kp.generateKeyPair().public.encoded
              ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE; ch.value = byteArrayOf(0x01) + pub; gatt.writeCharacteristic(ch)
            }
            onReady(gatt, ch)
          } else onError("NO_CH_DATA")
        } else onError("DISCOVER_FAIL_$status")
      }
    })
  }

  private fun findDataCharacteristic(gatt: BluetoothGatt): BluetoothGattCharacteristic? {
    val svc = gatt.getService(SERVICE_UUID) ?: return null
    return svc.getCharacteristic(CH_DATA)
  }

  // Persisted queue helpers
  private data class QItem(val peerId: String, val kind: String, val payload: String, val messageId: String, val ttl: Int)
  private fun enqueue(item: QItem) {
    if (!(options["persistQueue"] as? Boolean ?: true)) return
    val arr = readQueue().toMutableList(); arr.add(item)
    writeQueue(arr)
  }
  private fun readQueue(): List<QItem> {
    return try {
      val t = queueFile.readText()
      if (t.isBlank()) emptyList() else org.json.JSONArray(t).let { ja ->
        (0 until ja.length()).map { i ->
          val o = ja.getJSONObject(i)
          QItem(o.getString("peerId"), o.getString("kind"), o.getString("payload"), o.getString("messageId"), o.optInt("ttl",2))
        }
      }
    } catch (_: Exception) { emptyList() }
  }
  private fun writeQueue(items: List<QItem>) {
    val ja = org.json.JSONArray()
    for (it in items) { val o = org.json.JSONObject(); o.put("peerId", it.peerId); o.put("kind", it.kind); o.put("payload", it.payload); o.put("messageId", it.messageId); o.put("ttl", it.ttl); ja.put(o) }
    queueFile.writeText(ja.toString())
  }
  private fun flushQueueToPeer(peerId: String) {
    val items = readQueue().filter { it.peerId == peerId }
    if (items.isEmpty()) return
    val rest = readQueue().filter { it.peerId != peerId }
    writeQueue(rest)
    for (it in items) {
      val call = MethodCall("send", mapOf("kind" to it.kind, "peerId" to it.peerId, "text" to it.payload, "messageId" to it.messageId, "ttl" to it.ttl))
      send(call, object: MethodChannel.Result {
        override fun success(p0: Any?) {}
        override fun error(code: String?, msg: String?, details: Any?) { enqueue(it) }
        override fun notImplemented() { enqueue(it) }
      })
    }
  }

  fun send(call: MethodCall, result: MethodChannel.Result) {
    val kind = call.argument<String>("kind") ?: return result.error("ARG", "no kind", null)
    val peerId = call.argument<String>("peerId") ?: return result.error("ARG", "no peerId", null)
    val msgId = call.argument<String>("messageId") ?: UUID.randomUUID().toString()
    val ttl = call.argument<Int>("ttl") ?: 2

    getOrConnect(peerId, onReady = { gatt, ch ->
      val key = sessionKeys[peerId]
      fun pack(s: String, tag: Byte): ByteArray {
        val data = s.toByteArray(Charsets.UTF_8)
        val enc = if (key != null) aesGcmEncrypt(key, data) else data
        return byteArrayOf(tag) + enc
      }
      val payload = when (kind) {
        "text" -> pack("${msgId}|${ttl}|"+(call.argument<String>("text") ?: ""), 0x11)
        "json" -> pack("${msgId}|${ttl}|"+ (call.argument<Map<String, Any?>>("json")?: emptyMap()).toString(), 0x12)
        "bytes" -> {
          val raw = call.argument<ByteArray>("bytes") ?: ByteArray(0)
          val base = "${msgId}|${ttl}|".toByteArray(Charsets.UTF_8) + raw
          val enc = if (key != null) aesGcmEncrypt(key, base) else base
          byteArrayOf(0x13) + enc
        }
        else -> null
      }
      if (payload == null) { result.error("ARG", "bad kind", null); return@getOrConnect }
      ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE; ch.value = payload
      val ok = gatt.writeCharacteristic(ch)
      if (ok) result.success(null) else { enqueue(QItem(peerId, kind, call.argument<String>("text") ?: "", msgId, ttl)); result.error("WRITE_FAIL", "writeCharacteristic=false", null) }
    }, onError = { err -> enqueue(QItem(peerId, kind, call.argument<String>("text") ?: "", msgId, ttl)); result.error("CONNECT", err, null) })
  }

  fun sendFile(call: MethodCall, result: MethodChannel.Result) {
    val peerId = call.argument<String>("peerId") ?: return result.error("ARG", "no peerId", null)
    val path = call.argument<String>("path") ?: return result.error("ARG", "no path", null)
    val file = java.io.File(path); val fileBytes = try { file.readBytes() } catch (e: Exception) { return result.error("IO", e.message, null) }
    val transferId = UUID.randomUUID().toString()
    val name = file.name; val total = fileBytes.size; val sha = sha256(fileBytes)

    getOrConnect(peerId, onReady = { gatt, ch ->
      val key = sessionKeys[peerId]
      val mtuPayload = 160
      // manifest
      val manPlain = "${transferId}|2|${name}|${total}|${sha}".toByteArray(Charsets.UTF_8)
      val manEnc = if (key != null) aesGcmEncrypt(key, manPlain) else manPlain
      ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE; ch.value = byteArrayOf(0x14) + manEnc; gatt.writeCharacteristic(ch)

      var sent = 0
      fun sendNext() {
        if (sent >= total) {
          xferSink.forEach { it.success(mapOf("type" to "done", "transferId" to transferId, "sent" to sent, "total" to total)) }
          result.success(transferId); return
        }
        val n = kotlin.math.min(mtuPayload, total - sent)
        val header = "${transferId}|${sent}|".toByteArray(Charsets.UTF_8)
        var chunk = ByteArray(header.size + n); System.arraycopy(header,0,chunk,0,header.size); System.arraycopy(fileBytes, sent, chunk, header.size, n)
        val enc = if (key != null) aesGcmEncrypt(key, chunk) else chunk
        val frame = byteArrayOf(0x15) + enc
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE; ch.value = frame
        val ok = gatt.writeCharacteristic(ch)
        if (!ok) { result.error("WRITE_FAIL", "chunk write failed", null); return }
        sent += n
        xferSink.forEach { it.success(mapOf("type" to "progress", "transferId" to transferId, "sent" to sent, "total" to total)) }
        main.postDelayed({ sendNext() }, 8)
      }
      sendNext()
    }, onError = { err -> result.error("CONNECT", err, null) })
  }

  fun groupCreate(call: MethodCall): String = UUID.randomUUID().toString()
  fun sendGroup(call: MethodCall, result: MethodChannel.Result) { result.error("NYI", "Use Dart-side group fanout", null) }

  fun broadcast(call: MethodCall, result: MethodChannel.Result) {
    val kind = call.argument<String>("kind") ?: return result.error("ARG", "no kind", null)
    val list = peers.keys().toList(); var errors = 0; var done = 0
    for (id in list) {
      val args = mutableMapOf<String, Any?>("kind" to kind, "peerId" to id)
      if (kind == "text") args["text"] = call.argument<String>("text")
      if (kind == "file") args["path"] = call.argument<String>("path")
      send(MethodCall("send", args), object: MethodChannel.Result { override fun success(p0: Any?) { done++ }
        override fun error(code: String?, msg: String?, details: Any?) { errors++ } override fun notImplemented() { errors++ } })
    }
    result.success(mapOf("sent" to done, "errors" to errors))
  }
}
