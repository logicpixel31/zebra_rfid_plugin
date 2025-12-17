# Quick Reference Guide

## Installation

```bash
# Add to pubspec.yaml
dependencies:
  zebra_rfid_plugin:
    path: path/to/plugin

# Install
flutter pub get
```

## Basic Usage

### 1. Initialize
```dart
await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
```

### 2. Connect
```dart
final readers = await ZebraRfidPlugin.getAvailableReaders();
await ZebraRfidPlugin.connect(readers.first.name);
```

### 3. Scan Tags
```dart
// Start
await ZebraRfidPlugin.startInventory();

// Listen
ZebraRfidPlugin.tagReadStream.listen((event) {
  print('Tag: ${event.tagId}, RSSI: ${event.rssi}');
});

// Stop
await ZebraRfidPlugin.stopInventory();
```

### 4. Write Tag
```dart
await ZebraRfidPlugin.writeTag(
  tagId: 'E2801170',
  data: '3008',
  memoryBank: 'EPC',
  offset: 2,
);
```

### 5. Locate Tag
```dart
await ZebraRfidPlugin.startLocationing('E2801170');
// Listen to tagReadStream for locationInfo
await ZebraRfidPlugin.stopLocationing();
```

### 6. Configure
```dart
await ZebraRfidPlugin.setAntennaPower(270);
await ZebraRfidPlugin.setBeeper(true);
```

### 7. Cleanup
```dart
await ZebraRfidPlugin.disconnect();
await ZebraRfidPlugin.dispose();
```

## Event Handling

### Tag Events
```dart
StreamSubscription? sub = ZebraRfidPlugin.tagReadStream.listen(
  (TagReadEvent event) {
    String tagId = event.tagId;
    int rssi = event.rssi;
    int count = event.count;
    double? distance = event.locationInfo;
  }
);
```

### Status Events
```dart
ZebraRfidPlugin.statusEventStream.listen((StatusEvent event) {
  switch (event.type) {
    case StatusEventType.TRIGGER_PRESSED:
      // Handle trigger press
      break;
    case StatusEventType.READER_DISCONNECTED:
      // Handle disconnection
      break;
    case StatusEventType.BATTERY_LOW:
      int level = event.data?['level'];
      break;
  }
});
```

## Common Configurations

### Short Range (< 10ft)
```dart
final config = ReaderConfig(
  antennaPower: 200,
  session: 'S0',
  tagPopulation: 50,
);
await ZebraRfidPlugin.configureReader(config);
```

### Long Range (10-30ft)
```dart
final config = ReaderConfig(
  antennaPower: 300,
  session: 'S2',
  tagPopulation: 200,
);
await ZebraRfidPlugin.configureReader(config);
```

### High Speed
```dart
final config = ReaderConfig(
  antennaPower: 270,
  session: 'S0',
  tagPopulation: 30,
);
await ZebraRfidPlugin.configureReader(config);
```

## Error Handling

```dart
try {
  await ZebraRfidPlugin.startInventory();
} on RfidException catch (e) {
  print('RFID Error: ${e.message}');
} catch (e) {
  print('Error: $e');
}
```

## Memory Banks

| Bank | Description | Typical Use |
|------|-------------|-------------|
| EPC | Electronic Product Code | Primary identifier |
| USER | User memory | Custom data storage |
| TID | Tag Identifier | Manufacturer info |
| RESERVED | Reserved memory | Kill/access passwords |

## Power Levels

| Level | Range | Use Case |
|-------|-------|----------|
| 100-150 | 0-5 ft | Very close range |
| 200-250 | 5-15 ft | Medium range |
| 270-300 | 15-30 ft | Long range |

## Sessions

| Session | Persistence | Use Case |
|---------|-------------|----------|
| S0 | ~500ms | Fast inventory |
| S1 | ~2s | Standard operations |
| S2 | ~10s | Reliable counting |
| S3 | ~10s | Special applications |

## Status Event Types

- `TRIGGER_PRESSED` - Trigger button pressed
- `TRIGGER_RELEASED` - Trigger button released
- `INVENTORY_STARTED` - Scanning started
- `INVENTORY_STOPPED` - Scanning stopped
- `READER_CONNECTED` - Reader connected
- `READER_DISCONNECTED` - Reader disconnected
- `BATTERY_LOW` - Battery below 20%
- `BATTERY_CRITICAL` - Battery below 10%
- `OPERATION_END` - Operation completed
- `LOCATIONING_STARTED` - Locationing started
- `LOCATIONING_STOPPED` - Locationing stopped
- `WRITE_SUCCESS` - Write operation succeeded
- `WRITE_FAILED` - Write operation failed

## Permissions (Android)

```xml
<!-- Bluetooth -->
<uses-permission android:name="android.permission.BLUETOOTH" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
<uses-permission android:name="android.permission.BLUETOOTH_SCAN" />

<!-- Location (required for Bluetooth) -->
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />

<!-- USB -->
<uses-feature android:name="android.hardware.usb.host" />
```

## Troubleshooting Quick Fixes

### No readers found
```dart
// Reinitialize
await ZebraRfidPlugin.dispose();
await Future.delayed(Duration(seconds: 1));
await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
```

### No tags detected
```dart
// Increase power
await ZebraRfidPlugin.setAntennaPower(300);
```

### Connection failed
```dart
// Check transport type matches device
// RFD40XX: SERVICE_USB
// Bluetooth: SERVICE_SERIAL
```

## Best Practices

1. ✅ Initialize once at startup
2. ✅ Always cancel stream subscriptions
3. ✅ Clear tag cache between scans
4. ✅ Handle disconnection events
5. ✅ Adjust power based on environment
6. ✅ Use try-catch for all operations
7. ✅ Call dispose() when done

## Resources

- [Full Documentation](README.md)
- [Setup Guide](SETUP_GUIDE.md)
- [Example App](example/lib/main.dart)
- [Zebra Developer Portal](https://developer.zebra.com)
