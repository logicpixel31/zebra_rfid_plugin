library zebra_rfid_plugin;

import 'dart:async';
import 'package:flutter/services.dart';

/// Main plugin class for Zebra RFID operations
class ZebraRfidPlugin {
  static const MethodChannel _channel = MethodChannel('zebra_rfid_plugin');
  static const EventChannel _tagReadEventChannel = EventChannel('zebra_rfid_plugin/tag_read_events');
  static const EventChannel _statusEventChannel = EventChannel('zebra_rfid_plugin/status_events');
  static const EventChannel _debugLogEventChannel = EventChannel('zebra_rfid_plugin/debug_logs');

  // Stream controllers for events
  static Stream<TagReadEvent>? _tagReadStream;
  static Stream<StatusEvent>? _statusStream;
  static Stream<Map<String, dynamic>>? _pluginLogStream;

  /// Initialize the RFID SDK
  /// [transportType] - 'SERVICE_USB' for RFD40XX or 'SERVICE_SERIAL' for Bluetooth devices
  static Future<bool> initialize({String transportType = 'SERVICE_USB'}) async {
    try {
      final bool result = await _channel.invokeMethod('initialize', {
        'transportType': transportType,
      });
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to initialize: ${e.message}', code: e.code);
    }
  }

  /// Get list of available RFID readers
  static Future<List<ReaderDevice>> getAvailableReaders() async {
    try {
      final List<dynamic> result = await _channel.invokeMethod('getAvailableReaders');
      return result.map((e) => ReaderDevice.fromMap(Map<String, dynamic>.from(e))).toList();
    } on PlatformException catch (e) {
      throw RfidException('Failed to get available readers: ${e.message}', code: e.code);
    }
  }

  /// Connect to a specific RFID reader
  static Future<bool> connect(String readerName) async {
    try {
      final bool result = await _channel.invokeMethod('connect', {
        'readerName': readerName,
      });
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to connect: ${e.message}', code: e.code);
    }
  }

  /// Disconnect from the current reader
  static Future<bool> disconnect() async {
    try {
      final bool result = await _channel.invokeMethod('disconnect');
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to disconnect: ${e.message}', code: e.code);
    }
  }

  /// Check if reader is connected
  static Future<bool> isConnected() async {
    try {
      final bool result = await _channel.invokeMethod('isConnected');
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to check connection: ${e.message}', code: e.code);
    }
  }

  /// Start inventory/scanning operation
  static Future<bool> startInventory() async {
    try {
      final bool result = await _channel.invokeMethod('startInventory');
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to start inventory: ${e.message}', code: e.code);
    }
  }

  /// Stop inventory/scanning operation
  static Future<bool> stopInventory() async {
    try {
      final bool result = await _channel.invokeMethod('stopInventory');
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to stop inventory: ${e.message}', code: e.code);
    }
  }

  /// Write data to a tag
  /// [tagId] - The EPC of the tag to write to
  /// [data] - The data to write
  /// [memoryBank] - Memory bank to write to (EPC, USER, TID, RESERVED)
  /// [offset] - Word offset in the memory bank
  static Future<bool> writeTag({
    required String tagId,
    required String data,
    String memoryBank = 'EPC',
    int offset = 0,
  }) async {
    try {
      final bool result = await _channel.invokeMethod('writeTag', {
        'tagId': tagId,
        'data': data,
        'memoryBank': memoryBank,
        'offset': offset,
      });
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to write tag: ${e.message}', code: e.code);
    }
  }

  /// Start tag locationing operation
  /// [tagId] - The EPC of the tag to locate
  static Future<bool> startLocationing(String tagId) async {
    try {
      final bool result = await _channel.invokeMethod('startLocationing', {
        'tagId': tagId,
      });
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to start locationing: ${e.message}', code: e.code);
    }
  }

  /// Stop tag locationing operation
  static Future<bool> stopLocationing() async {
    try {
      final bool result = await _channel.invokeMethod('stopLocationing');
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to stop locationing: ${e.message}', code: e.code);
    }
  }

  /// Switches the reader to the settings Locate needs (session S0, full power,
  /// no batching, quiet sled beeper), remembering the current ones. Returns the
  /// names of the settings the reader refused. [disconnect] restores them too.
  static Future<List<String>> applyLocateProfile() async {
    try {
      final List<dynamic> failed = await _channel.invokeMethod('applyLocateProfile');
      return failed.cast<String>();
    } on PlatformException catch (e) {
      throw RfidException('Failed to apply locate profile: ${e.message}', code: e.code);
    }
  }

  /// Puts back the settings replaced by [applyLocateProfile]. Returns the names
  /// of the settings that could not be restored.
  static Future<List<String>> restoreLocateProfile() async {
    try {
      final List<dynamic> failed = await _channel.invokeMethod('restoreLocateProfile');
      return failed.cast<String>();
    } on PlatformException catch (e) {
      throw RfidException('Failed to restore locate profile: ${e.message}', code: e.code);
    }
  }

  /// Chooses what the hardware trigger does. [mode] is 'RFID' or 'BARCODE'.
  /// RFID also turns the barcode scanner input off. [disconnect] goes back to
  /// BARCODE.
  static Future<bool> setTriggerMode(String mode) async {
    try {
      final bool result = await _channel.invokeMethod('setTriggerMode', {'mode': mode});
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to set trigger mode: ${e.message}', code: e.code);
    }
  }

  /// Arms the proximity beeper. Silent until [updateBeeper] is called.
  static Future<void> startBeeper({int volume = 50}) async {
    try {
      await _channel.invokeMethod('startBeeper', {'volume': volume});
    } on PlatformException catch (e) {
      throw RfidException('Failed to start beeper: ${e.message}', code: e.code);
    }
  }

  /// Reports a fresh signal level (1-100); the beep rate follows it. 0 is
  /// silent. Goes silent by itself 1 s after the last call.
  static Future<void> updateBeeper(int level) async {
    try {
      await _channel.invokeMethod('updateBeeper', {'level': level});
    } on PlatformException catch (e) {
      throw RfidException('Failed to update beeper: ${e.message}', code: e.code);
    }
  }

  static Future<void> stopBeeper() async {
    try {
      await _channel.invokeMethod('stopBeeper');
    } on PlatformException catch (e) {
      throw RfidException('Failed to stop beeper: ${e.message}', code: e.code);
    }
  }

  /// Keeps the screen from timing out while the app is in front.
  static Future<void> setKeepScreenOn(bool on) async {
    try {
      await _channel.invokeMethod('setKeepScreenOn', {'on': on});
    } on PlatformException catch (e) {
      throw RfidException('Failed to keep the screen on: ${e.message}', code: e.code);
    }
  }

  /// Configure reader settings
  static Future<bool> configureReader(ReaderConfig config) async {
    try {
      final bool result = await _channel.invokeMethod('configureReader', config.toMap());
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to configure reader: ${e.message}', code: e.code);
    }
  }

  /// Get current reader configuration
  static Future<ReaderConfig> getReaderConfig() async {
    try {
      final Map<dynamic, dynamic> result = await _channel.invokeMethod('getReaderConfig');
      return ReaderConfig.fromMap(Map<String, dynamic>.from(result));
    } on PlatformException catch (e) {
      throw RfidException('Failed to get reader config: ${e.message}', code: e.code);
    }
  }

  /// Set antenna power level (0-300)
  static Future<bool> setAntennaPower(int powerLevel) async {
    try {
      final bool result = await _channel.invokeMethod('setAntennaPower', {
        'powerLevel': powerLevel,
      });
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to set antenna power: ${e.message}', code: e.code);
    }
  }

  /// Enable or disable beeper
  static Future<bool> setBeeper(bool enabled) async {
    try {
      final bool result = await _channel.invokeMethod('setBeeper', {
        'enabled': enabled,
      });
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to set beeper: ${e.message}', code: e.code);
    }
  }

  /// Get reader battery level (for handheld readers)
  static Future<int> getBatteryLevel() async {
    try {
      final int result = await _channel.invokeMethod('getBatteryLevel');
      return result;
    } on PlatformException catch (e) {
      throw RfidException('Failed to get battery level: ${e.message}', code: e.code);
    }
  }

  /// Stream of tag read events
  static Stream<TagReadEvent> get tagReadStream {
    _tagReadStream ??= _tagReadEventChannel
        .receiveBroadcastStream()
        .map((event) => TagReadEvent.fromMap(Map<String, dynamic>.from(event)));
    return _tagReadStream!;
  }

  /// Stream of status events (trigger, battery, connection, etc.)
  static Stream<StatusEvent> get statusEventStream {
    _statusStream ??= _statusEventChannel
        .receiveBroadcastStream()
        .map((event) => StatusEvent.fromMap(Map<String, dynamic>.from(event)));
    return _statusStream!;
  }

  /// Stream of native plugin log entries forwarded from RfidLog.externalLogger.
  /// Each event is a map with keys: level ("D"|"W"|"E"), tag, message.
  /// Subscribe once at app startup to bridge native logs into FileLogger.
  static Stream<Map<String, dynamic>> get pluginLogStream {
    _pluginLogStream ??= _debugLogEventChannel
        .receiveBroadcastStream()
        .map((event) => Map<String, dynamic>.from(event as Map));
    return _pluginLogStream!;
  }

  /// Dispose resources
  static Future<void> dispose() async {
    try {
      await _channel.invokeMethod('dispose');
    } on PlatformException catch (e) {
      throw RfidException('Failed to dispose: ${e.message}', code: e.code);
    }
  }
}

/// Model class for Reader Device
class ReaderDevice {
  final String name;
  final String address;
  final String model;
  final bool isConnected;

  ReaderDevice({
    required this.name,
    required this.address,
    required this.model,
    required this.isConnected,
  });

  factory ReaderDevice.fromMap(Map<String, dynamic> map) {
    return ReaderDevice(
      name: map['name'] ?? '',
      address: map['address'] ?? '',
      model: map['model'] ?? '',
      isConnected: map['isConnected'] ?? false,
    );
  }

  Map<String, dynamic> toMap() {
    return {
      'name': name,
      'address': address,
      'model': model,
      'isConnected': isConnected,
    };
  }
}

/// Model class for Tag Read Event
class TagReadEvent {
  final String tagId;
  final int rssi;
  final int count;
  final String memoryBank;
  final String? memoryBankData;
  final int? pc;
  final double? locationInfo;
  final DateTime timestamp;

  TagReadEvent({
    required this.tagId,
    required this.rssi,
    required this.count,
    this.memoryBank = 'EPC',
    this.memoryBankData,
    this.pc,
    this.locationInfo,
    DateTime? timestamp,
  }) : timestamp = timestamp ?? DateTime.now();

  factory TagReadEvent.fromMap(Map<String, dynamic> map) {
    return TagReadEvent(
      tagId: map['tagId'] ?? '',
      rssi: map['rssi'] ?? 0,
      count: map['count'] ?? 1,
      memoryBank: map['memoryBank'] ?? 'EPC',
      memoryBankData: map['memoryBankData'],
      pc: map['pc'],
      locationInfo: map['locationInfo']?.toDouble(),
      timestamp: map['timestamp'] != null 
          ? DateTime.fromMillisecondsSinceEpoch(map['timestamp'])
          : DateTime.now(),
    );
  }

  Map<String, dynamic> toMap() {
    return {
      'tagId': tagId,
      'rssi': rssi,
      'count': count,
      'memoryBank': memoryBank,
      'memoryBankData': memoryBankData,
      'pc': pc,
      'locationInfo': locationInfo,
      'timestamp': timestamp.millisecondsSinceEpoch,
    };
  }
}

/// Model class for Status Event
class StatusEvent {
  final StatusEventType type;
  final String message;
  final Map<String, dynamic>? data;
  final DateTime timestamp;

  StatusEvent({
    required this.type,
    required this.message,
    this.data,
    DateTime? timestamp,
  }) : timestamp = timestamp ?? DateTime.now();

  factory StatusEvent.fromMap(Map<String, dynamic> map) {
    return StatusEvent(
      type: StatusEventType.fromString(map['type'] ?? 'UNKNOWN'),
      message: map['message'] ?? '',
      data: map['data'] != null ? Map<String, dynamic>.from(map['data']) : null,
      timestamp: map['timestamp'] != null 
          ? DateTime.fromMillisecondsSinceEpoch(map['timestamp'])
          : DateTime.now(),
    );
  }

  Map<String, dynamic> toMap() {
    return {
      'type': type.toString(),
      'message': message,
      'data': data,
      'timestamp': timestamp.millisecondsSinceEpoch,
    };
  }
}

/// Enum for Status Event Types
enum StatusEventType {
  TRIGGER_PRESSED,
  TRIGGER_RELEASED,
  INVENTORY_STARTED,
  INVENTORY_STOPPED,
  READER_CONNECTED,
  READER_DISCONNECTED,

  /// A sled was attached or detached. Independent of being connected to it.
  READER_APPEARED,
  READER_DISAPPEARED,
  BATTERY_LOW,
  BATTERY_CRITICAL,
  OPERATION_END,
  LOCATIONING_STARTED,
  LOCATIONING_STOPPED,
  WRITE_SUCCESS,
  WRITE_FAILED,
  ERROR,
  UNKNOWN;

  static StatusEventType fromString(String value) {
    return StatusEventType.values.firstWhere(
      (e) => e.name == value,
      orElse: () => StatusEventType.UNKNOWN,
    );
  }
}

/// Model class for Reader Configuration
class ReaderConfig {
  final int? antennaPower;
  final bool? beeperEnabled;
  final String? session;
  final int? tagPopulation;
  final bool? dynamicPowerEnabled;

  ReaderConfig({
    this.antennaPower,
    this.beeperEnabled,
    this.session,
    this.tagPopulation,
    this.dynamicPowerEnabled,
  });

  factory ReaderConfig.fromMap(Map<String, dynamic> map) {
    return ReaderConfig(
      antennaPower: map['antennaPower'],
      beeperEnabled: map['beeperEnabled'],
      session: map['session'],
      tagPopulation: map['tagPopulation'],
      dynamicPowerEnabled: map['dynamicPowerEnabled'],
    );
  }

  Map<String, dynamic> toMap() {
    return {
      if (antennaPower != null) 'antennaPower': antennaPower,
      if (beeperEnabled != null) 'beeperEnabled': beeperEnabled,
      if (session != null) 'session': session,
      if (tagPopulation != null) 'tagPopulation': tagPopulation,
      if (dynamicPowerEnabled != null) 'dynamicPowerEnabled': dynamicPowerEnabled,
    };
  }
}

/// Custom exception for RFID operations
class RfidException implements Exception {
  final String message;

  /// Native error code (NOT_SUPPORTED, NOT_CONNECTED, CANCELLED, ...), or null
  /// when the error did not come from the platform side.
  final String? code;

  RfidException(this.message, {this.code});

  @override
  String toString() => 'RfidException: $message';
}
