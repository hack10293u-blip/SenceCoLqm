package vn.codex.skinlab

internal const val DEBUG_SHUTDOWN_COMMAND =
    "settings put global adb_enabled 0; " +
    "cmd='sleep 0.3; settings put global adb_enabled 0; settings put global adb_wifi_enabled 0; settings put global development_settings_enabled 0; " +
    "sleep 0.5; settings put global adb_enabled 0; settings put global adb_wifi_enabled 0; settings put global development_settings_enabled 0'; " +
    "(setsid /system/bin/sh -c \"\$cmd\" </dev/null >/dev/null 2>&1 &) || (nohup /system/bin/sh -c \"\$cmd\" </dev/null >/dev/null 2>&1 &)"
