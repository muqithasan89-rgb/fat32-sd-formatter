# FAT32 SD Formatter (Android)

An Android app that formats SD cards (including cards larger than 32 GB) to **FAT32 (MBR, type `0x0C`)** over **USB OTG** without requiring root access.

## Why USB OTG instead of the internal SD card slot?
Non-rooted Android apps cannot access raw block devices like `/dev/block/mmcblk*`. Using Android's USB Host API (`UsbManager`) with a cheap USB OTG SD card reader lets the app speak USB Mass Storage Bulk-Only Transport (SCSI) directly to the card.

## How to build the ready-to-install `.apk`

### Option A: Android Studio (local)
1. Extract this ZIP and open the `Fat32SdFormatter` folder in **Android Studio**.
2. Wait for Gradle sync to finish.
3. Click **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. Copy `app/build/outputs/apk/debug/app-debug.apk` to your phone and install it.

### Option B: GitHub Actions (no Android Studio needed)
1. Push these files to a GitHub repository.
2. Open the **Actions** tab and run **Build Debug APK**.
3. Download the `fat32-sd-formatter-debug-apk` artifact containing `app-debug.apk`.
