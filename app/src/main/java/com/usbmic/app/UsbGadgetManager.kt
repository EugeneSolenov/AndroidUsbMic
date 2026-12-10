package com.usbmic.app

object UsbGadgetManager {

    private const val BACKUP_FILE = "/data/local/tmp/usbmic_orig_usb.env"

    data class Diagnostics(
        val hasRoot: Boolean,
        val hasConfigFs: Boolean,
        val hasUac2: Boolean,
        val udcName: String,
        val currentUac2Card: Int
    )

    fun checkDiagnostics(): Diagnostics {
        if (!RootShell.isRootAvailable()) {
            return Diagnostics(false, false, false, "", -1)
        }
        val res = RootShell.exec(
            """
            G=/config/usb_gadget/g1
            [ -d "${'$'}G" ] && echo "CONFIGFS=1" || echo "CONFIGFS=0"
            if [ -d "${'$'}G/functions/uac2.0" ]; then
              echo "UAC2=1"
            else
              mkdir -p "${'$'}G/functions/uac2.0" 2>/dev/null && echo "UAC2=1" || echo "UAC2=0"
            fi
            UDC=${'$'}(ls /sys/class/udc 2>/dev/null | head -n 1)
            echo "UDC=${'$'}UDC"
            CARD=${'$'}(grep -i "UAC2" /proc/asound/cards 2>/dev/null | head -n 1 | awk '{print ${'$'}1}')
            echo "CARD=${'$'}CARD"
            """.trimIndent()
        )

        var hasConfigFs = false
        var hasUac2 = false
        var udc = ""
        var card = -1

        for (line in res.stdout.lines()) {
            when {
                line == "CONFIGFS=1" -> hasConfigFs = true
                line == "UAC2=1" -> hasUac2 = true
                line.startsWith("UDC=") -> udc = line.removePrefix("UDC=").trim()
                line.startsWith("CARD=") -> card = line.removePrefix("CARD=").trim().toIntOrNull() ?: -1
            }
        }
        return Diagnostics(true, hasConfigFs, hasUac2, udc, card)
    }

    fun findUac2Card(): Int {
        val res = RootShell.exec(
            """grep -i "UAC2" /proc/asound/cards 2>/dev/null | head -n 1 | awk '{print ${'$'}1}'"""
        )
        return res.stdout.trim().toIntOrNull() ?: -1
    }

    fun isUac2Active(): Boolean {
        val res = RootShell.exec(
            """
            G=/config/usb_gadget/g1
            [ -L "${'$'}G/configs/b.1/function0" ] && readlink "${'$'}G/configs/b.1/function0" | grep -q "uac2" && [ -n "${'$'}(cat ${'$'}G/UDC 2>/dev/null)" ] && echo "ACTIVE" || echo "INACTIVE"
            """.trimIndent()
        )
        return res.stdout.trim() == "ACTIVE" && findUac2Card() >= 0
    }

    /**
     * Activates UAC2 USB Audio Gadget in ConfigFS.
     * Returns ALSA card index (>= 0) on success, or throws IllegalStateException with details.
     */
    fun enableUac2(keepAdb: Boolean): Int {
        val adbBlock = if (keepAdb) {
            """
            if [ -d "${'$'}G/functions/ffs.adb" ]; then
              ln -s "${'$'}G/functions/ffs.adb" "${'$'}G/configs/b.1/function1" 2>/dev/null || true
            fi
            """.trimIndent()
        } else {
            ""
        }

        val script = """
            set -e
            G=/config/usb_gadget/g1
            if [ ! -d "${'$'}G" ]; then
              echo "ERR: ConfigFS /config/usb_gadget/g1 not found" >&2
              exit 1
            fi
            UDC=${'$'}(cat "${'$'}G/UDC" 2>/dev/null || true)
            if [ -z "${'$'}UDC" ]; then
              UDC=${'$'}(ls /sys/class/udc 2>/dev/null | head -n 1)
            fi
            if [ -z "${'$'}UDC" ]; then
              echo "ERR: No UDC controller found" >&2
              exit 2
            fi

            # Save original USB state once if not already saved
            if [ ! -f "$BACKUP_FILE" ]; then
              {
                echo "ORIG_VID=${'$'}(cat ${'$'}G/idVendor 2>/dev/null || echo 0x18d1)"
                echo "ORIG_PID=${'$'}(cat ${'$'}G/idProduct 2>/dev/null || echo 0x4ee2)"
                echo "ORIG_CLASS=${'$'}(cat ${'$'}G/bDeviceClass 2>/dev/null || echo 0x00)"
                echo "ORIG_SUBCLASS=${'$'}(cat ${'$'}G/bDeviceSubClass 2>/dev/null || echo 0x00)"
                echo "ORIG_PROTO=${'$'}(cat ${'$'}G/bDeviceProtocol 2>/dev/null || echo 0x00)"
                echo "ORIG_PROD=${'$'}(cat ${'$'}G/strings/0x409/product 2>/dev/null || echo Android)"
                echo "ORIG_USB_CFG=${'$'}(getprop sys.usb.config 2>/dev/null || echo mtp,adb)"
              } > "$BACKUP_FILE"
            fi

            # Ensure uac2_winfix kernel module is loaded if installed via Magisk
            if ! grep -q "^uac2_winfix " /proc/modules 2>/dev/null; then
              if [ -f /data/adb/modules/usb_mic_uac2_fix/uac2_winfix.ko ]; then
                insmod /data/adb/modules/usb_mic_uac2_fix/uac2_winfix.ko 2>/dev/null || true
              fi
            fi

            mkdir -p "${'$'}G/functions/uac2.0" 2>/dev/null || true

            # Unbind UDC
            echo "" > "${'$'}G/UDC" 2>/dev/null || true

            # Remove all existing function symlinks in configs/b.1
            for lnk in "${'$'}G"/configs/b.1/*; do
              if [ -L "${'$'}lnk" ]; then
                rm -f "${'$'}lnk"
              fi
            done

            # Configure composite IAD + clean UAC2 USB descriptors
            echo 0xEF > "${'$'}G/bDeviceClass" 2>/dev/null || true
            echo 0x02 > "${'$'}G/bDeviceSubClass" 2>/dev/null || true
            echo 0x01 > "${'$'}G/bDeviceProtocol" 2>/dev/null || true
            echo 0x1d6b > "${'$'}G/idVendor"
            echo 0x0108 > "${'$'}G/idProduct"
            echo "Android USB Mic" > "${'$'}G/strings/0x409/product" 2>/dev/null || true
            echo "Android USB Mic" > "${'$'}G/configs/b.1/strings/0x409/configuration" 2>/dev/null || true

            # Configure UAC2 function: 48 kHz, 16-bit, stereo
            echo 3 > "${'$'}G/functions/uac2.0/p_chmask" 2>/dev/null || true
            echo 48000 > "${'$'}G/functions/uac2.0/p_srate" 2>/dev/null || true
            echo 2 > "${'$'}G/functions/uac2.0/p_ssize" 2>/dev/null || true
            echo 3 > "${'$'}G/functions/uac2.0/c_chmask" 2>/dev/null || true
            echo 48000 > "${'$'}G/functions/uac2.0/c_srate" 2>/dev/null || true
            echo 2 > "${'$'}G/functions/uac2.0/c_ssize" 2>/dev/null || true
            [ -f "${'$'}G/functions/uac2.0/req_number" ] && echo 4 > "${'$'}G/functions/uac2.0/req_number" 2>/dev/null || true

            ln -s "${'$'}G/functions/uac2.0" "${'$'}G/configs/b.1/function0"
            $adbBlock

            # Bind UDC
            echo "${'$'}UDC" > "${'$'}G/UDC"

            # Wait up to 3s for UAC2 ALSA card to appear
            CARD=""
            for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
              CARD=${'$'}(grep -i "UAC2" /proc/asound/cards 2>/dev/null | head -n 1 | awk '{print ${'$'}1}')
              if [ -n "${'$'}CARD" ] && [ -c "/dev/snd/pcmC${'$'}{CARD}D0p" ]; then
                echo "CARD=${'$'}CARD"
                exit 0
              fi
              sleep 0.2
            done

            echo "ERR: UAC2 ALSA card did not appear" >&2
            exit 3
        """.trimIndent()

        val res = RootShell.exec(script)
        if (!res.isSuccess) {
            throw IllegalStateException(
                res.stderr.ifBlank { res.stdout.ifBlank { "Не удалось активировать UAC2 (код ${res.exitCode})" } }
            )
        }
        val cardLine = res.stdout.lines().firstOrNull { it.startsWith("CARD=") }
        val card = cardLine?.removePrefix("CARD=")?.trim()?.toIntOrNull() ?: -1
        if (card < 0) {
            throw IllegalStateException("Аудиокарта UAC2Gadget не обнаружена")
        }
        return card
    }

    fun disableUac2() {
        val script = """
            G=/config/usb_gadget/g1
            [ ! -d "${'$'}G" ] && exit 0
            UDC=${'$'}(ls /sys/class/udc 2>/dev/null | head -n 1)

            ORIG_VID=0x18d1
            ORIG_PID=0x4ee2
            ORIG_CLASS=0x00
            ORIG_SUBCLASS=0x00
            ORIG_PROTO=0x00
            ORIG_PROD="Android"
            ORIG_USB_CFG="mtp,adb"

            if [ -f "$BACKUP_FILE" ]; then
              . "$BACKUP_FILE"
              rm -f "$BACKUP_FILE"
            fi

            echo "" > "${'$'}G/UDC" 2>/dev/null || true
            for lnk in "${'$'}G"/configs/b.1/*; do
              if [ -L "${'$'}lnk" ]; then
                rm -f "${'$'}lnk"
              fi
            done

            echo "${'$'}ORIG_CLASS" > "${'$'}G/bDeviceClass" 2>/dev/null || true
            echo "${'$'}ORIG_SUBCLASS" > "${'$'}G/bDeviceSubClass" 2>/dev/null || true
            echo "${'$'}ORIG_PROTO" > "${'$'}G/bDeviceProtocol" 2>/dev/null || true
            echo "${'$'}ORIG_VID" > "${'$'}G/idVendor" 2>/dev/null || true
            echo "${'$'}ORIG_PID" > "${'$'}G/idProduct" 2>/dev/null || true
            echo "${'$'}ORIG_PROD" > "${'$'}G/strings/0x409/product" 2>/dev/null || true

            # Re-trigger Android USB HAL / init to restore normal USB mode cleanly
            setprop sys.usb.config none 2>/dev/null || true
            sleep 0.2
            if [ -n "${'$'}ORIG_USB_CFG" ]; then
              setprop sys.usb.config "${'$'}ORIG_USB_CFG" 2>/dev/null || true
            else
              setprop sys.usb.config adb 2>/dev/null || true
            fi

            # Fallback: if init didn't rebind UDC within 1s, restore MTP+ADB manually
            sleep 0.8
            if [ -z "${'$'}(cat ${'$'}G/UDC 2>/dev/null)" ] && [ -n "${'$'}UDC" ]; then
              [ -d "${'$'}G/functions/ffs.mtp" ] && ln -s "${'$'}G/functions/ffs.mtp" "${'$'}G/configs/b.1/function0" 2>/dev/null || true
              [ -d "${'$'}G/functions/ffs.adb" ] && ln -s "${'$'}G/functions/ffs.adb" "${'$'}G/configs/b.1/function1" 2>/dev/null || true
              echo "${'$'}UDC" > "${'$'}G/UDC" 2>/dev/null || true
            fi
        """.trimIndent()
        RootShell.exec(script)
    }
}
