# SDK keep rules for MuseTrustManager, MuseOpusNative, and MuseWakeWordNative are bundled in
# the muse-gadget-android AAR consumer-rules.pro files. Add app-specific rules here if needed.

# SilenceTimeoutExtender scales CallSilenceTimer.timeoutMs via reflection.
-keepclassmembers class jp.nuits.muse.protocol.CallSilenceTimer {
    private long timeoutMs;
}
