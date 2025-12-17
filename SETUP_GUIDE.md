# Setup and Integration Guide

## Table of Contents
1. [Prerequisites](#prerequisites)
2. [SDK Installation](#sdk-installation)
3. [Plugin Integration](#plugin-integration)
4. [Testing](#testing)
5. [Common Issues](#common-issues)

## Prerequisites

### Required Software
- Flutter SDK 3.0.0 or higher
- Android Studio Arctic Fox or higher
- Kotlin 1.8.0 or higher
- Gradle 7.3.0 or higher

### Hardware
- Zebra RFD40XX device (or compatible reader)
- RFID tags for testing
- USB cable (for RFD40XX) or paired Bluetooth connection

### Android Permissions
The plugin automatically requests these permissions, but ensure they're in your `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.BLUETOOTH" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
<uses-permission android:name="android.permission.BLUETOOTH_SCAN" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-feature android:name="android.hardware.usb.host" />
```

## SDK Installation

### Step 1: Download Zebra RFID SDK

1. Visit: https://www.zebra.com/us/en/support-downloads/software/developer-tools/rfid-sdk-for-android.html
2. Download the latest version (2.0.3.162 or newer)
3. Extract the downloaded ZIP file
4. Locate the `RFIDAPI3Library.aar` file

### Step 2: Add SDK to Plugin

```bash
# Navigate to your plugin directory
cd zebra_rfid_plugin/android

# Create libs directory if it doesn't exist
mkdir -p libs

# Copy the AAR file to libs
cp /path/to/RFIDAPI3Library.aar libs/
```

### Step 3: Verify Gradle Configuration

Ensure your plugin's `android/build.gradle` contains:

```gradle
dependencies {
    implementation files('libs/RFIDAPI3Library.aar')
}
```

## Plugin Integration

### Step 1: Add Plugin to Your Project

#### Option A: Local Path (Development)
In your app's `pubspec.yaml`:

```yaml
dependencies:
  zebra_rfid_plugin:
    path: ../zebra_rfid_plugin  # Adjust path as needed
```

#### Option B: Git Repository
```yaml
dependencies:
  zebra_rfid_plugin:
    git:
      url: https://github.com/logicpixel/zebra_rfid_plugin.git
      ref: main
```

#### Option C: Pub.dev (When Published)
```yaml
dependencies:
  zebra_rfid_plugin: ^1.0.0
```

### Step 2: Install Dependencies

```bash
flutter pub get
```

### Step 3: Update Android Configuration

In your app's `android/app/build.gradle`:

```gradle
android {
    compileSdkVersion 34
    
    defaultConfig {
        applicationId "com.logicpixel.yourapp"
        minSdkVersion 26  // IMPORTANT: Must be 26 or higher
        targetSdkVersion 34
    }
    
    compileOptions {
        sourceCompatibility JavaVersion.VERSION_1_8
        targetCompatibility JavaVersion.VERSION_1_8
    }
    
    kotlinOptions {
        jvmTarget = '1.8'
    }
}
```

### Step 4: Import and Initialize

```dart
import 'package:flutter/material.dart';
import 'package:zebra_rfid_plugin/zebra_rfid_plugin.dart';

void main() async {
  WidgetsFlutterBinding.ensureInitialized();
  
  try {
    // Initialize for RFD40XX
    await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
    print('RFID Plugin initialized successfully');
  } catch (e) {
    print('Failed to initialize RFID Plugin: $e');
  }
  
  runApp(MyApp());
}
```

## Testing

### Basic Connection Test

```dart
Future<void> testConnection() async {
  try {
    // 1. Initialize
    print('Initializing...');
    await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
    
    // 2. Get readers
    print('Getting available readers...');
    final readers = await ZebraRfidPlugin.getAvailableReaders();
    print('Found ${readers.length} readers');
    
    if (readers.isEmpty) {
      print('No readers found!');
      return;
    }
    
    // 3. Connect
    print('Connecting to ${readers.first.name}...');
    final connected = await ZebraRfidPlugin.connect(readers.first.name);
    print('Connected: $connected');
    
    if (!connected) {
      print('Connection failed!');
      return;
    }
    
    // 4. Check connection
    final isConnected = await ZebraRfidPlugin.isConnected();
    print('Is connected: $isConnected');
    
    // 5. Start scanning
    print('Starting inventory...');
    await ZebraRfidPlugin.startInventory();
    
    // 6. Wait a bit
    await Future.delayed(Duration(seconds: 5));
    
    // 7. Stop scanning
    print('Stopping inventory...');
    await ZebraRfidPlugin.stopInventory();
    
    // 8. Disconnect
    print('Disconnecting...');
    await ZebraRfidPlugin.disconnect();
    
    print('Test completed successfully!');
  } catch (e) {
    print('Test failed: $e');
  }
}
```

### Tag Reading Test

```dart
Future<void> testTagReading() async {
  final tags = <String, int>{};
  
  // Listen to tag events
  final subscription = ZebraRfidPlugin.tagReadStream.listen((event) {
    tags[event.tagId] = (tags[event.tagId] ?? 0) + 1;
    print('Tag: ${event.tagId}, RSSI: ${event.rssi}, Total: ${tags[event.tagId]}');
  });
  
  try {
    // Initialize and connect (as above)
    await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
    final readers = await ZebraRfidPlugin.getAvailableReaders();
    await ZebraRfidPlugin.connect(readers.first.name);
    
    // Scan for 10 seconds
    await ZebraRfidPlugin.startInventory();
    await Future.delayed(Duration(seconds: 10));
    await ZebraRfidPlugin.stopInventory();
    
    print('
Total unique tags: ${tags.length}');
    print('Total reads: ${tags.values.fold(0, (a, b) => a + b)}');
  } finally {
    subscription.cancel();
    await ZebraRfidPlugin.disconnect();
  }
}
```

### Tag Writing Test

```dart
Future<void> testTagWriting() async {
  try {
    // Initialize and connect
    await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
    final readers = await ZebraRfidPlugin.getAvailableReaders();
    await ZebraRfidPlugin.connect(readers.first.name);
    
    // Write to a specific tag
    final tagId = 'E2801170'; // Replace with your tag ID
    final data = '3008';      // Hex data to write
    
    print('Writing to tag $tagId...');
    final success = await ZebraRfidPlugin.writeTag(
      tagId: tagId,
      data: data,
      memoryBank: 'EPC',
      offset: 2,
    );
    
    print('Write ${success ? 'successful' : 'failed'}');
  } catch (e) {
    print('Write test failed: $e');
  } finally {
    await ZebraRfidPlugin.disconnect();
  }
}
```

## Common Issues

### Issue 1: "Reader not found"

**Symptoms**: `getAvailableReaders()` returns empty list

**Solutions**:
1. Check device is powered on
2. For RFD40XX: Verify USB connection
3. For Bluetooth: Ensure device is paired
4. Check Android permissions are granted
5. Try reinitializing the plugin

```dart
// Reinitialize
await ZebraRfidPlugin.dispose();
await Future.delayed(Duration(seconds: 1));
await ZebraRfidPlugin.initialize(transportType: 'SERVICE_USB');
```

### Issue 2: "Connection failed"

**Symptoms**: `connect()` returns false or throws exception

**Solutions**:
1. Verify correct transport type:
   - RFD40XX: Use `SERVICE_USB`
   - Bluetooth readers: Use `SERVICE_SERIAL`
2. Check if another app is using the reader
3. Restart the device
4. Check Android version compatibility (min API 26)

```dart
// Debug connection
try {
  await ZebraRfidPlugin.connect(readerName);
} on RfidException catch (e) {
  print('RFID Error: ${e.message}');
  // Handle specific error
} catch (e) {
  print('Unknown error: $e');
}
```

### Issue 3: "No tags detected"

**Symptoms**: No tag events received during inventory

**Solutions**:
1. Verify tags are in range (typically 0-30 feet)
2. Check antenna power level (increase if needed)
3. Ensure tags are properly oriented
4. Verify inventory is actually started
5. Check event listener is set up correctly

```dart
// Increase power
await ZebraRfidPlugin.setAntennaPower(300); // Maximum power

// Verify inventory status
bool scanning = false;
ZebraRfidPlugin.statusEventStream.listen((event) {
  if (event.type == StatusEventType.INVENTORY_STARTED) {
    scanning = true;
    print('Inventory is running');
  }
});
```

### Issue 4: "Write operation failed"

**Symptoms**: `writeTag()` returns false or throws exception

**Solutions**:
1. Verify tag is not locked
2. Check tag supports writing to specified memory bank
3. Ensure correct data format (hex string)
4. Verify sufficient power level
5. Check tag is in range

```dart
// Increase power before write
await ZebraRfidPlugin.setAntennaPower(300);

// Verify tag is in range first
bool tagFound = false;
final subscription = ZebraRfidPlugin.tagReadStream.listen((event) {
  if (event.tagId == targetTagId) {
    tagFound = true;
  }
});

await ZebraRfidPlugin.startInventory();
await Future.delayed(Duration(seconds: 2));
await ZebraRfidPlugin.stopInventory();

if (tagFound) {
  // Now try to write
  await ZebraRfidPlugin.writeTag(/* ... */);
}
```

### Issue 5: "AAR file not found"

**Symptoms**: Build fails with "cannot find RFIDAPI3Library"

**Solutions**:
1. Verify AAR file is in `android/libs/` folder
2. Check Gradle configuration includes `implementation files('libs/RFIDAPI3Library.aar')`
3. Clean and rebuild:

```bash
cd android
./gradlew clean
cd ..
flutter clean
flutter pub get
flutter build apk
```

### Issue 6: "Permissions denied"

**Symptoms**: Connection fails with permission errors

**Solutions**:
1. Check `AndroidManifest.xml` has all required permissions
2. For Android 12+, request permissions at runtime:

```dart
import 'package:permission_handler/permission_handler.dart';

Future<void> requestPermissions() async {
  // Request Bluetooth permissions
  await Permission.bluetoothScan.request();
  await Permission.bluetoothConnect.request();
  
  // Request location permissions
  await Permission.locationWhenInUse.request();
  
  // Check status
  if (await Permission.bluetoothConnect.isGranted) {
    print('Permissions granted');
  }
}
```

### Issue 7: "Memory leak warnings"

**Symptoms**: App performance degrades over time

**Solutions**:
1. Always cancel stream subscriptions:

```dart
StreamSubscription? _tagSubscription;
StreamSubscription? _statusSubscription;

@override
void dispose() {
  _tagSubscription?.cancel();
  _statusSubscription?.cancel();
  ZebraRfidPlugin.dispose();
  super.dispose();
}
```

2. Clear tag cache regularly:

```dart
// Clear when starting new scan
_scannedTags.clear();
await ZebraRfidPlugin.startInventory();
```

## Performance Optimization

### 1. Batch Processing
Instead of updating UI for every tag event, batch updates:

```dart
Timer? _updateTimer;
final _pendingTags = <String, TagReadEvent>{};

void setupBatchProcessing() {
  ZebraRfidPlugin.tagReadStream.listen((event) {
    _pendingTags[event.tagId] = event;
  });
  
  // Update UI every 500ms
  _updateTimer = Timer.periodic(Duration(milliseconds: 500), (_) {
    if (_pendingTags.isNotEmpty) {
      setState(() {
        _scannedTags.addAll(_pendingTags);
        _pendingTags.clear();
      });
    }
  });
}
```

### 2. Optimize Power Settings

```dart
// For short-range reading (< 10 feet)
await ZebraRfidPlugin.setAntennaPower(200);

// For long-range reading (10-30 feet)
await ZebraRfidPlugin.setAntennaPower(300);
```

### 3. Configure Session for Your Use Case

```dart
// S0: Read tags quickly, high throughput
final config = ReaderConfig(session: 'S0', tagPopulation: 50);

// S1: Balanced (default)
final config = ReaderConfig(session: 'S1', tagPopulation: 100);

// S2: Longer persistence, slower but more reliable
final config = ReaderConfig(session: 'S2', tagPopulation: 200);

await ZebraRfidPlugin.configureReader(config);
```

## Next Steps

1. Review the [example app](example/lib/main.dart)
2. Read the [API documentation](README.md#api-reference)
3. Check Zebra's official documentation for advanced features
4. Join the Zebra Developer Community for support

## Additional Resources

- [Zebra Developer Portal](https://developer.zebra.com)
- [Zebra TechDocs](https://techdocs.zebra.com/dcs/rfid/)
- [RFID SDK for Android](https://www.zebra.com/us/en/support-downloads/software/developer-tools/rfid-sdk-for-android.html)
- [Flutter Plugin Development](https://flutter.dev/docs/development/packages-and-plugins/developing-packages)
