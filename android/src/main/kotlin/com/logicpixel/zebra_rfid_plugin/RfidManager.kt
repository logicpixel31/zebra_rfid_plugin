package com.logicpixel.zebra_rfid_plugin

import android.content.Context
import android.os.AsyncTask
import android.os.Handler
import android.os.Looper
import android.util.Log
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import com.zebra.rfid.api3.*
import java.util.*
import android.os.Build
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver

class RfidManager(
    private val context: Context,
    private val tagReadEventChannel: EventChannel,
    private val statusEventChannel: EventChannel
) : RfidEventsListener {

    companion object {
        private const val TAG = "RfidManager"
    }

    private var readers: Readers? = null
    private var reader: RFIDReader? = null
    private var readerDevice: ReaderDevice? = null
    private var availableReadersList: ArrayList<ReaderDevice>? = null
    
    private var tagReadEventSink: EventChannel.EventSink? = null
    private var statusEventSink: EventChannel.EventSink? = null
    
    private val mainHandler = Handler(Looper.getMainLooper())
    
    // Keep track of unique tags and their counts
    private val tagCache = HashMap<String, TagInfo>()
    
    // Track locationing state
    private var isLocationing = false
    private var locationingTagId: String? = null
    
    // Track write operation state to prevent auto-restart during writes
    private var isWriting = false

    init {
        setupEventChannels()
    }

    private fun setupEventChannels() {
        tagReadEventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                tagReadEventSink = events
                Log.d(TAG, "Tag read event stream started")
            }

            override fun onCancel(arguments: Any?) {
                tagReadEventSink = null
                Log.d(TAG, "Tag read event stream cancelled")
            }
        })

        statusEventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                statusEventSink = events
                Log.d(TAG, "Status event stream started")
            }

            override fun onCancel(arguments: Any?) {
                statusEventSink = null
                Log.d(TAG, "Status event stream cancelled")
            }
        })
    }

  fun initialize(transportType: String, result: MethodChannel.Result) {
    try {
        val transport = when (transportType) {
            "SERVICE_USB" -> ENUM_TRANSPORT.SERVICE_USB
            "SERVICE_SERIAL" -> ENUM_TRANSPORT.SERVICE_SERIAL
            else -> ENUM_TRANSPORT.SERVICE_USB
        }

        if (readers == null) {
            // FIX: Use the wrapper if on Android 13+
            val safeContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Android13ContextWrapper(context)
            } else {
                context
            }

            // Pass safeContext instead of 'context'
            readers = Readers(safeContext, transport)
        }

        Log.d(TAG, "RFID SDK initialized with transport: $transportType")
        result.success(true)
    } catch (e: Exception) {
        Log.e(TAG, "Error initializing SDK", e)
        result.error("INIT_ERROR", e.message, null)
    }
}

    fun getAvailableReaders(result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                availableReadersList = readers?.GetAvailableRFIDReaderList()
                
                val readersList = mutableListOf<Map<String, Any>>()
                availableReadersList?.forEach { device ->
                    val readerMap = mapOf(
                        "name" to (device.name ?: ""),
                        "address" to (device.address ?: ""),
                        "model" to (device.name ?: ""),
                        "isConnected" to false
                    )
                    readersList.add(readerMap)
                }
                
                Log.d(TAG, "Found ${readersList.size} readers")
                mainHandler.post {
                    result.success(readersList)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error getting available readers", e)
                mainHandler.post {
                    result.error("READER_LIST_ERROR", e.message, null)
                }
            }
        }
    }

    fun connect(readerName: String, result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                // Find the reader device
                readerDevice = availableReadersList?.find { it.name == readerName }
                
                if (readerDevice == null) {
                    mainHandler.post {
                        result.error("READER_NOT_FOUND", "Reader $readerName not found", null)
                    }
                    return@execute
                }
                
                // Get the RFIDReader instance
                reader = readerDevice?.rfidReader
                
                if (reader != null) {
                    // Connect to the reader FIRST
                    reader?.connect()
                    
                    if (reader?.isConnected == true) {
                        // Register for events AFTER successful connection
                        reader?.Events?.addEventsListener(this@RfidManager)
                        Log.d(TAG, "Event listener registered")
                        
                        // Configure events
                        configureReaderEvents()
                        
                        // Configure trigger for continuous operation (CRITICAL FIX)
                        configureTriggerForContinuousScanning()
                        
                        Log.d(TAG, "Connected to reader: $readerName")
                        
                        // Send connection status event
                        sendStatusEvent("READER_CONNECTED", "Connected to $readerName")
                        
                        mainHandler.post {
                            result.success(true)
                        }
                    } else {
                        mainHandler.post {
                            result.error("CONNECTION_FAILED", "Failed to connect to reader", null)
                        }
                    }
                } else {
                    mainHandler.post {
                        result.error("READER_NULL", "Reader instance is null", null)
                    }
                }
            } catch (e: InvalidUsageException) {
                Log.e(TAG, "Invalid usage exception", e)
                mainHandler.post {
                    result.error("INVALID_USAGE", e.message, null)
                }
            } catch (e: OperationFailureException) {
                Log.e(TAG, "Operation failure exception", e)
                mainHandler.post {
                    result.error("OPERATION_FAILED", e.vendorMessage ?: e.message, null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error connecting to reader", e)
                mainHandler.post {
                    result.error("CONNECTION_ERROR", e.message, null)
                }
            }
        }
    }

    private fun configureReaderEvents() {
        try {
            Log.d(TAG, "Configuring reader events...")
            reader?.Events?.setTagReadEvent(true)
            Log.d(TAG, "Tag read event enabled")
            reader?.Events?.setReaderDisconnectEvent(true)
            Log.d(TAG, "Reader disconnect event enabled")
            reader?.Events?.setInventoryStartEvent(true)
            Log.d(TAG, "Inventory start event enabled")
            reader?.Events?.setInventoryStopEvent(true)
            Log.d(TAG, "Inventory stop event enabled")
            reader?.Events?.setBatteryEvent(true)
            Log.d(TAG, "Battery event enabled")
            reader?.Events?.setHandheldEvent(true)
            Log.d(TAG, "Handheld event enabled")
            Log.d(TAG, "All reader events configured successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring reader events", e)
        }
    }
    
   private fun configureTriggerForContinuousScanning() {
        try {
            Log.d(TAG, "Configuring trigger for continuous scanning...")
            
            val config = reader?.Config
            if (config == null) {
                Log.e(TAG, "Config is null, cannot configure trigger")
                return
            }
            
            // ===== START TRIGGER CONFIGURATION =====
            val startTrigger = config.getStartTrigger()
            if (startTrigger == null) return
            
            // Start immediately when we call perform()
            startTrigger.triggerType = START_TRIGGER_TYPE.START_TRIGGER_TYPE_IMMEDIATE
            
            // Ensure handheld trigger (button) doesn't interfere
            val handheldTrigger = startTrigger.Handheld
            if (handheldTrigger != null) {
                handheldTrigger.setHandheldTriggerTimeout(0)
            }
            config.setStartTrigger(startTrigger)
            Log.d(TAG, "Start trigger configured (IMMEDIATE)")
            
            // ===== STOP TRIGGER CONFIGURATION (FIXED) =====
            val stopTrigger = config.getStopTrigger()
            if (stopTrigger == null) return
            
            // ERROR WAS HERE: IMMEDIATE meant "Stop Immediately"
            // FIX: Set to DURATION with 0ms (Means Continuous / Run until Stop)
            stopTrigger.triggerType = STOP_TRIGGER_TYPE.STOP_TRIGGER_TYPE_DURATION
            stopTrigger.durationMilliSeconds = 0 
            
            config.setStopTrigger(stopTrigger)
            Log.d(TAG, "Stop trigger configured (DURATION: 0/Continuous)")
            
            Log.d(TAG, "Trigger configured successfully")
            
        } catch (e: Exception) {
            Log.e(TAG, "Error configuring trigger", e)
        }
    }

    fun disconnect(result: MethodChannel.Result) {
        try {
            reader?.disconnect()
            reader = null
            readerDevice = null
            tagCache.clear()
            
            Log.d(TAG, "Disconnected from reader")
            sendStatusEvent("READER_DISCONNECTED", "Disconnected from reader")
            result.success(true)
        } catch (e: Exception) {
            Log.e(TAG, "Error disconnecting", e)
            result.error("DISCONNECT_ERROR", e.message, null)
        }
    }

    fun isConnected(result: MethodChannel.Result) {
        try {
            val connected = reader?.isConnected ?: false
            result.success(connected)
        } catch (e: Exception) {
            result.error("CONNECTION_CHECK_ERROR", e.message, null)
        }
    }

   fun startInventory(result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post {
                        result.error("NOT_CONNECTED", "Reader is not connected", null)
                    }
                    return@execute
                }

                // 1. SAFETY: Clear the write flag just in case it got stuck
                isWriting = false
                
                // 2. Clear tag cache so we get fresh reads
                tagCache.clear()

                try {
                    // 3. Attempt to Start
                    reader?.Actions?.Inventory?.perform()
                    
                    Log.d(TAG, "Inventory started")
                    sendStatusEvent("INVENTORY_STARTED", "Inventory operation started")
                    
                    mainHandler.post { result.success(true) }
                    
                } catch (e: OperationFailureException) {
                    // 4. RECOVERY LOGIC
                    // If perform() fails, the reader is likely in a "Busy" or "Stopping" state.
                    Log.w(TAG, "Inventory start failed (Attempt 1): ${e.vendorMessage}. Attempting to reset reader state...")

                    try {
                        // Force a STOP and wait for the hardware to settle
                        reader?.Actions?.Inventory?.stop()
                        Thread.sleep(500) // 500ms is crucial for the EC50 radio to reset
                        
                        // Try Starting Again
                        reader?.Actions?.Inventory?.perform()
                        
                        Log.d(TAG, "Inventory started (Attempt 2 - Recovered)")
                        sendStatusEvent("INVENTORY_STARTED", "Inventory operation started")
                        mainHandler.post { result.success(true) }
                        
                    } catch (retryE: Exception) {
                        // If it fails twice, it's a real hard error
                        Log.e(TAG, "Inventory start failed completely", retryE)
                        mainHandler.post {
                            result.error("OPERATION_FAILED", "Failed to start scan: ${e.vendorMessage}", null)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error starting inventory", e)
                    mainHandler.post {
                        result.error("INVENTORY_START_ERROR", e.message, null)
                    }
                }
            } catch (e: Exception) {
                // Catch generic async errors
                mainHandler.post { result.error("ASYNC_ERROR", e.message, null) }
            }
        }
    }

    fun stopInventory(result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                reader?.Actions?.Inventory?.stop()
                
                Log.d(TAG, "Inventory stopped")
                sendStatusEvent("INVENTORY_STOPPED", "Inventory operation stopped")
                
                mainHandler.post {
                    result.success(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping inventory", e)
                mainHandler.post {
                    result.error("INVENTORY_STOP_ERROR", e.message, null)
                }
            }
        }
    }

   fun writeTag(tagId: String, data: String, memoryBank: String, offset: Int, result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                // 1. Set flag to prevent auto-restart logic
                isWriting = true
                Log.d(TAG, "=== WRITE TAG START ===")

                // 2. AGGRESSIVE STOP LOGIC
                // The reader CANNOT write if it is scanning. We must ensure it stops.
                try {
                    reader?.Actions?.Inventory?.stop()
                    Log.d(TAG, "Sent Stop Command 1...")
                    Thread.sleep(500) // Wait 500ms for radio to settle
                    
                    // Send stop again just to be sure (Safe to do)
                    reader?.Actions?.Inventory?.stop() 
                    Log.d(TAG, "Sent Stop Command 2...")
                    Thread.sleep(250) 
                } catch (e: Exception) {
                    // Ignore stop errors
                }

                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    isWriting = false
                    return@execute
                }

                // 3. INTELLIGENT OFFSET LOGIC
                var finalOffset = offset
                var finalData = data.uppercase()
                
                val bank = when (memoryBank) {
                    "EPC" -> MEMORY_BANK.MEMORY_BANK_EPC
                    "TID" -> MEMORY_BANK.MEMORY_BANK_TID
                    "USER" -> MEMORY_BANK.MEMORY_BANK_USER
                    "RESERVED" -> MEMORY_BANK.MEMORY_BANK_RESERVED
                    else -> MEMORY_BANK.MEMORY_BANK_EPC
                }

                if (bank == MEMORY_BANK.MEMORY_BANK_EPC && finalOffset == 0) {
                    val len = finalData.length
                    if (len == 24) {
                        Log.d(TAG, "ℹ️ Auto-Detect: Data is 24 chars (Standard EPC). Shifting to Offset 2.")
                        finalOffset = 2
                    } else if (len >= 32) {
                        Log.d(TAG, "ℹ️ Auto-Detect: Data is Full Memory Dump. Skipping CRC, writing to Offset 1.")
                        finalData = finalData.substring(4)
                        finalOffset = 1
                    } else {
                        Log.w(TAG, "⚠️ Auto-Detect: Unknown length. Defaulting to Offset 2.")
                        finalOffset = 2
                    }
                }

                Log.d(TAG, "Write Target -> Offset: $finalOffset | Data: $finalData")

                // 4. SETUP WRITE PARAMS
                val tagAccess = reader?.Actions?.TagAccess ?: throw Exception("TagAccess null")
                val writeParams = tagAccess.WriteAccessParams()
                
                writeParams.setAccessPassword(0) // Int 0, not Long 0L
                writeParams.setMemoryBank(bank)
                writeParams.setOffset(finalOffset)
                writeParams.setWriteData(finalData)
                writeParams.setWriteDataLength(finalData.length / 4)
                writeParams.setWriteRetries(3)

                // 5. CRITICAL: EXECUTE WRITE
                // We wrap this in a specific try-catch for the SDK NPE bug
                try {
                    tagAccess.writeWait(
                        tagId,           
                        writeParams,     
                        null, null, true, 
                        false // useTIDfilter = false (Use EPC to match)
                    )
                    
                    Log.d(TAG, "✅ WRITE SUCCESSFUL")
                    sendStatusEvent("WRITE_SUCCESS", "Success")
                    mainHandler.post { result.success(true) }

                } catch (e: NullPointerException) {
                    // CATCH THE SDK BUG
                    Log.e(TAG, "❌ SDK CRASH (NPE): Reader was likely busy/scanning.")
                    sendStatusEvent("WRITE_FAILED", "Failed: Reader busy. Release trigger and try again.")
                    mainHandler.post { result.error("WRITE_BUSY", "Reader Busy/Scanning", null) }
                } catch (e: Exception) {
                    Log.e(TAG, "❌ Write failed: ${e.message}")
                    val msg = if (e is OperationFailureException) e.vendorMessage else e.message
                    sendStatusEvent("WRITE_FAILED", "Failed: $msg")
                    mainHandler.post { result.error("WRITE_ERROR", msg, null) }
                }

            } catch (e: Exception) {
                mainHandler.post { result.error("UNKNOWN_ERROR", e.message, null) }
            } finally {
                // Wait a moment before allowing scanning to resume
                Thread.sleep(500)
                isWriting = false
                Log.d(TAG, "=== WRITE TAG END ===")
            }
        }
    }

    fun startLocationing(tagId: String, result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post {
                        result.error("NOT_CONNECTED", "Reader is not connected", null)
                    }
                    return@execute
                }
                
                // Check if locationing is supported
                val capabilities = reader?.ReaderCapabilities
                if (capabilities?.isTagLocationingSupported != true) {
                    mainHandler.post {
                        result.error("NOT_SUPPORTED", "Tag locationing is not supported on this reader", null)
                    }
                    return@execute
                }
                
                // Set locationing parameters
                isLocationing = true
                locationingTagId = tagId
                
                // Start locationing
                reader?.Actions?.TagLocationing?.Perform(tagId, null, null)
                
                Log.d(TAG, "Tag locationing started for: $tagId")
                sendStatusEvent("LOCATIONING_STARTED", "Locationing started for tag $tagId")
                
                mainHandler.post {
                    result.success(true)
                }
            } catch (e: InvalidUsageException) {
                Log.e(TAG, "Invalid usage exception", e)
                mainHandler.post {
                    result.error("INVALID_USAGE", e.message, null)
                }
            } catch (e: OperationFailureException) {
                Log.e(TAG, "Operation failure exception", e)
                mainHandler.post {
                    result.error("OPERATION_FAILED", e.vendorMessage ?: e.message, null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error starting locationing", e)
                mainHandler.post {
                    result.error("LOCATIONING_START_ERROR", e.message, null)
                }
            }
        }
    }

    fun stopLocationing(result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                reader?.Actions?.TagLocationing?.Stop()
                isLocationing = false
                locationingTagId = null
                
                Log.d(TAG, "Tag locationing stopped")
                sendStatusEvent("LOCATIONING_STOPPED", "Locationing operation stopped")
                
                mainHandler.post {
                    result.success(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error stopping locationing", e)
                mainHandler.post {
                    result.error("LOCATIONING_STOP_ERROR", e.message, null)
                }
            }
        }
    }

    fun configureReader(config: Map<String, Any>, result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post {
                        result.error("NOT_CONNECTED", "Reader is not connected", null)
                    }
                    return@execute
                }
                
                // Configure antenna power
                config["antennaPower"]?.let { power ->
                    val powerLevel = (power as? Number)?.toInt() ?: 270
                    val antennas = reader?.Config?.Antennas
                    val antennaRfConfig = antennas?.getAntennaRfConfig(1)
                    antennaRfConfig?.transmitPowerIndex = powerLevel
                    antennaRfConfig?.setrfModeTableIndex(0)
                    antennas?.setAntennaRfConfig(1, antennaRfConfig)
                }
                
                // Configure beeper
                config["beeperEnabled"]?.let { enabled ->
                    try {
                        val readerConfig = reader?.Config
                        if (enabled as Boolean) {
                            readerConfig?.setBeeperVolume(BEEPER_VOLUME.HIGH_BEEP)
                        } else {
                            readerConfig?.setBeeperVolume(BEEPER_VOLUME.QUIET_BEEP)
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "Beeper config not available: ${e.message}")
                    }
                }
                
                // Configure session
                config["session"]?.let { session ->
                    val antennas = reader?.Config?.Antennas
                    val singulation = antennas?.getSingulationControl(1)
                    singulation?.session = when (session as String) {
                        "S0" -> SESSION.SESSION_S0
                        "S1" -> SESSION.SESSION_S1
                        "S2" -> SESSION.SESSION_S2
                        "S3" -> SESSION.SESSION_S3
                        else -> SESSION.SESSION_S1
                    }
                    antennas?.setSingulationControl(1, singulation)
                }
                
                // Configure tag population
                config["tagPopulation"]?.let { population ->
                    val antennas = reader?.Config?.Antennas
                    val singulation = antennas?.getSingulationControl(1)
                    singulation?.tagPopulation = (population as Number).toInt().toShort()
                    antennas?.setSingulationControl(1, singulation)
                }
                
                Log.d(TAG, "Reader configured successfully")
                mainHandler.post {
                    result.success(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error configuring reader", e)
                mainHandler.post {
                    result.error("CONFIG_ERROR", e.message, null)
                }
            }
        }
    }

    fun getReaderConfig(result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post {
                        result.error("NOT_CONNECTED", "Reader is not connected", null)
                    }
                    return@execute
                }
                
                val antennas = reader?.Config?.Antennas
                val antennaRfConfig = antennas?.getAntennaRfConfig(1)
                val readerConfig = reader?.Config
                val beeperVolume = readerConfig?.getBeeperVolume()
                val singulation = antennas?.getSingulationControl(1)
                
                val config = mapOf(
                    "antennaPower" to (antennaRfConfig?.transmitPowerIndex ?: 270),
                    "beeperEnabled" to (beeperVolume != BEEPER_VOLUME.QUIET_BEEP),
                    "session" to (singulation?.session?.toString() ?: "S1"),
                    "tagPopulation" to (singulation?.tagPopulation?.toInt() ?: 0)
                )
                
                mainHandler.post {
                    result.success(config)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error getting reader config", e)
                mainHandler.post {
                    result.error("GET_CONFIG_ERROR", e.message, null)
                }
            }
        }
    }

    fun setAntennaPower(powerLevel: Int, result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post {
                        result.error("NOT_CONNECTED", "Reader is not connected", null)
                    }
                    return@execute
                }
                
                val antennas = reader?.Config?.Antennas
                val antennaRfConfig = antennas?.getAntennaRfConfig(1)
                antennaRfConfig?.transmitPowerIndex = powerLevel
                antennaRfConfig?.setrfModeTableIndex(0)
                antennas?.setAntennaRfConfig(1, antennaRfConfig)
                
                Log.d(TAG, "Antenna power set to: $powerLevel")
                mainHandler.post {
                    result.success(true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error setting antenna power", e)
                mainHandler.post {
                    result.error("POWER_SET_ERROR", e.message, null)
                }
            }
        }
    }

    fun setBeeper(enabled: Boolean, result: MethodChannel.Result) {
        AsyncTask.execute {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post {
                        result.error("NOT_CONNECTED", "Reader is not connected", null)
                    }
                    return@execute
                }
                
                try {
                    val readerConfig = reader?.Config
                    if (enabled) {
                        readerConfig?.setBeeperVolume(BEEPER_VOLUME.HIGH_BEEP)
                    } else {
                        readerConfig?.setBeeperVolume(BEEPER_VOLUME.QUIET_BEEP)
                    }
                    
                    Log.d(TAG, "Beeper set to: $enabled")
                    mainHandler.post {
                        result.success(true)
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Beeper config not available: ${e.message}")
                    mainHandler.post {
                        result.success(true)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error setting beeper", e)
                mainHandler.post {
                    result.error("BEEPER_SET_ERROR", e.message, null)
                }
            }
        }
    }

    fun getBatteryLevel(result: MethodChannel.Result) {
        try {
            if (reader?.isConnected != true) {
                result.error("NOT_CONNECTED", "Reader is not connected", null)
                return
            }
            
            // Try to get battery info - may not be available for all readers
            try {
                val config = reader?.Config
                val batteryStats = config?.getBatteryStats()
                val level = batteryStats?.getPercentage() ?: 0
                result.success(level)
            } catch (e: Exception) {
                Log.d(TAG, "Battery info not available: ${e.message}")
                result.success(0)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error getting battery level", e)
            result.error("BATTERY_ERROR", e.message, null)
        }
    }

    fun dispose(result: MethodChannel.Result) {
        try {
            cleanup()
            result.success(true)
        } catch (e: Exception) {
            result.error("DISPOSE_ERROR", e.message, null)
        }
    }

    fun cleanup() {
        try {
            reader?.disconnect()
            readers?.Dispose()
            readers = null
            reader = null
            readerDevice = null
            tagCache.clear()
        } catch (e: Exception) {
            Log.e(TAG, "Error during cleanup", e)
        }
    }

    // RfidEventsListener implementation
    override fun eventReadNotify(rfidReadEvents: RfidReadEvents?) {
        try {
            Log.d(TAG, "eventReadNotify called")
            val tags = reader?.Actions?.getReadTags(100)
            
            Log.d(TAG, "Retrieved ${tags?.size ?: 0} tags from reader")
            
            if (tags != null && tags.isNotEmpty()) {
                for (tagData in tags) {
                    val tagId = tagData.tagID ?: continue
                    
                    Log.d(TAG, "Processing tag: $tagId")
                    
                    // Update or create tag info
                    val tagInfo = tagCache.getOrPut(tagId) {
                        TagInfo(tagId, 0, tagData.peakRSSI?.toInt() ?: 0)
                    }
                    tagInfo.count++
                    tagInfo.rssi = tagData.peakRSSI?.toInt() ?: tagInfo.rssi
                    
                    // Create tag event map
                    val tagEvent = mutableMapOf<String, Any>(
                        "tagId" to tagId,
                        "rssi" to tagInfo.rssi,
                        "count" to tagInfo.count,
                        "memoryBank" to "EPC",
                        "timestamp" to System.currentTimeMillis()
                    )
                    
                    // Add PC value if available
                    tagData.pc?.let { pc ->
                        tagEvent["pc"] = pc.toInt()
                    }
                    
                    // Add location info if locationing
                    if (isLocationing && tagData.isContainsLocationInfo) {
                        try {
                            val locInfo = tagData.LocationInfo
                            val distance = locInfo?.relativeDistance ?: 0
                            tagEvent["locationInfo"] = distance
                        } catch (e: Exception) {
                            Log.d(TAG, "Location info not available")
                        }
                    }
                    
                    Log.d(TAG, "Sending tag event to Flutter: $tagId")
                    
                    // Send tag read event to Flutter
                    mainHandler.post {
                        try {
                            tagReadEventSink?.success(tagEvent)
                            Log.d(TAG, "Tag event sent successfully")
                        } catch (e: Exception) {
                            Log.e(TAG, "Error sending tag event", e)
                        }
                    }
                }
            } else {
                Log.d(TAG, "No tags returned from getReadTags")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in eventReadNotify", e)
        }
    }

    override fun eventStatusNotify(rfidStatusEvents: RfidStatusEvents?) {
        try {
            val statusData = rfidStatusEvents?.StatusEventData ?: return
            val statusType = statusData.statusEventType
            
            when (statusType) {
                STATUS_EVENT_TYPE.HANDHELD_TRIGGER_EVENT -> {
                    val triggerData = statusData.HandheldTriggerEventData
                    val triggerEvent = triggerData?.handheldEvent
                    when (triggerEvent) {
                        HANDHELD_TRIGGER_EVENT_TYPE.HANDHELD_TRIGGER_PRESSED -> {
                            sendStatusEvent("TRIGGER_PRESSED", "Trigger pressed")
                        }
                        HANDHELD_TRIGGER_EVENT_TYPE.HANDHELD_TRIGGER_RELEASED -> {
                            sendStatusEvent("TRIGGER_RELEASED", "Trigger released")
                        }
                        else -> {}
                    }
                }
                STATUS_EVENT_TYPE.BATTERY_EVENT -> {
                    val batteryData = statusData.BatteryData
                    if (batteryData != null) {
                        val level = batteryData.getLevel()
                        val charging = batteryData.getCharging()
                        val cause = batteryData.getCause()
                        
                        if (cause != null) {
                            when (cause.toString()) {
                                "BATTERY_CRITICAL" -> {
                                    sendStatusEvent("BATTERY_CRITICAL", "Battery critically low: $level%", mapOf("level" to level, "charging" to charging))
                                }
                                "BATTERY_LOW" -> {
                                    sendStatusEvent("BATTERY_LOW", "Battery low: $level%", mapOf("level" to level, "charging" to charging))
                                }
                                else -> {}
                            }
                        }
                    }
                }
                STATUS_EVENT_TYPE.DISCONNECTION_EVENT -> {
                    sendStatusEvent("READER_DISCONNECTED", "Reader disconnected")
                }
                STATUS_EVENT_TYPE.OPERATION_END_SUMMARY_EVENT -> {
                    // Don't auto-restart if we're in the middle of a write operation
                    if (isWriting) {
                        Log.d(TAG, "Operation end event received - Skipping auto-restart (write in progress)")
                    } else {
                        Log.d(TAG, "Operation end event received - Auto-restarting inventory")
                        // Auto-restart inventory to keep continuous scanning
                        try {
                            reader?.Actions?.Inventory?.perform()
                            Log.d(TAG, "Inventory auto-restarted successfully")
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to auto-restart inventory", e)
                            sendStatusEvent("OPERATION_END", "Operation ended")
                        }
                    }
                }
                else -> {
                    Log.d(TAG, "Status event: $statusType")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in eventStatusNotify", e)
        }
    }

    private fun sendStatusEvent(type: String, message: String, data: Map<String, Any>? = null) {
        val statusEvent = mutableMapOf<String, Any>(
            "type" to type,
            "message" to message,
            "timestamp" to System.currentTimeMillis()
        )
        
        data?.let {
            statusEvent["data"] = it
        }
        
        mainHandler.post {
            statusEventSink?.success(statusEvent)
        }
    }

    // Helper class to track tag information
    private data class TagInfo(
        val tagId: String,
        var count: Int,
        var rssi: Int
    )
}

// Helper to fix Zebra SDK crash on Android 13+
class Android13ContextWrapper(base: Context) : ContextWrapper(base) {
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Force the EXPORTED flag for the older SDK
            super.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            super.registerReceiver(receiver, filter)
        }
    }

    // We override this version too just in case the SDK uses it
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter?, broadcastPermission: String?, scheduler: Handler?): Intent? {
         return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            super.registerReceiver(receiver, filter, broadcastPermission, scheduler, Context.RECEIVER_EXPORTED)
        } else {
            super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
        }
    }
}