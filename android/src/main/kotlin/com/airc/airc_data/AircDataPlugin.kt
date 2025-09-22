package com.airc.airc_data

import android.app.Activity
import android.content.Context
import androidx.annotation.NonNull
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import com.airc.airc_data.ble.BleCore

class AircDataPlugin: FlutterPlugin, MethodChannel.MethodCallHandler, ActivityAware {

  private lateinit var channel: MethodChannel
  private lateinit var peersEvt: EventChannel
  private lateinit var msgEvt: EventChannel
  private lateinit var xferEvt: EventChannel
  private lateinit var ctx: Context
  private var activity: Activity? = null
  private lateinit var ble: BleCore

  override fun onAttachedToEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
    ctx = binding.applicationContext
    channel = MethodChannel(binding.binaryMessenger, "airc_data/methods")
    channel.setMethodCallHandler(this)
    peersEvt = EventChannel(binding.binaryMessenger, "airc_data/peers")
    msgEvt   = EventChannel(binding.binaryMessenger, "airc_data/messages")
    xferEvt  = EventChannel(binding.binaryMessenger, "airc_data/transfers")
    ble = BleCore(ctx)
    peersEvt.setStreamHandler(ble.peersStreamHandler)
    msgEvt.setStreamHandler(ble.messagesStreamHandler)
    xferEvt.setStreamHandler(ble.transfersStreamHandler)
  }

  override fun onMethodCall(@NonNull call: MethodCall, @NonNull result: MethodChannel.Result) {
    when (call.method) {
      "init" -> { ble.init(call.argument("app"), call.argument("user"), call.argument("options")); result.success(null) }
      "requestPermissions" -> ble.requestPermissions(activity, result)
      "start" -> { ble.start(); result.success(null) }
      "stop" -> { ble.stop(); result.success(null) }
      "send" -> ble.send(call, result)
      "sendFile" -> ble.sendFile(call, result)
      "groupCreate" -> result.success(ble.groupCreate(call))
      "sendGroup" -> ble.sendGroup(call, result)
      "broadcast" -> ble.broadcast(call, result)
      else -> result.notImplemented()
    }
  }

  override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) { channel.setMethodCallHandler(null) }
  override fun onAttachedToActivity(binding: ActivityPluginBinding) { activity = binding.activity }
  override fun onDetachedFromActivityForConfigChanges() { activity = null }
  override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) { activity = binding.activity }
  override fun onDetachedFromActivity() { activity = null }
}
