package com.logicpixel.zebra_rfid_plugin

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.NonNull
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodChannel.MethodCallHandler
import io.flutter.plugin.common.MethodChannel.Result
import com.zebra.rfid.api3.*
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

/** ZebraRfidPlugin */
class ZebraRfidPlugin : FlutterPlugin, MethodCallHandler {
    private lateinit var channel: MethodChannel
    private lateinit var tagReadEventChannel: EventChannel
    private lateinit var statusEventChannel: EventChannel
    private lateinit var context: Context
    
    private var rfidManager: RfidManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    
    companion object {
        private const val TAG = "ZebraRfidPlugin"
        private const val CHANNEL_NAME = "zebra_rfid_plugin"
        private const val TAG_READ_EVENT_CHANNEL = "zebra_rfid_plugin/tag_read_events"
        private const val STATUS_EVENT_CHANNEL = "zebra_rfid_plugin/status_events"
    }

    override fun onAttachedToEngine(@NonNull flutterPluginBinding: FlutterPlugin.FlutterPluginBinding) {
        context = flutterPluginBinding.applicationContext
        
        channel = MethodChannel(flutterPluginBinding.binaryMessenger, CHANNEL_NAME)
        channel.setMethodCallHandler(this)
        
        tagReadEventChannel = EventChannel(flutterPluginBinding.binaryMessenger, TAG_READ_EVENT_CHANNEL)
        statusEventChannel = EventChannel(flutterPluginBinding.binaryMessenger, STATUS_EVENT_CHANNEL)
        
        rfidManager = RfidManager(context, tagReadEventChannel, statusEventChannel)
    }

    override fun onMethodCall(@NonNull call: MethodCall, @NonNull result: Result) {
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

    override fun onDetachedFromEngine(@NonNull binding: FlutterPlugin.FlutterPluginBinding) {
        channel.setMethodCallHandler(null)
        rfidManager?.cleanup()
        rfidManager = null
    }
}
