# Android USB Mic (Root / UAC2)

Use a rooted Android phone as a **native USB Microphone** on Windows 10/11, Linux, and macOS — **no drivers or software required on the PC**.

Just enable the switch in the app, connect a USB cable, and your phone immediately appears as a standard USB Audio microphone in Windows, Discord, OBS, etc.

## How It Works

1. **USB Audio Class 2.0 (UAC2) Gadget via Linux ConfigFS** (`/config/usb_gadget/g1/functions/uac2.0`):
   - Emulates a standard USB Audio 2.0 device (`48 kHz`, `16-bit PCM`) directly in hardware/kernel.
2. **Low-Latency Audio Pipeline (~15–25 ms)**:
   - Captures audio via Android `AudioRecord` (with optional noise suppression / voice mode, gain `-12 dB .. +24 dB`, mute, and live VU meter).
   - Streams PCM to a lightweight static `arm64` native ALSA helper (`native/uac2_sink.c`, 62 KB) using non-blocking `poll(POLLOUT)` writes to the UAC2 gadget ALSA card (`/dev/snd/pcmC<N>D0p`).
3. **Magisk Module (`usb_mic_uac2_fix`) for Windows 10/11 Compatibility**:
   - On Linux 4.14 kernels, the stock `f_uac2` driver reports `wTerminalType = 0x0200 (Undefined)` for the input terminal and `0x0300 (Undefined)` for output. Windows `AudioEndpointBuilder` hides `Undefined` endpoints.
   - The included Magisk module loads a tiny kernel module (`uac2_winfix.ko`) at boot that patches `io_in_it_desc` to `0x0201 (Microphone)` while intentionally keeping `io_out_ot_desc` at `0x0300 (Undefined)`.
   - Result: Windows creates **only a Microphone** (`Source/Sink`) and **never creates a fake Speaker**, so your PC's system audio stays on your real headphones/speakers!

## Features

- Native Plug-and-Play USB microphone (no PC client needed)
- Microphone-only mode on Windows (does not hijack system audio output)
- Real-time signal level meter (VU meter)
- Gain control (`-12 dB` to `+24 dB`)
- 3 capture modes: **Voice (Noise Suppression)**, **Standard**, **Raw (Unprocessed)**
- Quick **Mute** button (in-app and in the notification shade)
- Foreground Service + WakeLock (works reliably with the screen off)
- Automatic restoration of normal USB mode (MTP/ADB) when turned off

## Downloads (Releases)

Grab the ready-to-install files from the [Releases](https://github.com/EugeneSolenov/AndroidUsbMic/releases) page:
- **`USB-Mic.apk`** — Android app (`arm64-v8a`, Android 8.0+, Root required)
- **`usb_mic_uac2_fix_magisk.zip`** — Magisk module for Windows 10/11 UAC2 fix (compiled for `4.14.356-openela-rc1-perf-gf623fe3c3acf` / Redmi Note 10 Pro `sweet`)

## Requirements

- Rooted Android device (Magisk / KernelSU / APatch)
- Kernel with `CONFIG_USB_CONFIGFS_F_UAC2=y`
- **Linux / macOS:** works out of the box with just `USB-Mic.apk`
- **Windows 10/11:** requires either Linux 5.10+ kernel with patched `f_uac2` OR the included `usb_mic_uac2_fix` Magisk module (built for your exact kernel vermagic)

## Project Structure

```
AndroidUsbMic/
├── app/                   # Android Kotlin app (UI, Foreground Service, ConfigFS manager)
├── native/
│   └── uac2_sink.c        # Static arm64 non-blocking ALSA PCM streamer
└── magisk_module/
    ├── src/uac2_winfix.c  # Minimal Linux 4.14 kernel module fixing UAC2 wTerminalType
    ├── service.sh         # Magisk boot script (checks uname -r before insmod)
    └── module.prop
```

## Building from Source

1. Compile `uac2_sink.c` for `arm64-v8a` (e.g. with Zig or Android NDK):
   ```bash
   zig cc -target aarch64-linux-musl -O2 -s -static native/uac2_sink.c -lm -o app/src/main/jniLibs/arm64-v8a/libuac2_sink.so
   ```
2. Build the APK with Gradle:
   ```bash
   gradle assembleDebug
   ```
