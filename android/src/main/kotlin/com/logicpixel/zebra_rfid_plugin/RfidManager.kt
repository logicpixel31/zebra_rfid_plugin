package com.logicpixel.zebra_rfid_plugin

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodChannel
import com.zebra.rfid.api3.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RfidManager(
    private val context: Context,
    private val tagReadEventChannel: EventChannel,
    private val statusEventChannel: EventChannel
) : RfidEventsListener {

    companion object {
        private const val TAG = "RfidManager"
        // How many tags to pull from SDK buffer per getReadTags call
        private const val READ_BATCH_SIZE = 200
    }

    // @Volatile: these are read/written from the platform main thread, the
    // executor thread and the SDK callback thread (no locks are used).
    @Volatile private var readers: Readers? = null
    @Volatile private var reader: RFIDReader? = null
    @Volatile private var readerDevice: ReaderDevice? = null
    @Volatile private var availableReadersList: ArrayList<ReaderDevice>? = null

    @Volatile private var tagReadEventSink: EventChannel.EventSink? = null
    @Volatile private var statusEventSink: EventChannel.EventSink? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    // ─── Thread-safe state flags ────────────────────────────────────────────
    // Using AtomicBoolean so reads/writes from any thread are always safe.
    private val isLocationing   = AtomicBoolean(false)
    private val isWriting       = AtomicBoolean(false)
    // Set BEFORE calling stop() so the OPERATION_END auto-restart is blocked
    // immediately, even if the restart event fires before stop() returns.
    private val isStopRequested = AtomicBoolean(false)

    @Volatile private var locationingTagId: String? = null

    // ─── Stop generations ───────────────────────────────────────────────────
    // Starts are queued on `executor`, stops run on `stopExecutor`, so a stop
    // can overtake a start that is still queued or sleeping. Every stop bumps
    // its generation on the calling thread; a start captures the generation
    // when it is REQUESTED and gives up (undoing Perform if needed) when it has
    // changed by the time it runs. Otherwise the radio would start after the
    // stop and run away.
    private val inventoryStopGen = AtomicInteger(0)
    private val locateStopGen    = AtomicInteger(0)
    // The other way round: bumped when a start is REQUESTED, so a stop that was
    // delayed behind a hanging one leaves a newer operation alone.
    private val radioStartGen    = AtomicInteger(0)
    // Makes "no newer start? then clear" atomic against a start setting them.
    private val locateStateLock  = Any()

    private val beeper = ProximityBeeper()
    private val locateStats = LocateStats()

    // True from a successful connect until the loss or disconnect is handled, so
    // DISCONNECTION_EVENT and RFIDReaderDisappeared report one loss only once.
    private val linkUp = AtomicBoolean(false)
    // Lets connect() notice that the sled went away while it was running.
    private val disappearedGen = AtomicInteger(0)

    // Called by the SDK while it iterates its handler list under a lock: only
    // post, never block or attach/deattach in here.
    private val attachHandler = object : Readers.RFIDReaderEventHandler {
        override fun RFIDReaderAppeared(device: ReaderDevice?) {
            RfidLog.d(TAG, "Reader appeared: ${device?.name}")
            sendStatusEvent("READER_APPEARED", device?.name ?: "")
        }

        override fun RFIDReaderDisappeared(device: ReaderDevice?) {
            RfidLog.d(TAG, "Reader disappeared: ${device?.name}")
            disappearedGen.incrementAndGet()
            val lost = reader
            val ours = lost != null &&
                (device?.name == readerDevice?.name || !lost.isConnected)
            if (ours) {
                reportReaderLost()
                // isConnected may stay true on the dead object, which would make
                // the next connect() believe it is already connected.
                try {
                    runOnExecutor { if (reader === lost) abandonReader() }
                } catch (e: Exception) {
                    RfidLog.w(TAG, "Could not release the lost reader: ${e.message}")
                }
            }
            sendStatusEvent("READER_DISAPPEARED", device?.name ?: "")
        }
    }

    // Settings to put back when Locate ends; non-null while the Locate profile
    // is applied. Only touched on the executor, except in cleanup().
    @Volatile private var locateSnapshot: LocateSnapshot? = null
    // Last mode set through setTriggerMode(); disconnect() undoes RFID.
    @Volatile private var triggerModeIsRfid = false

    // ConcurrentHashMap — safe for concurrent reads and writes from the
    // SDK callback thread and the executor threads without explicit locks.
    private val tagCache = ConcurrentHashMap<String, TagInfo>()

    // ─── Executors ──────────────────────────────────────────────────────────
    // A SINGLE-thread executor for general async work (replacing deprecated
    // AsyncTask). Single thread is deliberate: every method-channel call
    // (initialize, getAvailableReaders, connect, disconnect, startInventory,
    // writeTag, ...) runs strictly in the order it was requested. With a pool
    // of 2, a quick screen exit could run disconnect() on a second thread while
    // connect() was still blocked inside reader.connect() on the first, leaving
    // an orphaned, still-connected SDK session and breaking the next connect.
    // stopInventory/stopLocationing use the separate stopExecutor below, so
    // they can still run while a general task is in progress.
    // NOTE: these are `var` and rebuilt on demand. cleanup()/dispose() calls
    // shutdownNow(), which TERMINATES a pool permanently — a terminated
    // ThreadPoolExecutor can never accept another task. Because this manager
    // instance is reused (screen re-entry, Flutter hot restart), we MUST be
    // able to rebuild the pools; otherwise every call after the first dispose()
    // throws RejectedExecutionException.
    private var executor = Executors.newSingleThreadExecutor()
    // A *dedicated* single-thread executor for stop commands so that a stop
    // request is never queued behind other work and executes immediately.
    private var stopExecutor = Executors.newSingleThreadExecutor()

    // Rebuild either pool if a previous cleanup()/dispose() shut it down.
    @Synchronized
    private fun ensureExecutorsAlive() {
        if (executor.isShutdown) {
            executor = Executors.newSingleThreadExecutor()
            RfidLog.d(TAG, "Recreated general executor (was shut down)")
        }
        if (stopExecutor.isShutdown) {
            stopExecutor = Executors.newSingleThreadExecutor()
            RfidLog.d(TAG, "Recreated stop executor (was shut down)")
        }
    }

    // All async work goes through these so the pools are always live.
    private fun runOnExecutor(block: () -> Unit) {
        ensureExecutorsAlive()
        executor.execute(block)
    }

    private fun runOnStopExecutor(block: () -> Unit) {
        ensureExecutorsAlive()
        stopExecutor.execute(block)
    }

    // ────────────────────────────────────────────────────────────────────────

    init {
        setupEventChannels()
        // If the previous process was killed in RFID trigger mode, DataWedge's
        // scanner input is still off.
        enableDataWedgeScanner()
    }

    private fun setupEventChannels() {
        tagReadEventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                tagReadEventSink = events
                RfidLog.d(TAG, "Tag read event stream started")
            }
            override fun onCancel(arguments: Any?) {
                tagReadEventSink = null
                RfidLog.d(TAG, "Tag read event stream cancelled")
            }
        })

        statusEventChannel.setStreamHandler(object : EventChannel.StreamHandler {
            override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                statusEventSink = events
                RfidLog.d(TAG, "Status event stream started")
            }
            override fun onCancel(arguments: Any?) {
                statusEventSink = null
                RfidLog.d(TAG, "Status event stream cancelled")
            }
        })
    }

    fun initialize(transportType: String, result: MethodChannel.Result) {
        // initialize() is typically called from Flutter's main isolate — keep
        // it on the executor so it never blocks the platform thread.
        runOnExecutor {
            try {
                val transport = when (transportType) {
                    "SERVICE_USB"    -> ENUM_TRANSPORT.SERVICE_USB
                    "SERVICE_SERIAL" -> ENUM_TRANSPORT.SERVICE_SERIAL
                    else             -> ENUM_TRANSPORT.SERVICE_USB
                }

                if (readers == null) {
                    val safeContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        Android13ContextWrapper(context)
                    } else {
                        context
                    }
                    readers = Readers(safeContext, transport)
                    Readers.attach(attachHandler)
                }

                RfidLog.d(TAG, "RFID SDK initialized with transport: $transportType")
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error initializing SDK", e)
                mainHandler.post { result.error("INIT_ERROR", e.message, null) }
            }
        }
    }

    fun getAvailableReaders(result: MethodChannel.Result) {
        runOnExecutor {
            try {
                availableReadersList = readers?.GetAvailableRFIDReaderList()

                val readersList = mutableListOf<Map<String, Any>>()
                availableReadersList?.forEach { device ->
                    readersList.add(mapOf(
                        "name"        to (device.name    ?: ""),
                        "address"     to (device.address ?: ""),
                        "model"       to (device.name    ?: ""),
                        "isConnected" to false
                    ))
                }

                RfidLog.d(TAG, "Found ${readersList.size} readers")
                mainHandler.post { result.success(readersList) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error getting available readers", e)
                mainHandler.post { result.error("READER_LIST_ERROR", e.message, null) }
            }
        }
    }

    fun connect(readerName: String, result: MethodChannel.Result) {
        runOnExecutor {
            try {
                // Idempotent: already connected to this reader → nothing to do.
                val alreadyConnected = try {
                    linkUp.get() && reader?.isConnected == true &&
                        readerDevice?.name == readerName
                } catch (e: Exception) {
                    false
                }
                if (alreadyConnected) {
                    RfidLog.d(TAG, "Already connected to reader: $readerName — skipping reconnect")
                    mainHandler.post { result.success(true) }
                    return@runOnExecutor
                }

                // Left over from a disconnect that failed.
                if (try { reader?.isConnected == true } catch (_: Exception) { false }) abandonReader()

                val requestGen = disappearedGen.get()
                readerDevice = availableReadersList?.find { it.name == readerName }

                if (readerDevice == null) {
                    mainHandler.post {
                        result.error("READER_NOT_FOUND", "Reader $readerName not found", null)
                    }
                    return@runOnExecutor
                }

                reader = readerDevice?.rfidReader

                if (reader != null) {
                    reader?.connect()

                    if (reader?.isConnected == true) {
                        linkUp.set(true)
                        // A reader lost without disconnect() may hand back the
                        // same object, with this listener still attached.
                        removeEventsListenerSafely()
                        reader?.Events?.addEventsListener(this@RfidManager)
                        configureReaderEvents()
                        configureTriggerForContinuousScanning()
                        // Only does anything if the previous Locate session
                        // lost the reader before it could restore.
                        restorePendingLocateState(readerName)

                        if (!linkUp.get() || disappearedGen.get() != requestGen) {
                            RfidLog.w(TAG, "Reader lost while connecting")
                            abandonReader()
                            mainHandler.post {
                                result.error("CONNECTION_FAILED", "Reader lost while connecting", null)
                            }
                            return@runOnExecutor
                        }

                        RfidLog.d(TAG, "Connected to reader: $readerName")
                        sendStatusEvent("READER_CONNECTED", "Connected to $readerName")
                        mainHandler.post { result.success(true) }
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
                RfidLog.e(TAG, "Invalid usage exception", e)
                abandonReader()
                mainHandler.post { result.error("INVALID_USAGE", e.message, null) }
            } catch (e: OperationFailureException) {
                RfidLog.e(TAG, "Operation failure exception: ${e.results} ${e.statusDescription}", e)
                val code = when (e.results) {
                    RFIDResults.RFID_READER_REGION_NOT_CONFIGURED -> "REGION_NOT_CONFIGURED"
                    RFIDResults.RFID_BATCHMODE_IN_PROGRESS        -> "BATCH_MODE_IN_PROGRESS"
                    RFIDResults.RFID_CONNECTION_PASSWORD_ERROR    -> "CONNECTION_PASSWORD"
                    else                                          -> "OPERATION_FAILED"
                }
                abandonReader()
                mainHandler.post { result.error(code, e.vendorMessage ?: e.message, null) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error connecting to reader", e)
                abandonReader()
                mainHandler.post { result.error("CONNECTION_ERROR", e.message, null) }
            }
        }
    }

    // Drops a reader that is gone or failed to connect. After some connect
    // failures (batch mode, password) the SDK object says isConnected, so the
    // next connect() would return "already connected" without any listener.
    // Executor only.
    private fun abandonReader() {
        linkUp.set(false)
        removeEventsListenerSafely()
        try { reader?.disconnect() } catch (e: Exception) {
            RfidLog.d(TAG, "Disconnect of the abandoned reader ignored: ${e.message}")
        }
        reader = null
        readerDevice = null
    }

    // The sled is gone; safe on any thread, touches no hardware.
    private fun reportReaderLost() {
        if (!linkUp.compareAndSet(true, false)) return
        cancelRadioRequests()
        beeper.stop()
        onReaderUnreachable()
        isLocationing.set(false)
        locationingTagId = null
        sendStatusEvent("READER_DISCONNECTED", "Reader disconnected")
    }

    private fun configureReaderEvents() {
        try {
            reader?.Events?.setTagReadEvent(true)
            reader?.Events?.setReaderDisconnectEvent(true)
            reader?.Events?.setInventoryStartEvent(true)
            reader?.Events?.setInventoryStopEvent(true)
            reader?.Events?.setBatteryEvent(true)
            reader?.Events?.setHandheldEvent(true)
            RfidLog.d(TAG, "All reader events configured successfully")
        } catch (e: Exception) {
            RfidLog.e(TAG, "Error configuring reader events", e)
        }
    }

    private fun setInventoryEvents(enabled: Boolean) {
        try {
            reader?.Events?.setInventoryStartEvent(enabled)
            reader?.Events?.setInventoryStopEvent(enabled)
            RfidLog.d(TAG, "Inventory events set to: $enabled")
        } catch (e: Exception) {
            RfidLog.e(TAG, "Error setting inventory events to $enabled", e)
        }
    }

    private fun configureTriggerForContinuousScanning() {
        try {
            val config = reader?.Config ?: run {
                RfidLog.e(TAG, "Config is null, cannot configure trigger")
                return
            }

            val startTrigger = config.getStartTrigger() ?: return
            startTrigger.triggerType = START_TRIGGER_TYPE.START_TRIGGER_TYPE_IMMEDIATE
            startTrigger.Handheld?.setHandheldTriggerTimeout(0)
            config.setStartTrigger(startTrigger)

            val stopTrigger = config.getStopTrigger() ?: return
            // DURATION with 0ms = continuous (run until explicitly stopped)
            stopTrigger.triggerType = STOP_TRIGGER_TYPE.STOP_TRIGGER_TYPE_DURATION
            stopTrigger.durationMilliSeconds = 0
            config.setStopTrigger(stopTrigger)

            RfidLog.d(TAG, "Trigger configured: START=IMMEDIATE, STOP=DURATION(0/Continuous)")
        } catch (e: Exception) {
            RfidLog.e(TAG, "Error configuring trigger", e)
        }
    }

    // ─── Disconnect / isConnected ────────────────────────────────────────────
    // These call SDK methods that can block on BT/USB — run off the main thread.

    fun disconnect(result: MethodChannel.Result) {
        cancelRadioRequests()
        beeper.stop()
        runOnExecutor {
            try {
                linkUp.set(false)
                stopRadioBestEffort()
                restoreReaderForOthers()

                // Clear stale flags so an interrupted session cannot leak
                // into the next one.
                isLocationing.set(false)
                locationingTagId = null
                isWriting.set(false)

                removeEventsListenerSafely()
                reader?.disconnect()
                reader = null
                readerDevice = null
                tagCache.clear()
                RfidLog.d(TAG, "Disconnected from reader")
                sendStatusEvent("READER_DISCONNECTED", "Disconnected from reader")
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error disconnecting", e)
                mainHandler.post { result.error("DISCONNECT_ERROR", e.message, null) }
            }
        }
    }

    // Detach this manager from the reader's events so a later connect() that
    // receives the same RFIDReader object cannot deliver events twice.
    private fun removeEventsListenerSafely() {
        try {
            reader?.Events?.removeEventsListener(this)
        } catch (e: Exception) {
            RfidLog.d(TAG, "removeEventsListener failed (reader may be gone): ${e.message}")
        }
    }

    fun isConnected(result: MethodChannel.Result) {
        runOnExecutor {
            try {
                val connected = reader?.isConnected ?: false
                mainHandler.post { result.success(connected) }
            } catch (e: Exception) {
                mainHandler.post { result.error("CONNECTION_CHECK_ERROR", e.message, null) }
            }
        }
    }

    // ─── Inventory ──────────────────────────────────────────────────────────

    fun startInventory(result: MethodChannel.Result) {
        val requestGen = inventoryStopGen.get()
        radioStartGen.incrementAndGet()
        fun cancelled() = inventoryStopGen.get() != requestGen

        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    onReaderUnreachable()
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                // A locate still running would both block perform() and filter
                // this inventory down to its one tag.
                if (isLocationing.get()) {
                    try { reader?.Actions?.TagLocationing?.Stop() } catch (e: Exception) {
                        RfidLog.d(TAG, "Locationing already stopped: ${e.message}")
                    }
                }
                isLocationing.set(false)
                locationingTagId = null

                // Reset all state flags for a fresh scan session. The stop
                // generation is checked AFTER clearing isStopRequested: a stop
                // either bumped it before (seen here) or sets the flag later.
                isStopRequested.set(false)
                isWriting.set(false)
                tagCache.clear()
                // Locate must not match a read left over from an earlier search.
                if (locateSnapshot != null) discardBufferedTags()

                if (cancelled()) {
                    reportInventoryCancelled(result)
                    return@runOnExecutor
                }

                try {
                    reader?.Actions?.Inventory?.perform()
                    if (cancelled()) {
                        try { reader?.Actions?.Inventory?.stop() } catch (_: Exception) {}
                        reportInventoryCancelled(result)
                        return@runOnExecutor
                    }
                    RfidLog.d(TAG, "Inventory started")
                    sendStatusEvent("INVENTORY_STARTED", "Inventory operation started")
                    mainHandler.post { result.success(true) }
                } catch (e: OperationFailureException) {
                    // Reader may be in a busy/stopping state — stop and retry once
                    RfidLog.w(TAG, "Inventory start failed (attempt 1): ${e.vendorMessage}. Retrying...")
                    try {
                        reader?.Actions?.Inventory?.stop()
                        Thread.sleep(500)
                        if (cancelled()) {
                            reportInventoryCancelled(result)
                            return@runOnExecutor
                        }
                        reader?.Actions?.Inventory?.perform()
                        if (cancelled()) {
                            try { reader?.Actions?.Inventory?.stop() } catch (_: Exception) {}
                            reportInventoryCancelled(result)
                            return@runOnExecutor
                        }
                        RfidLog.d(TAG, "Inventory started (attempt 2 — recovered)")
                        sendStatusEvent("INVENTORY_STARTED", "Inventory operation started")
                        mainHandler.post { result.success(true) }
                    } catch (retryE: Exception) {
                        RfidLog.e(TAG, "Inventory start failed completely", retryE)
                        mainHandler.post {
                            result.error("OPERATION_FAILED", "Failed to start scan: ${e.vendorMessage}", null)
                        }
                    }
                } catch (e: Exception) {
                    RfidLog.e(TAG, "Error starting inventory", e)
                    mainHandler.post { result.error("INVENTORY_START_ERROR", e.message, null) }
                }
            } catch (e: Exception) {
                mainHandler.post { result.error("ASYNC_ERROR", e.message, null) }
            }
        }
    }

    private fun reportInventoryCancelled(result: MethodChannel.Result) {
        isStopRequested.set(true)
        RfidLog.d(TAG, "Inventory start cancelled by a stop request")
        mainHandler.post { result.error("CANCELLED", "Stopped before the scan started", null) }
    }

    // Drops whatever the SDK buffered but has not delivered yet.
    private fun discardBufferedTags() {
        try {
            var rounds = 0
            while (rounds++ < 50) {
                if (reader?.Actions?.getReadTags(READ_BATCH_SIZE).isNullOrEmpty()) break
            }
        } catch (e: Exception) {
            RfidLog.d(TAG, "Nothing to discard: ${e.message}")
        }
    }

    // ─── Stopping everything (disconnect / cleanup) ─────────────────────────

    // Cancels queued starts. Safe on any thread, touches no hardware.
    private fun cancelRadioRequests() {
        inventoryStopGen.incrementAndGet()
        locateStopGen.incrementAndGet()
        isStopRequested.set(true)
    }

    private fun stopRadioBestEffort() {
        if (reader == null) return
        if (isLocationing.get()) {
            try { reader?.Actions?.TagLocationing?.Stop() } catch (e: Exception) {
                RfidLog.d(TAG, "Locationing stop ignored: ${e.message}")
            }
        }
        try { reader?.Actions?.Inventory?.stop() } catch (e: Exception) {
            RfidLog.d(TAG, "Inventory stop ignored: ${e.message}")
        }
    }

    fun stopInventory(result: MethodChannel.Result) {
        // ⚡ Set the flag IMMEDIATELY, before any async work, so the
        // OPERATION_END auto-restart logic is blocked even if the end event
        // fires before our stop command reaches the hardware.
        // The generation goes first: see startInventory().
        inventoryStopGen.incrementAndGet()
        isStopRequested.set(true)

        // Use the dedicated stopExecutor so this is never queued behind other
        // general work and executes as fast as possible.
        runOnStopExecutor {
            try {
                reader?.Actions?.Inventory?.stop()
                RfidLog.d(TAG, "Inventory stopped")
                sendStatusEvent("INVENTORY_STOPPED", "Inventory operation stopped")
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error stopping inventory", e)
                mainHandler.post { result.error("INVENTORY_STOP_ERROR", e.message, null) }
            }
        }
    }

    // ─── Write ──────────────────────────────────────────────────────────────

    fun writeTag(
        tagId: String,
        data: String,
        memoryBank: String,
        offset: Int,
        result: MethodChannel.Result
    ) {
        runOnExecutor {
            try {
                isWriting.set(true)
                RfidLog.d(TAG, "=== WRITE TAG START === tagId=$tagId | data=$data | bank=$memoryBank | offset=$offset")

                setInventoryEvents(false)

                // Stop scanning aggressively — send two stops with pauses
                try {
                    reader?.Actions?.Inventory?.stop()
                    RfidLog.d(TAG, "Sent Stop Command 1...")
                    Thread.sleep(800)
                    reader?.Actions?.Inventory?.stop()
                    RfidLog.d(TAG, "Sent Stop Command 2...")
                    Thread.sleep(500)
                } catch (e: Exception) {
                    RfidLog.d(TAG, "Stop errors ignored (expected if already stopped)")
                }

                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                    // finally block below still runs and re-enables events
                }

                var finalOffset = offset
                var finalData   = data.uppercase()

                val bank = when (memoryBank) {
                    "EPC"      -> MEMORY_BANK.MEMORY_BANK_EPC
                    "TID"      -> MEMORY_BANK.MEMORY_BANK_TID
                    "USER"     -> MEMORY_BANK.MEMORY_BANK_USER
                    "RESERVED" -> MEMORY_BANK.MEMORY_BANK_RESERVED
                    else       -> MEMORY_BANK.MEMORY_BANK_EPC
                }

                if (bank == MEMORY_BANK.MEMORY_BANK_EPC && finalOffset == 0) {
                    when {
                        finalData.length == 24 -> {
                            RfidLog.d(TAG, "Auto-Detect: 24-char EPC → offset 2")
                            finalOffset = 2
                        }
                        finalData.length >= 32 -> {
                            RfidLog.d(TAG, "Auto-Detect: Full memory dump → skip CRC, offset 1")
                            finalData = finalData.substring(4)
                            finalOffset = 1
                        }
                        else -> {
                            RfidLog.w(TAG, "Auto-Detect: Unknown length → defaulting to offset 2")
                            finalOffset = 2
                        }
                    }
                }

                RfidLog.d(TAG, "Write → bank=$bank | offset=$finalOffset | data=$finalData | words=${finalData.length / 4} | connected=${reader?.isConnected}")

                val tagAccess  = reader?.Actions?.TagAccess ?: throw Exception("TagAccess null")
                val writeParams = tagAccess.WriteAccessParams()
                writeParams.setAccessPassword(0)
                writeParams.setMemoryBank(bank)
                writeParams.setOffset(finalOffset)
                writeParams.setWriteData(finalData)
                writeParams.setWriteDataLength(finalData.length / 4)
                writeParams.setWriteRetries(3)

                // ─── Write with bounded retries ─────────────────────────────
                // The single biggest cause of "sometimes it writes, sometimes
                // it doesn't" is the write being attempted exactly once: if the
                // radio hasn't fully gone idle after stop(), or the tag briefly
                // de-couples, writeWait throws and we give up. Here we retry a
                // few times, re-issuing a stop + short settle between attempts.
                //
                // This is intentionally non-invasive: the happy path still
                // succeeds on attempt 1 and returns immediately, and the
                // success/failure contract sent back to Flutter is unchanged.
                val maxAttempts = 3
                var written = false
                var lastError: String? = null
                var lastWasBusy = false

                for (attempt in 1..maxAttempts) {
                    try {
                        RfidLog.d(TAG, "Write attempt $attempt/$maxAttempts → tag=$tagId")
                        tagAccess.writeWait(tagId, writeParams, null, null, true, false)
                        RfidLog.d(TAG, "✅ WRITE SUCCESSFUL (attempt $attempt)")
                        sendStatusEvent("WRITE_SUCCESS", "Success")
                        mainHandler.post { result.success(true) }
                        written = true
                        break
                    } catch (e: NullPointerException) {
                        lastWasBusy = true
                        lastError = "Reader busy/scanning"
                        RfidLog.e(TAG, "❌ Attempt $attempt: SDK NPE — reader busy/scanning")
                    } catch (e: Exception) {
                        lastWasBusy = false
                        lastError = if (e is OperationFailureException) e.vendorMessage else e.message
                        RfidLog.e(TAG, "❌ Attempt $attempt failed: $lastError")
                    }

                    // Before retrying, make sure the radio is actually idle.
                    if (attempt < maxAttempts) {
                        try { reader?.Actions?.Inventory?.stop() } catch (_: Exception) {}
                        Thread.sleep(400)
                    }
                }

                if (!written) {
                    RfidLog.e(TAG, "❌ WRITE FAILED after $maxAttempts attempts: $lastError")
                    if (lastWasBusy) {
                        sendStatusEvent("WRITE_FAILED", "Failed: Reader busy. Release trigger and try again.")
                        mainHandler.post { result.error("WRITE_BUSY", "Reader Busy/Scanning", null) }
                    } else {
                        sendStatusEvent("WRITE_FAILED", "Failed: $lastError")
                        mainHandler.post { result.error("WRITE_ERROR", lastError, null) }
                    }
                }

            } catch (e: Exception) {
                mainHandler.post { result.error("UNKNOWN_ERROR", e.message, null) }
            } finally {
                try {
                    Thread.sleep(800)
                } catch (e: InterruptedException) {
                    // executor shutdownNow() during cleanup — don't let it
                    // escape the task; keep the flag and finish the finally.
                    Thread.currentThread().interrupt()
                }
                setInventoryEvents(true)
                isWriting.set(false)
                RfidLog.d(TAG, "=== WRITE TAG END ===")
            }
        }
    }

    // ─── Locationing ────────────────────────────────────────────────────────

    fun startLocationing(tagId: String, result: MethodChannel.Result) {
        val requestGen = locateStopGen.get()
        radioStartGen.incrementAndGet()
        fun cancelled() = locateStopGen.get() != requestGen

        runOnExecutor {
            // Clears the state on every path that does not end up locating.
            var started = false
            try {
                if (reader?.isConnected != true) {
                    onReaderUnreachable()
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                val capabilities = reader?.ReaderCapabilities
                if (capabilities?.isTagLocationingSupported != true) {
                    mainHandler.post {
                        result.error("NOT_SUPPORTED", "Tag locationing is not supported on this reader", null)
                    }
                    return@runOnExecutor
                }

                // BEFORE stop(): the resulting OPERATION_END must not restart
                // the inventory. isStopRequested stays set so that the end of
                // the locate itself does not start one either; only
                // startInventory() clears it.
                isStopRequested.set(true)
                val wasLocating = synchronized(locateStateLock) {
                    locationingTagId = tagId
                    isLocationing.getAndSet(true)
                }

                // Its own stop may have been skipped in favour of this start.
                if (wasLocating) {
                    try { reader?.Actions?.TagLocationing?.Stop() } catch (e: Exception) {
                        RfidLog.d(TAG, "Previous locate already stopped: ${e.message}")
                    }
                }

                try {
                    reader?.Actions?.Inventory?.stop()
                    Thread.sleep(300)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (e: Exception) {
                    RfidLog.d(TAG, "Inventory already stopped: ${e.message}")
                }

                if (cancelled()) {
                    reportLocateCancelled(result)
                    return@runOnExecutor
                }

                tagCache.clear()
                discardBufferedTags()
                locateStats.begin(SystemClock.elapsedRealtime())
                reader?.Actions?.TagLocationing?.Perform(tagId, null, null)

                if (cancelled()) {
                    // The stop ran while Perform was in progress and may have
                    // had nothing to stop yet.
                    try { reader?.Actions?.TagLocationing?.Stop() } catch (_: Exception) {}
                    reportLocateCancelled(result)
                    return@runOnExecutor
                }

                // A stop requested from here on finds the locate running and
                // stops it itself.
                started = true
                RfidLog.d(TAG, "✅ Tag locationing started for: $tagId")
                sendStatusEvent("LOCATIONING_STARTED", "Locationing started for tag $tagId")
                mainHandler.post { result.success(true) }

            } catch (e: InvalidUsageException) {
                mainHandler.post { result.error("INVALID_USAGE", e.message, null) }
            } catch (e: OperationFailureException) {
                mainHandler.post { result.error("OPERATION_FAILED", e.vendorMessage ?: e.message, null) }
            } catch (e: Exception) {
                mainHandler.post { result.error("LOCATIONING_START_ERROR", e.message, null) }
            } finally {
                if (!started) {
                    locateStats.end()
                    isLocationing.set(false)
                    locationingTagId = null
                }
            }
        }
    }

    private fun reportLocateCancelled(result: MethodChannel.Result) {
        RfidLog.d(TAG, "Locationing start cancelled by a stop request")
        mainHandler.post { result.error("CANCELLED", "Stopped before locating started", null) }
    }

    fun stopLocationing(result: MethodChannel.Result) {
        val startGen = radioStartGen.get()
        fun superseded() = radioStartGen.get() != startGen
        locateStopGen.incrementAndGet()
        beeper.stop()
        runOnStopExecutor {
            // Delayed until after a newer start: stopping now would kill that
            // operation. The start stops the old locate itself.
            if (superseded()) {
                RfidLog.d(TAG, "Locationing stop superseded by a newer start")
                mainHandler.post { result.success(true) }
                return@runOnStopExecutor
            }
            var failure: Exception? = null
            try {
                reader?.Actions?.TagLocationing?.Stop()
            } catch (e: Exception) {
                failure = e
            }
            // Even when Stop() failed: a stale tag id would filter the next
            // inventory down to that one tag. Before the result is posted, so
            // the caller's next start cannot have its state wiped.
            var totals: String? = null
            synchronized(locateStateLock) {
                if (!superseded()) {
                    isLocationing.set(false)
                    locationingTagId = null
                    totals = locateStats.end()
                }
            }
            totals?.let { RfidLog.d(TAG, it) }
            if (failure == null) {
                RfidLog.d(TAG, "✅ Tag locationing stopped")
                sendStatusEvent("LOCATIONING_STOPPED", "Locationing operation stopped")
                mainHandler.post { result.success(true) }
            } else {
                RfidLog.e(TAG, "❌ Error stopping locationing", failure)
                mainHandler.post { result.error("LOCATIONING_STOP_ERROR", failure.message, null) }
            }
        }
    }

    // ─── Locate profile / trigger mode / beeper ─────────────────────────────

    // Values in force before Locate. null = never read or already restored.
    private class LocateSnapshot(val readerName: String?) {
        var session: SESSION? = null
        var inventoryState: INVENTORY_STATE? = null
        var slFlag: SL_FLAG? = null
        var powerIndex: Int? = null
        var beeperVolume: BEEPER_VOLUME? = null
        var batchMode: BATCH_MODE? = null
        var uniqueTagReport: Boolean? = null

        fun isEmpty() = session == null && powerIndex == null && beeperVolume == null &&
            batchMode == null && uniqueTagReport == null
    }

    // One failing (unsupported) setting must not skip the others.
    private fun attempt(what: String, failed: MutableList<String>, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            val reason = (e as? OperationFailureException)?.vendorMessage ?: e.message
            RfidLog.w(TAG, "Locate profile: $what failed: $reason")
            failed.add(what)
        }
    }

    /** Returns the names of the settings that could not be applied. */
    fun applyLocateProfile(result: MethodChannel.Result) {
        runOnExecutor {
            try {
                val config = reader?.takeIf { it.isConnected }?.Config
                if (config == null) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }
                val failed = mutableListOf<String>()
                // Applying twice must not save the Locate values as "original".
                val snap = locateSnapshot ?: LocateSnapshot(readerDevice?.name)
                locateSnapshot = snap

                // Each setting is only changed once its old value is saved.
                attempt("singulation", failed) {
                    val s = config.Antennas.getSingulationControl(1)
                    if (snap.session == null) {
                        snap.inventoryState = s.Action.inventoryState
                        snap.slFlag = s.Action.slFlag
                        snap.session = s.session
                    }
                    s.session = SESSION.SESSION_S0
                    s.Action.inventoryState = INVENTORY_STATE.INVENTORY_STATE_A
                    s.Action.slFlag = SL_FLAG.SL_ALL
                    config.Antennas.setSingulationControl(1, s)
                }
                attempt("power", failed) {
                    val levels = reader?.ReaderCapabilities?.transmitPowerLevelValues
                    if (levels == null || levels.isEmpty()) throw IllegalStateException("no power levels")
                    val rf = config.Antennas.getAntennaRfConfig(1)
                    if (snap.powerIndex == null) snap.powerIndex = rf.transmitPowerIndex
                    var maxIndex = 0
                    for (i in levels.indices) if (levels[i] > levels[maxIndex]) maxIndex = i
                    rf.transmitPowerIndex = maxIndex
                    config.Antennas.setAntennaRfConfig(1, rf)
                }
                attempt("beeper", failed) {
                    if (snap.beeperVolume == null) snap.beeperVolume = config.beeperVolume
                    config.setBeeperVolume(BEEPER_VOLUME.QUIET_BEEP)
                }
                attempt("batchMode", failed) {
                    if (snap.batchMode == null) snap.batchMode = config.batchModeConfig
                    config.setBatchMode(BATCH_MODE.DISABLE)
                }
                attempt("uniqueTagReport", failed) {
                    if (snap.uniqueTagReport == null) {
                        snap.uniqueTagReport =
                            config.uniqueTagReport?.value == UNIQUE_TAG_REPORT_SETTING.ENABLE.value
                    }
                    config.setUniqueTagReport(false)
                }
                RfidLog.d(TAG, "Locate profile applied, failed=$failed")
                mainHandler.post { result.success(failed) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error applying locate profile", e)
                mainHandler.post { result.error("LOCATE_PROFILE_ERROR", e.message, null) }
            }
        }
    }

    /** Returns the names of the settings that could not be restored. */
    fun restoreLocateProfile(result: MethodChannel.Result) {
        runOnExecutor {
            val failed = restoreLocateProfileNow()
            mainHandler.post { result.success(failed) }
        }
    }

    // A value is dropped from the snapshot only once it is really restored, so
    // a lost reader leaves it pending for the next connect().
    private fun restoreLocateProfileNow(): List<String> {
        val failed = mutableListOf<String>()
        val snap = locateSnapshot ?: return failed
        val config = try {
            reader?.takeIf { it.isConnected }?.Config
        } catch (e: Exception) {
            null
        } ?: return listOf("notConnected")

        snap.session?.let { saved ->
            attempt("singulation", failed) {
                val s = config.Antennas.getSingulationControl(1)
                s.session = saved
                snap.inventoryState?.let { s.Action.inventoryState = it }
                snap.slFlag?.let { s.Action.slFlag = it }
                config.Antennas.setSingulationControl(1, s)
                snap.session = null
            }
        }
        snap.powerIndex?.let { saved ->
            attempt("power", failed) {
                val rf = config.Antennas.getAntennaRfConfig(1)
                rf.transmitPowerIndex = saved
                config.Antennas.setAntennaRfConfig(1, rf)
                snap.powerIndex = null
            }
        }
        snap.beeperVolume?.let { saved ->
            attempt("beeper", failed) { config.setBeeperVolume(saved); snap.beeperVolume = null }
        }
        snap.batchMode?.let { saved ->
            attempt("batchMode", failed) { config.setBatchMode(saved); snap.batchMode = null }
        }
        snap.uniqueTagReport?.let { saved ->
            attempt("uniqueTagReport", failed) { config.setUniqueTagReport(saved); snap.uniqueTagReport = null }
        }
        if (snap.isEmpty()) locateSnapshot = null
        RfidLog.d(TAG, "Locate profile restored, failed=$failed")
        return failed
    }

    // Same broadcast the SDK sends for BARCODE_MODE. The SDK only sends it if
    // the sled accepted the mode, so with the sled gone nothing else would turn
    // the barcode scanner back on. Never throws.
    private fun enableDataWedgeScanner() {
        try {
            context.sendBroadcast(Intent().apply {
                action = "com.symbol.datawedge.api.ACTION"
                putExtra("com.symbol.datawedge.api.SCANNER_INPUT_PLUGIN", "ENABLE_PLUGIN")
            })
            RfidLog.d(TAG, "DataWedge scanner input enabled")
        } catch (e: Exception) {
            RfidLog.w(TAG, "Could not enable DataWedge scanner input: ${e.message}")
        }
    }

    // The sled is gone. triggerModeIsRfid stays set, so that the sled's own mode
    // is still restored on the next connect.
    private fun onReaderUnreachable() {
        if (triggerModeIsRfid) enableDataWedgeScanner()
    }

    private fun applyTriggerMode(rfid: Boolean): Boolean {
        val config = reader?.Config ?: return false
        // true = also enable/disable DataWedge's scanner input to match. Without
        // it BARCODE would not undo an earlier RFID. Blocks for up to 1 s.
        val ok = config.setTriggerMode(
            if (rfid) ENUM_TRIGGER_MODE.RFID_MODE else ENUM_TRIGGER_MODE.BARCODE_MODE, true)
        if (ok) triggerModeIsRfid = rfid
        return ok
    }

    fun setTriggerMode(mode: String, result: MethodChannel.Result) {
        if (mode != "RFID" && mode != "BARCODE") {
            result.error("INVALID_ARGUMENT", "Trigger mode must be RFID or BARCODE", null)
            return
        }
        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    onReaderUnreachable()
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }
                val ok = applyTriggerMode(mode == "RFID")
                if (!ok && mode == "BARCODE") enableDataWedgeScanner()
                RfidLog.d(TAG, "Trigger mode $mode: $ok")
                mainHandler.post { result.success(ok) }
            } catch (e: OperationFailureException) {
                if (mode == "BARCODE") enableDataWedgeScanner()
                mainHandler.post { result.error("TRIGGER_MODE_ERROR", e.vendorMessage ?: e.message, null) }
            } catch (e: Exception) {
                if (mode == "BARCODE") enableDataWedgeScanner()
                mainHandler.post { result.error("TRIGGER_MODE_ERROR", e.message, null) }
            }
        }
    }

    // Leaves the connected reader as Inventory, Relabel and Stock expect it.
    private fun restoreReaderForOthers() {
        restoreLocateProfileNow()
        if (triggerModeIsRfid) {
            val ok = try {
                applyTriggerMode(rfid = false)
            } catch (e: Exception) {
                RfidLog.w(TAG, "Trigger mode not restored: ${e.message}")
                false
            }
            if (!ok) enableDataWedgeScanner()
        }
    }

    private fun restorePendingLocateState(readerName: String) {
        val snap = locateSnapshot
        if (snap != null && snap.readerName != readerName) {
            locateSnapshot = null // a different sled: not its values
        }
        restoreReaderForOthers()
    }

    fun startBeeper(volume: Int, result: MethodChannel.Result) {
        beeper.start(volume)
        result.success(true)
    }

    fun updateBeeper(level: Int, result: MethodChannel.Result) {
        beeper.update(level)
        result.success(true)
    }

    fun stopBeeper(result: MethodChannel.Result) {
        beeper.stop()
        result.success(true)
    }

    fun onAppBackground() = beeper.stop()

    // ─── Configuration ──────────────────────────────────────────────────────

    fun configureReader(config: Map<String, Any>, result: MethodChannel.Result) {
        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                config["antennaPower"]?.let { power ->
                    val powerLevel    = (power as? Number)?.toInt() ?: 270
                    val antennas      = reader?.Config?.Antennas
                    val antennaConfig = antennas?.getAntennaRfConfig(1)
                    antennaConfig?.transmitPowerIndex = powerLevel
                    antennaConfig?.setrfModeTableIndex(0)
                    antennas?.setAntennaRfConfig(1, antennaConfig)
                }

                config["beeperEnabled"]?.let { enabled ->
                    try {
                        val readerConfig = reader?.Config
                        if (enabled as Boolean) {
                            readerConfig?.setBeeperVolume(BEEPER_VOLUME.HIGH_BEEP)
                        } else {
                            readerConfig?.setBeeperVolume(BEEPER_VOLUME.QUIET_BEEP)
                        }
                    } catch (e: Exception) {
                        RfidLog.d(TAG, "Beeper config not available: ${e.message}")
                    }
                }

                config["session"]?.let { session ->
                    val antennas    = reader?.Config?.Antennas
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

                config["tagPopulation"]?.let { population ->
                    val antennas    = reader?.Config?.Antennas
                    val singulation = antennas?.getSingulationControl(1)
                    singulation?.tagPopulation = (population as Number).toInt().toShort()
                    antennas?.setSingulationControl(1, singulation)
                }

                RfidLog.d(TAG, "Reader configured successfully")
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error configuring reader", e)
                mainHandler.post { result.error("CONFIG_ERROR", e.message, null) }
            }
        }
    }

    fun getReaderConfig(result: MethodChannel.Result) {
        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                val antennas      = reader?.Config?.Antennas
                val antennaConfig = antennas?.getAntennaRfConfig(1)
                val beeperVolume  = reader?.Config?.getBeeperVolume()
                val singulation   = antennas?.getSingulationControl(1)

                val config = mapOf(
                    "antennaPower"  to (antennaConfig?.transmitPowerIndex ?: 270),
                    "beeperEnabled" to (beeperVolume != BEEPER_VOLUME.QUIET_BEEP),
                    "session"       to (singulation?.session?.toString() ?: "S1"),
                    "tagPopulation" to (singulation?.tagPopulation?.toInt() ?: 0)
                )

                mainHandler.post { result.success(config) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error getting reader config", e)
                mainHandler.post { result.error("GET_CONFIG_ERROR", e.message, null) }
            }
        }
    }

    fun setAntennaPower(powerLevel: Int, result: MethodChannel.Result) {
        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                val antennas      = reader?.Config?.Antennas
                val antennaConfig = antennas?.getAntennaRfConfig(1)
                antennaConfig?.transmitPowerIndex = powerLevel
                antennaConfig?.setrfModeTableIndex(0)
                antennas?.setAntennaRfConfig(1, antennaConfig)

                RfidLog.d(TAG, "Antenna power set to: $powerLevel")
                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error setting antenna power", e)
                mainHandler.post { result.error("POWER_SET_ERROR", e.message, null) }
            }
        }
    }

    fun setBeeper(enabled: Boolean, result: MethodChannel.Result) {
        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                try {
                    val readerConfig = reader?.Config
                    if (enabled) {
                        readerConfig?.setBeeperVolume(BEEPER_VOLUME.HIGH_BEEP)
                    } else {
                        readerConfig?.setBeeperVolume(BEEPER_VOLUME.QUIET_BEEP)
                    }
                    RfidLog.d(TAG, "Beeper set to: $enabled")
                } catch (e: Exception) {
                    RfidLog.d(TAG, "Beeper config not available: ${e.message}")
                }

                mainHandler.post { result.success(true) }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error setting beeper", e)
                mainHandler.post { result.error("BEEPER_SET_ERROR", e.message, null) }
            }
        }
    }

    fun getBatteryLevel(result: MethodChannel.Result) {
        runOnExecutor {
            try {
                if (reader?.isConnected != true) {
                    mainHandler.post { result.error("NOT_CONNECTED", "Reader is not connected", null) }
                    return@runOnExecutor
                }

                try {
                    val level = reader?.Config?.getBatteryStats()?.getPercentage() ?: 0
                    mainHandler.post { result.success(level) }
                } catch (e: Exception) {
                    RfidLog.d(TAG, "Battery info not available: ${e.message}")
                    mainHandler.post { result.success(0) }
                }
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error getting battery level", e)
                mainHandler.post { result.error("BATTERY_ERROR", e.message, null) }
            }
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
            cancelRadioRequests()
            beeper.release()
            executor.shutdownNow()
            stopExecutor.shutdownNow()

            stopRadioBestEffort()
            restoreReaderForOthers()

            linkUp.set(false)
            try { Readers.deattach(attachHandler) } catch (e: Exception) {
                RfidLog.d(TAG, "Reader handler not removed: ${e.message}")
            }
            removeEventsListenerSafely()
            try {
                reader?.disconnect()
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error disconnecting reader during cleanup", e)
            }
            try {
                readers?.Dispose()
            } catch (e: Exception) {
                RfidLog.e(TAG, "Error disposing readers during cleanup", e)
            }

            readers     = null
            reader      = null
            readerDevice = null
            isLocationing.set(false)
            isWriting.set(false)
            isStopRequested.set(false)
            locationingTagId = null
            tagCache.clear()
            // locateSnapshot is kept on purpose: it is only non-null here if the
            // restore above failed, and the next connect() retries it.
        } catch (e: Exception) {
            RfidLog.e(TAG, "Error during cleanup", e)
        }
    }

    // ─── RfidEventsListener ─────────────────────────────────────────────────

    override fun eventReadNotify(rfidReadEvents: RfidReadEvents?) {
        try {
            // ─── Drain the entire SDK buffer ────────────────────────────────
            // getReadTags(N) returns up to N tags and removes them from the
            // internal hardware buffer. We loop until the buffer is empty so
            // no tags are silently discarded at high tag counts (3 000+).
            val collectedEvents = mutableListOf<Map<String, Any>>()
            // Read once per call, together: other threads change them.
            val locating: Boolean
            val trackedTagId: String?
            synchronized(locateStateLock) {
                locating = isLocationing.get()
                trackedTagId = locationingTagId
            }
            if (locating) locateStats.onEvent()?.let { RfidLog.d(TAG, it) }

            var batch: Array<TagData>?
            do {
                batch = reader?.Actions?.getReadTags(READ_BATCH_SIZE)
                if (batch.isNullOrEmpty()) break

                for (tagData in batch) {
                    val ownId = tagData.tagID
                    val hasLocation = tagData.isContainsLocationInfo
                    val kind = classifyRead(ownId, hasLocation, locating, trackedTagId)
                    val distance: Short? = if (locating && hasLocation) {
                        tagData.LocationInfo?.relativeDistance ?: 0
                    } else {
                        null
                    }
                    if (locating) {
                        locateStats.onResult(kind, !ownId.isNullOrEmpty(), distance?.toInt())
                            ?.let { RfidLog.d(TAG, it) }
                    }

                    val tagId = when (kind) {
                        ReadKind.TAG -> ownId
                        ReadKind.LOCATION -> trackedTagId
                        ReadKind.SKIP_NO_ID, ReadKind.SKIP_OTHER_TAG -> null
                    } ?: continue
                    // A location result has no RSSI and no PC. 0 means missing.
                    val isRead = kind == ReadKind.TAG

                    val tagInfo = tagCache.getOrPut(tagId) {
                        TagInfo(tagId, 0, if (isRead) tagData.peakRSSI?.toInt() ?: 0 else 0)
                    }
                    tagInfo.count++
                    if (isRead) tagInfo.rssi = tagData.peakRSSI?.toInt() ?: tagInfo.rssi

                    val tagEvent = mutableMapOf<String, Any>(
                        "tagId"      to tagId,
                        "rssi"       to if (isRead) tagInfo.rssi else 0,
                        "count"      to tagInfo.count,
                        "memoryBank" to "EPC",
                        "timestamp"  to System.currentTimeMillis()
                    )

                    if (isRead) tagData.pc?.let { tagEvent["pc"] = it.toInt() }
                    distance?.let { tagEvent["locationInfo"] = it }

                    collectedEvents.add(tagEvent)
                }
            } while (!batch.isNullOrEmpty())

            if (locating) {
                locateStats.summary(SystemClock.elapsedRealtime())?.let { RfidLog.d(TAG, it) }
            }

            if (collectedEvents.isEmpty()) return

            // ─── ONE single post for the entire drained batch ───────────────
            // This is the critical fix: instead of posting N runnables to the
            // main thread (one per tag), we post a single runnable that sends
            // all events at once. This keeps the main thread message queue
            // clear and the UI responsive even at 3 000+ tags.
            mainHandler.post {
                try {
                    val sink = tagReadEventSink ?: return@post
                    collectedEvents.forEach { sink.success(it) }
                } catch (e: Exception) {
                    RfidLog.e(TAG, "Error sending batched tag events", e)
                }
            }

        } catch (e: Exception) {
            RfidLog.e(TAG, "Error in eventReadNotify", e)
        }
    }

    override fun eventStatusNotify(rfidStatusEvents: RfidStatusEvents?) {
        try {
            val statusData = rfidStatusEvents?.StatusEventData ?: return
            val statusType = statusData.statusEventType

            when (statusType) {
                STATUS_EVENT_TYPE.HANDHELD_TRIGGER_EVENT -> {
                    val triggerEvent = statusData.HandheldTriggerEventData?.handheldEvent
                    when (triggerEvent) {
                        HANDHELD_TRIGGER_EVENT_TYPE.HANDHELD_TRIGGER_PRESSED  ->
                            sendStatusEvent("TRIGGER_PRESSED",  "Trigger pressed")
                        HANDHELD_TRIGGER_EVENT_TYPE.HANDHELD_TRIGGER_RELEASED ->
                            sendStatusEvent("TRIGGER_RELEASED", "Trigger released")
                        else -> {}
                    }
                }

                STATUS_EVENT_TYPE.BATTERY_EVENT -> {
                    val batteryData = statusData.BatteryData ?: return
                    val level    = batteryData.getLevel()
                    val charging = batteryData.getCharging()
                    when (batteryData.getCause()?.toString()) {
                        "BATTERY_CRITICAL" -> sendStatusEvent(
                            "BATTERY_CRITICAL", "Battery critically low: $level%",
                            mapOf("level" to level, "charging" to charging)
                        )
                        "BATTERY_LOW" -> sendStatusEvent(
                            "BATTERY_LOW", "Battery low: $level%",
                            mapOf("level" to level, "charging" to charging)
                        )
                        else -> {}
                    }
                }

                STATUS_EVENT_TYPE.DISCONNECTION_EVENT -> reportReaderLost()

                STATUS_EVENT_TYPE.OPERATION_END_SUMMARY_EVENT -> {
                    when {
                        // ⚡ isStopRequested is checked FIRST — the flag is set
                        // synchronously before stopInventory() hits the hardware,
                        // so even if this event fires between the flag set and the
                        // actual stop() call we still won't auto-restart.
                        isStopRequested.get() -> {
                            RfidLog.d(TAG, "Operation end — stop requested, no auto-restart")
                        }
                        isWriting.get() -> {
                            RfidLog.d(TAG, "Operation end — write in progress, no auto-restart")
                        }
                        isLocationing.get() -> {
                            RfidLog.d(TAG, "Operation end — locationing in progress, no auto-restart")
                        }
                        else -> {
                            RfidLog.d(TAG, "Operation end — auto-restarting inventory")
                            try {
                                reader?.Actions?.Inventory?.perform()
                                // A stop or locate requested while perform()
                                // was running had nothing to stop yet.
                                if (isStopRequested.get()) reader?.Actions?.Inventory?.stop()
                            } catch (e: Exception) {
                                RfidLog.e(TAG, "Failed to auto-restart inventory", e)
                                sendStatusEvent("OPERATION_END", "Operation ended")
                            }
                        }
                    }
                }

                else -> RfidLog.d(TAG, "Status event: $statusType")
            }
        } catch (e: Exception) {
            RfidLog.e(TAG, "Error in eventStatusNotify", e)
        }
    }

    // ────────────────────────────────────────────────────────────────────────

    private fun sendStatusEvent(
        type: String,
        message: String,
        data: Map<String, Any>? = null
    ) {
        val statusEvent = mutableMapOf<String, Any>(
            "type"      to type,
            "message"   to message,
            "timestamp" to System.currentTimeMillis()
        )
        data?.let { statusEvent["data"] = it }
        mainHandler.post { statusEventSink?.success(statusEvent) }
    }

    private data class TagInfo(
        val tagId: String,
        var count: Int,
        var rssi: Int
    )
}

// ─── Android 13+ ContextWrapper ─────────────────────────────────────────────
// Fixes a Zebra SDK crash caused by the stricter BroadcastReceiver export
// requirements introduced in Android 13 (API 33).

class Android13ContextWrapper(base: Context) : ContextWrapper(base) {

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?
    ): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        super.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
    } else {
        super.registerReceiver(receiver, filter)
    }

    override fun registerReceiver(
        receiver: BroadcastReceiver?,
        filter: IntentFilter?,
        broadcastPermission: String?,
        scheduler: Handler?
    ): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        super.registerReceiver(receiver, filter, broadcastPermission, scheduler, Context.RECEIVER_EXPORTED)
    } else {
        super.registerReceiver(receiver, filter, broadcastPermission, scheduler)
    }
}

// ─── Centralized plugin logging ─────────────────────────────────────────────
// Every log statement in the plugin routes through RfidLog. Today it writes to
// Logcat exactly as before, so behaviour is unchanged. To wire it into an
// external logger system later (forward to Flutter over an EventChannel, write
// to a file, send to crash reporting, etc.) just set RfidLog.externalLogger
// ONCE — no individual call sites need to change:
//
//   RfidLog.externalLogger = { level, tag, message, throwable ->
//       // forward `message` wherever you want
//   }
//
object RfidLog {

    /**
     * Optional hook. When non-null, every log line is also forwarded here.
     * @Volatile so it can be set / read safely from any thread.
     * Signature: (level: "D"|"W"|"E", tag, message, throwable?)
     */
    @Volatile
    var externalLogger: ((level: String, tag: String, message: String, throwable: Throwable?) -> Unit)? = null

    fun d(tag: String, message: String) {
        Log.d(tag, message)
        forward("D", tag, message, null)
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.w(tag, message, throwable) else Log.w(tag, message)
        forward("W", tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (throwable != null) Log.e(tag, message, throwable) else Log.e(tag, message)
        forward("E", tag, message, throwable)
    }

    private fun forward(level: String, tag: String, message: String, throwable: Throwable?) {
        // Never let logging crash the plugin.
        try {
            externalLogger?.invoke(level, tag, message, throwable)
        } catch (e: Exception) {
            Log.e(tag, "RfidLog.externalLogger threw: ${e.message}")
        }
    }
}