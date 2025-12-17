# 📝 Complete Guide to Writing RFID Tags

This guide provides detailed instructions for writing data to RFID tags using the Zebra RFID Plugin.

---

## 📋 Table of Contents

1. [Understanding RFID Tag Memory](#understanding-rfid-tag-memory)
2. [Memory Banks Explained](#memory-banks-explained)
3. [Writing to Tags - Step by Step](#writing-to-tags---step-by-step)
4. [Common Use Cases](#common-use-cases)
5. [Cloning Tags](#cloning-tags)
6. [Troubleshooting](#troubleshooting)

---

## 🎯 Understanding RFID Tag Memory

RFID tags have different memory banks that serve different purposes:

```
┌─────────────────────────────────────────┐
│          RFID Tag Memory Layout         │
├─────────────────────────────────────────┤
│ RESERVED: Kill & Access Passwords       │
│ EPC:      Product Identifier (Main)     │
│ TID:      Tag ID (Read-Only, Unique)    │
│ USER:     Custom Data Storage            │
└─────────────────────────────────────────┘
```

### Memory Structure Example

For a typical tag with EPC: `E28011607000020971BC8155`

```
Word 0: [PC]   Protocol Control  (Read/Write)
Word 1: [CRC]  Checksum          (Auto-calculated)
Word 2+: [EPC] Your product ID   (Read/Write)
```

**Example breakdown:**
```
E28011607000020971BC8155
├─────┬─────┬──────────────────┐
PC    CRC   EPC DATA
E280  1160  7000020971BC8155
```

---

## 💾 Memory Banks Explained

### 1. **EPC Memory Bank** (Most Common)
- **Purpose**: Stores the Electronic Product Code
- **Use Case**: Product identification, inventory tracking
- **Typical Size**: 96-256 bits (12-32 hex characters)
- **Writable**: ✅ Yes
- **Example**: `7000020971BC8155`

### 2. **USER Memory Bank**
- **Purpose**: Custom data storage
- **Use Case**: Additional product info, serial numbers, batch codes
- **Typical Size**: 64-512 bits (8-64 hex characters)
- **Writable**: ✅ Yes
- **Example**: Store expiry date, lot number, etc.

### 3. **TID Memory Bank**
- **Purpose**: Tag Identifier (manufacturer assigned)
- **Use Case**: Tag authentication, tracking
- **Typical Size**: 32-96 bits
- **Writable**: ❌ No (Read-only)

### 4. **RESERVED Memory Bank**
- **Purpose**: Access and Kill passwords
- **Use Case**: Tag security, locking
- **Typical Size**: 64 bits (8 hex characters)
- **Writable**: ✅ Yes (with correct password)

---

## 📝 Writing to Tags - Step by Step

### Step 1: Understand Offset

**Offset** = Starting position in memory (measured in **words**, where 1 word = 2 bytes = 4 hex characters)

```
EPC Memory Layout:
┌────────┬────────┬─────────┬─────────┬─────────┐
│ Word 0 │ Word 1 │ Word 2  │ Word 3  │ Word 4  │
│   PC   │  CRC   │ EPC[0]  │ EPC[1]  │ EPC[2]  │
└────────┴────────┴─────────┴─────────┴─────────┘
Offset:    0        1         2         3         4
```

**Common Offsets:**
- **Offset 0**: Write PC + CRC + EPC (Full control, advanced)
- **Offset 1**: Write PC + EPC (CRC auto-calculated)
- **Offset 2**: Write EPC only (PC + CRC auto-generated) ✅ **RECOMMENDED**

### Step 2: Prepare Your Data

**Rules:**
1. Data must be in **hexadecimal** format
2. Length must be **multiple of 4** (since 1 word = 4 hex chars)
3. Use **uppercase** letters (A-F)

**Valid Examples:**
```dart
'3008'           // 4 chars = 1 word ✅
'30080000'       // 8 chars = 2 words ✅
'7000020971BC'   // 12 chars = 3 words ✅
```

**Invalid Examples:**
```dart
'300'            // 3 chars (not multiple of 4) ❌
'30G8'           // Invalid hex (G is not 0-9, A-F) ❌
'hello'          // Not hex ❌
```

### Step 3: Write to Tag

```dart
try {
  bool success = await ZebraRfidPlugin.writeTag(
    tagId: 'E28011607000020971BC8155',  // Current tag EPC
    data: '700002AABBCCDDEE',           // New EPC data (16 chars)
    memoryBank: 'EPC',                  // Target memory bank
    offset: 2,                          // Start at word 2 (skip PC/CRC)
  );
  
  if (success) {
    print('✅ Tag written successfully!');
  }
} catch (e) {
  print('❌ Write failed: $e');
}
```

---

## 🎯 Common Use Cases

### Use Case 1: Write Product Code (EPC Only) ✅ RECOMMENDED

**Scenario**: Update tag with new product identifier

```dart
Future<void> writeProductCode(String currentTagId, String newProductCode) async {
  try {
    // Ensure data is 16 hex chars (8 bytes)
    if (newProductCode.length != 16) {
      throw Exception('Product code must be exactly 16 hex characters');
    }
    
    bool success = await ZebraRfidPlugin.writeTag(
      tagId: currentTagId,
      data: newProductCode.toUpperCase(),
      memoryBank: 'EPC',
      offset: 2,  // Write EPC data only
    );
    
    if (success) {
      print('✅ Product code updated: $newProductCode');
    }
  } catch (e) {
    print('❌ Failed to write: $e');
  }
}

// Usage
await writeProductCode(
  'E28011607000020971BC8155',  // Old tag
  '7000020971AABBCC',           // New product code
);
```

**Result:**
```
Before: E280 1160 7000020971BC8155
After:  XXXX YYYY 7000020971AABBCC
        (new)(new) (YOUR DATA)
```

### Use Case 2: Write Additional Data to USER Memory

**Scenario**: Store batch number, expiry date, or serial number

```dart
Future<void> writeSerialNumber(String tagId, String serialNumber) async {
  // Convert serial to hex (example: "ABC123" -> hex)
  String hexSerial = serialNumber
      .codeUnits
      .map((c) => c.toRadixString(16).padLeft(2, '0'))
      .join()
      .toUpperCase();
  
  // Pad to multiple of 4
  while (hexSerial.length % 4 != 0) {
    hexSerial += '0';
  }
  
  await ZebraRfidPlugin.writeTag(
    tagId: tagId,
    data: hexSerial,
    memoryBank: 'USER',
    offset: 0,  // Start of USER memory
  );
}
```

### Use Case 3: Write Batch Information

```dart
class BatchInfo {
  final String batchNumber;
  final DateTime expiryDate;
  
  String toHex() {
    // Convert batch number (e.g., "B1234")
    String batchHex = batchNumber
        .codeUnits
        .map((c) => c.toRadixString(16).padLeft(2, '0'))
        .join();
    
    // Convert date to days since epoch
    int daysSinceEpoch = expiryDate.difference(DateTime(2020, 1, 1)).inDays;
    String dateHex = daysSinceEpoch.toRadixString(16).padLeft(4, '0');
    
    return (batchHex + dateHex).toUpperCase();
  }
}

Future<void> writeBatchInfo(String tagId, BatchInfo batch) async {
  await ZebraRfidPlugin.writeTag(
    tagId: tagId,
    data: batch.toHex(),
    memoryBank: 'USER',
    offset: 0,
  );
}
```

---

## 🔄 Cloning Tags

### Scenario: Copy EPC from one tag to another (virgin tag)

**Full Step-by-Step Process:**

#### Step 1: Read Source Tag

```dart
// Start inventory to read the source tag
await ZebraRfidPlugin.startInventory();

String? sourceTagId;

// Listen for the tag
ZebraRfidPlugin.tagReadStream.listen((event) {
  sourceTagId = event.tagId;
  print('Source tag scanned: $sourceTagId');
});

// Wait for user to scan source tag...
await Future.delayed(Duration(seconds: 2));
await ZebraRfidPlugin.stopInventory();
```

#### Step 2: Extract EPC Data

```dart
// Full tag ID example: E28011607000020971BC8155
// Structure: PC(4) + CRC(4) + EPC(16+)

String extractEPC(String fullTagId) {
  if (fullTagId.length >= 8) {
    // Skip first 8 characters (PC + CRC)
    return fullTagId.substring(8);
  }
  throw Exception('Invalid tag ID format');
}

String epcOnly = extractEPC(sourceTagId!);
print('EPC to clone: $epcOnly');
// Output: 7000020971BC8155
```

#### Step 3: Scan Target (Virgin) Tag

```dart
await ZebraRfidPlugin.startInventory();

String? targetTagId;

ZebraRfidPlugin.tagReadStream.listen((event) {
  targetTagId = event.tagId;
  print('Target tag scanned: $targetTagId');
});

// Wait for user to scan virgin tag...
await Future.delayed(Duration(seconds: 2));
await ZebraRfidPlugin.stopInventory();
```

#### Step 4: Write EPC to Target Tag

```dart
try {
  bool success = await ZebraRfidPlugin.writeTag(
    tagId: targetTagId!,      // Virgin tag
    data: epcOnly,            // EPC from source tag
    memoryBank: 'EPC',
    offset: 2,                // Write to EPC area only
  );
  
  if (success) {
    print('✅ Tag cloned successfully!');
    print('New tag EPC: $epcOnly');
  }
} catch (e) {
  print('❌ Clone failed: $e');
}
```

#### Complete Clone Function

```dart
Future<void> cloneTag() async {
  try {
    print('📍 Step 1: Scan source tag...');
    await ZebraRfidPlugin.startInventory();
    
    String? sourceTag = await waitForTag(Duration(seconds: 5));
    if (sourceTag == null) throw Exception('Source tag not found');
    
    await ZebraRfidPlugin.stopInventory();
    print('✅ Source tag: $sourceTag');
    
    // Extract EPC
    String epc = sourceTag.substring(8);
    print('📋 EPC to clone: $epc');
    
    print('📍 Step 2: Scan target (virgin) tag...');
    await ZebraRfidPlugin.startInventory();
    
    String? targetTag = await waitForTag(Duration(seconds: 5));
    if (targetTag == null) throw Exception('Target tag not found');
    
    await ZebraRfidPlugin.stopInventory();
    print('✅ Target tag: $targetTag');
    
    print('📍 Step 3: Writing...');
    bool success = await ZebraRfidPlugin.writeTag(
      tagId: targetTag,
      data: epc,
      memoryBank: 'EPC',
      offset: 2,
    );
    
    if (success) {
      print('✅ Clone complete!');
    } else {
      throw Exception('Write returned false');
    }
    
  } catch (e) {
    print('❌ Clone failed: $e');
  }
}

// Helper function
Future<String?> waitForTag(Duration timeout) async {
  String? scannedTag;
  
  final subscription = ZebraRfidPlugin.tagReadStream.listen((event) {
    scannedTag = event.tagId;
  });
  
  await Future.delayed(timeout);
  subscription.cancel();
  
  return scannedTag;
}
```

### UI Example for Tag Cloning

```dart
class TagCloningScreen extends StatefulWidget {
  @override
  _TagCloningScreenState createState() => _TagCloningScreenState();
}

class _TagCloningScreenState extends State<TagCloningScreen> {
  String? sourceTag;
  String? targetTag;
  String status = 'Ready';
  
  Future<void> scanSource() async {
    setState(() => status = 'Scanning source tag...');
    
    await ZebraRfidPlugin.startInventory();
    
    final subscription = ZebraRfidPlugin.tagReadStream.listen((event) {
      setState(() {
        sourceTag = event.tagId;
        status = 'Source tag captured';
      });
    });
    
    await Future.delayed(Duration(seconds: 3));
    subscription.cancel();
    await ZebraRfidPlugin.stopInventory();
  }
  
  Future<void> scanTarget() async {
    setState(() => status = 'Scanning target tag...');
    
    await ZebraRfidPlugin.startInventory();
    
    final subscription = ZebraRfidPlugin.tagReadStream.listen((event) {
      setState(() {
        targetTag = event.tagId;
        status = 'Target tag captured';
      });
    });
    
    await Future.delayed(Duration(seconds: 3));
    subscription.cancel();
    await ZebraRfidPlugin.stopInventory();
  }
  
  Future<void> performClone() async {
    if (sourceTag == null || targetTag == null) {
      setState(() => status = 'Please scan both tags first');
      return;
    }
    
    setState(() => status = 'Cloning...');
    
    try {
      String epc = sourceTag!.substring(8);
      
      bool success = await ZebraRfidPlugin.writeTag(
        tagId: targetTag!,
        data: epc,
        memoryBank: 'EPC',
        offset: 2,
      );
      
      if (success) {
        setState(() => status = '✅ Clone successful!');
      } else {
        setState(() => status = '❌ Clone failed');
      }
    } catch (e) {
      setState(() => status = '❌ Error: $e');
    }
  }
  
  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: Text('Tag Cloning')),
      body: Padding(
        padding: EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text('Status: $status', style: TextStyle(fontSize: 18)),
            SizedBox(height: 20),
            
            Card(
              child: Padding(
                padding: EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('Source Tag:', style: TextStyle(fontWeight: FontWeight.bold)),
                    Text(sourceTag ?? 'Not scanned'),
                    SizedBox(height: 10),
                    ElevatedButton(
                      onPressed: scanSource,
                      child: Text('Scan Source'),
                    ),
                  ],
                ),
              ),
            ),
            
            SizedBox(height: 10),
            
            Card(
              child: Padding(
                padding: EdgeInsets.all(16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text('Target Tag:', style: TextStyle(fontWeight: FontWeight.bold)),
                    Text(targetTag ?? 'Not scanned'),
                    SizedBox(height: 10),
                    ElevatedButton(
                      onPressed: scanTarget,
                      child: Text('Scan Target'),
                    ),
                  ],
                ),
              ),
            ),
            
            SizedBox(height: 20),
            
            ElevatedButton(
              onPressed: sourceTag != null && targetTag != null ? performClone : null,
              child: Text('Clone Tag'),
              style: ElevatedButton.styleFrom(
                padding: EdgeInsets.all(16),
                backgroundColor: Colors.green,
              ),
            ),
          ],
        ),
      ),
    );
  }
}
```

---

## ⚠️ Troubleshooting

### Problem: "Write failed: WRITE_BUSY"

**Cause**: Reader is scanning while trying to write

**Solution**:
```dart
// Ensure inventory is stopped
await ZebraRfidPlugin.stopInventory();
await Future.delayed(Duration(milliseconds: 500));

// Then write
await ZebraRfidPlugin.writeTag(...);
```

### Problem: "Write failed: Response timeout"

**Cause**: Tag moved out of range, or data format incorrect

**Solutions**:
1. Keep tag close to reader
2. Verify data is valid hex
3. Check data length is multiple of 4

```dart
String validateHexData(String data) {
  // Remove any spaces
  data = data.replaceAll(' ', '').toUpperCase();
  
  // Check if valid hex
  if (!RegExp(r'^[0-9A-F]+$').hasMatch(data)) {
    throw Exception('Data must be hexadecimal (0-9, A-F)');
  }
  
  // Check length
  if (data.length % 4 != 0) {
    throw Exception('Data length must be multiple of 4');
  }
  
  return data;
}
```

### Problem: "Tag not found"

**Cause**: Tag ID doesn't match any scanned tag

**Solution**:
```dart
// Verify tag is readable first
await ZebraRfidPlugin.startInventory();

bool tagFound = false;

final subscription = ZebraRfidPlugin.tagReadStream.listen((event) {
  if (event.tagId == targetTagId) {
    tagFound = true;
  }
});

await Future.delayed(Duration(seconds: 2));
subscription.cancel();
await ZebraRfidPlugin.stopInventory();

if (!tagFound) {
  print('❌ Tag not in range or unreadable');
  return;
}

// Now write
await ZebraRfidPlugin.writeTag(...);
```

### Problem: "Write succeeded but EPC didn't change"

**Cause**: Wrong offset or writing to wrong memory bank

**Solution**:
- For EPC changes, always use `offset: 2`
- Verify `memoryBank: 'EPC'`
- Check data length (typically 16 hex chars for EPC)

---

## 📊 Quick Reference

### Memory Bank Sizes
|-------------|--------------|----------------------------|
| Memory Bank | Typical Size | Example Data Length        |
|-------------|--------------|----------------------------|
| EPC         | 96-256 bits  | 12-32 hex chars            |
| USER        | 64-512 bits  | 8-64 hex chars             |
| TID         | 32-96 bits   | 8-24 hex chars (read-only) |
| RESERVED    | 64 bits      | 8 hex chars                |
|-------------|--------------|----------------------------|

### Offset Guide for EPC

| Offset | Writes To | Recommended |
|--------|-----------|-------------|
| 0 | PC + CRC + EPC | ❌ Advanced only |
| 1 | PC + EPC (CRC auto) | ⚠️ Careful |
| 2 | EPC only (PC+CRC auto) | ✅ Recommended |

### Data Format Examples

```dart
// Valid formats
'3008'              // 1 word
'30080000'          // 2 words
'700002AABBCC'      // 3 words

// Invalid formats
'300'               // Not multiple of 4
'30G8'              // Invalid hex
```

---

## 🎓 Best Practices

1. **Always use offset 2 for EPC writes** - Safest and most reliable
2. **Validate hex data** - Check format before writing
3. **Stop inventory before writing** - Prevents conflicts
4. **Keep tag close to reader** - Improves write success
5. **Handle errors gracefully** - Show user-friendly messages
6. **Test on a single tag first** - Before bulk operations
7. **Verify write success** - Read tag after writing to confirm

---

## 🆘 Need Help?

- Check the [README.md](README.md) for general plugin usage
- See [example/lib/main.dart](example/lib/main.dart) for complete working code
- Visit Zebra Developer Portal: https://developer.zebra.com
- Open an issue on GitHub for plugin-specific problems

---

**Last Updated**: December 2025 
**Plugin Version**: 1.0.0