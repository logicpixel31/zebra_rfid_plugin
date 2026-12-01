package com.logicpixel.zebra_rfid_plugin

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.annotation.NonNull
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import com.zebra.rfid.api3.*
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

/** ZebraRfidPlugin */
class ZebraRfidPlugin : FlutterPlugin, MethodCallHandler, ActivityAware {
    private lateinit var channel: MethodChannel
    private lateinit var tagReadEventChannel: EventChannel
    private lateinit var statusEventChannel: EventChannel
    private lateinit var debugLogEventChannel: EventChannel
    private lateinit var context: Context

    private var rfidManager: RfidManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    // Sink for the debug-log EventChannel; null until Dart subscribes.
    @Volatile private var debugLogSink: EventChannel.EventSink? = null

    // Ring buffer that holds log lines produced before Dart subscribes.
    // Capped at 300 entries so we don't leak memory if Dart never attaches.
    private val debugLogBuffer = ArrayDeque<Map<String, String>>(300)

    companion object {
        private const val TAG = "ZebraRfidPlugin"
        private const val CHANNEL_NAME = "zebra_rfid_plugin"
        private const val TAG_READ_EVENT_CHANNEL = "zebra_rfid_plugin/tag_read_events"
        private const val STATUS_EVENT_CHANNEL = "zebra_rfid_plugin/status_events"
        private const val DEBUG_LOG_EVENT_CHANNEL = "zebra_rfid_plugin/debug_logs"
    }

    // Silences the beeper when the app goes to the background, even if Dart does
    // not get to run. onActivityStopped, not Paused: a permission dialog or the
    // notification shade must not cut it off.
    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityStarted(activity: Activity) {}
        override fun onActivityResumed(activity: Activity) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivityStopped(activity: Activity) { rfidManager?.onAppBackground() }
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }

    override fun onAttachedToEngine(@NonNull flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        context = flutterPluginBinding.applicationContext

        channel = MethodChannel(flutterPluginBinding.binaryMessenger, CHANNEL_NAME)
        channel.setMethodCallHandler(this)

        tagReadEventChannel = EventChannel(flutterPluginBinding.binaryMessenger, TAG_READ_EVENT_CHANNEL)
        statusEventChannel  = EventChannel(flutterPluginBinding.binaryMessenger, STATUS_EVENT_CHANNEL)
        debugLogEventChannel = EventChannel(flutterPluginBinding.binaryMessenger, DEBUG_LOG_EVENT_CHANNEL)

        debugLogEventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                debugLogSink = events
                // Flush buffered lines that arrived before Dart subscribed.
                mainHandler.post {
                    synchronized(debugLogBuffer) {
                        debugLogBuffer.forEach { debugLogSink?.success(it) }
                        debugLogBuffer.clear()
                    }
                }
            }
            override fun onCancel(arguments: Any?) {
                debugLogSink = null
            }
        })

        // Forward every RfidLog entry to Dart, or buffer it until Dart subscribes.
        RfidLog.externalLogger = { level, tag, message, _ ->
            val entry = mapOf("level" to level, "tag" to tag, "message" to message)
            val sink = debugLogSink
            if (sink != null) {
                mainHandler.post { sink.success(entry) }
            } else {
                synchronized(debugLogBuffer) {
                    if (debugLogBuffer.size >= 300) debugLogBuffer.removeFirst()
                    debugLogBuffer.addLast(entry)
                }
            }
        }

        rfidManager = RfidManager(context, tagReadEventChannel, statusEventChannel)
        (context as? Application)?.registerActivityLifecycleCallbacks(lifecycleCallbacks)
        RfidLog.d(TAG, "Plugin attached to engine")
    }

    override fun onMethodCall(@NonNull call: MethodCall, @NonNull result: Result) {
        // Called up to 10 times a second while locating; would flood the log file.
        if (call.method != "updateBeeper") RfidLog.d(TAG, "onMethodCall → ${call.method}")
        when (call.method) {
            "initialize" -> {
                val transportType = call.argument<String>("transportType") ?: "SERVICE_USB"
                rfidManager?.initialize(transportType, result)
            }
            "getAvailableReaders" -> {
                rfidManager?.getAvailableReaders(result)
            }
            "connect" -> {
                val readerName = call.argument<String>("readerName")
                if (readerName != null) {
                    rfidManager?.connect(readerName, result)
                } else {
                    result.error("INVALID_ARGUMENT", "Reader name is required", null)
                }
            }
            "disconnect" -> {
                rfidManager?.disconnect(result)
            }
            "isConnected" -> {
                rfidManager?.isConnected(result)
            }
            "startInventory" -> {
                rfidManager?.startInventory(result)
            }
            "stopInventory" -> {
                rfidManager?.stopInventory(result)
            }
            "writeTag" -> {
                val tagId = call.argument<String>("tagId")
                val data = call.argument<String>("data")
                val memoryBank = call.argument<String>("memoryBank") ?: "EPC"
                val offset = call.argument<Int>("offset") ?: 0
                
                if (tagId != null && data != null) {
                    rfidManager?.writeTag(tagId, data, memoryBank, offset, result)
                } else {
                    result.error("INVALID_ARGUMENT", "TagId and data are required", null)
                }
            }
            "startLocationing" -> {
                val tagId = call.argument<String>("tagId")
                if (tagId != null) {
                    rfidManager?.startLocationing(tagId, result)
                } else {
                    result.error("INVALID_ARGUMENT", "TagId is required", null)
                }
            }
            "stopLocationing" -> {
                rfidManager?.stopLocationing(result)
            }
            "applyLocateProfile" -> {
                rfidManager?.applyLocateProfile(result)
            }
            "restoreLocateProfile" -> {
                rfidManager?.restoreLocateProfile(result)
            }
            "setTriggerMode" -> {
                rfidManager?.setTriggerMode(call.argument<String>("mode") ?: "", result)
            }
            "startBeeper" -> {
                rfidManager?.startBeeper(
                    call.argument<Int>("volume") ?: ProximityBeeper.DEFAULT_VOLUME, result)
            }
            "updateBeeper" -> {
                rfidManager?.updateBeeper(call.argument<Int>("level") ?: 0, result)
            }
            "stopBeeper" -> {
                rfidManager?.stopBeeper(result)
            }
            "setKeepScreenOn" -> {
                keepScreenOn = call.argument<Boolean>("on") ?: false
                applyKeepScreenOn()
                result.success(null)
            }
            "configureReader" -> {
                val config = call.arguments as? Map<String, Any>
                if (config != null) {
                    rfidManager?.configureReader(config, result)
                } else {
                    result.error("INVALID_ARGUMENT", "Configuration is required", null)
                }
            }
            "getReaderConfig" -> {
                rfidManager?.getReaderConfig(result)
            }
            "setAntennaPower" -> {
                val powerLevel = call.argument<Int>("powerLevel")
                if (powerLevel != null) {
                    rfidManager?.setAntennaPower(powerLevel, result)
                } else {
                    result.error("INVALID_ARGUMENT", "Power level is required", null)
                }
            }
            "setBeeper" -> {
                val enabled = call.argument<Boolean>("enabled") ?: false
                rfidManager?.setBeeper(enabled, result)
            }
            "getBatteryLevel" -> {
                rfidManager?.getBatteryLevel(result)
            }
            "dispose" -> {
                rfidManager?.dispose(result)
            }
            else -> {
                result.notImplemented()
            }
        }
    }

    // ─── Keep screen on ─────────────────────────────────────────────────────
    // Main thread only, as are method calls and the activity callbacks.

    private var activity: Activity? = null
    private var keepScreenOn = false

    private fun applyKeepScreenOn(on: Boolean = keepScreenOn) {
        val window = activity?.window ?: return
        try {
            if (on) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (e: Exception) {
            RfidLog.w(TAG, "Keep screen on ($on) not applied: ${e.message}")
        }
    }

    private fun attachActivity(binding: ActivityPluginBinding) {
        activity = binding.activity
        if (keepScreenOn) applyKeepScreenOn()
    }

    private fun detachActivity() {
        if (keepScreenOn) applyKeepScreenOn(false)
        activity = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) = attachActivity(binding)
    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) =
        attachActivity(binding)
    override fun onDetachedFromActivityForConfigChanges() = detachActivity()
    override fun onDetachedFromActivity() = detachActivity()

    override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        RfidLog.d(TAG, "Plugin detached from engine")
        RfidLog.externalLogger = null
        debugLogSink = null
        channel.setMethodCallHandler(null)
        (context as? Application)?.unregisterActivityLifecycleCallbacks(lifecycleCallbacks)
        detachActivity()
        keepScreenOn = false
        rfidManager?.cleanup()
        rfidManager = null
    }
}
