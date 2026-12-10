#!/system/bin/sh
MODDIR=${0%/*}
EXPECTED_VER="4.14.356-openela-rc1-perf-gf623fe3c3acf"
CUR_VER=$(uname -r)

if [ "$CUR_VER" = "$EXPECTED_VER" ] && [ -f "$MODDIR/uac2_winfix.ko" ]; then
  if ! grep -q "^uac2_winfix " /proc/modules 2>/dev/null; then
    insmod "$MODDIR/uac2_winfix.ko" 2>/dev/null
  fi
fi
