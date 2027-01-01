# SDK keep rules for MuseTrustManager, MuseOpusNative, and MuseWakeWordNative are bundled in
# the muse-gadget-android AAR consumer-rules.pro files, and ONNX Runtime / JNI trainer keep rules
# are bundled in echo-muse-custom-wake's consumer-rules.pro. Add app-specific rules here if needed.

# (Silence timeouts use the SDK CallSilenceConfig since SDK v0.5.1; no reflection keep needed.)
