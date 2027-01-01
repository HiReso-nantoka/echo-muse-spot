# Manual build dependency inventory

Gradle's single-use daemon opens a localhost socket even with
`--no-daemon`, which stalls on permission cards in the build VM. When an
APK is assembled by hand (aapt2/kotlinc/d8/zipalign/apksigner), every
runtime dependency must be dexed explicitly — transitive dependencies of
the muse-gadget SDK are easy to miss. The v0.2.2 manual build initially
crashed with `NoClassDefFoundError: com/google/gson/stream/JsonReader`
for exactly this reason.

Runtime dependencies to include (from `app/build.gradle.kts` plus the
muse-gadget-android v0.5.1, echo-muse-custom-wake v0.2.4 POMs (upstream v0.2.0 / fork 0.2.4-beta.13)):

| Dependency | Version | Source |
|---|---|---|
| kotlinx-coroutines-core / -android | 1.11.0 | app + SDK |
| kotlin-stdlib (+ jdk7/jdk8) | 2.2.10 | SDK / kotlinc |
| muse-gadget media-rtc, wakeword, core | v0.5.1 | app (JitPack AARs) |
| echo-muse-custom-wake | v0.2.4 | app (JitPack AAR) |
| onnxruntime-android | 1.24.3 | custom-wake (runtime, Maven Central AAR) |
| org.jetbrains:annotations | 13.0 | kotlin-stdlib transitive (annotations) |
| okhttp | 4.12.0 | SDK core (compile) |
| okio-jvm | 3.6.0 | okhttp transitive |
| gson | 2.15.0 | SDK core (runtime) |
| bcprov-jdk18on | 1.87 | SDK core (runtime) |
| error_prone_annotations | 2.36.0 | gson transitive (annotations) |

Also copy these non-class resources into the APK:

- `META-INF/services/java.security.Provider` (from bcprov)
- `okhttp3/internal/publicsuffix/*` (from okhttp)
- `META-INF/services/kotlinx.coroutines.*` (from coroutines-android)
- AAR `assets/` trees: `assets/muse-gadget-android/{core,media-rtc,wakeword}/`
  (licences/attribution), `assets/echo-muse-custom-wake/` (licences), and
  `assets/wake/negatives.bin` + `assets/wake/silero_vad_16k_op15.onnx`
  (custom-wake runtime data — the app fails custom-wake asset verification
  without them)
- Wake feature-extraction models fetched at build time by upstream's
  `prepareWakeAssets` Gradle task (manual builds must fetch and SHA-256
  verify them the same way, see `app/build.gradle.kts`):
  `assets/wake/melspectrogram.onnx`,
  `assets/wake/embedding_model.onnx` (openWakeWord v0.5.1 release),
  `assets/wake/onnxruntime-LICENSE.txt`,
  `assets/wake/onnxruntime-ThirdPartyNotices.txt` (onnxruntime v1.24.3).
  Note the openWakeWord pretrained-model licence terms in
  `THIRD_PARTY_NOTICES.md` section 8 before redistributing.
- Native libraries for `armeabi-v7a` and `arm64-v8a` only (upstream
  `abiFilters`; drop ORT's x86/x86_64): `libmuse_opus.so`,
  `libmuse_wakeword.so`, `libcustom_wake_trainer.so`,
  `libonnxruntime.so`, `libonnxruntime4j_jni.so`. ORT makes the APK
  roughly 45 MB larger (both ARM ABIs, stored uncompressed).

Notes:

- Use build-tools 35+ d8; d8 from build-tools 34 fails on
  bcprov-jdk18on 1.87 with an internal NPE.
- kotlinc must be 2.2.x: the SDK/custom-wake/coroutines 1.11.0 metadata
  is Kotlin 2.2 and kotlinc 2.0.x rejects it. (2.2.10 installed under
  `~/android-dev/kotlinc-2.2.10` in the build VM, 2027-01-02.)
- aapt2 needs a `package` attribute: inject
  `package="jp.nuits.echomuse"` into a temporary manifest copy, and pass
  `--min-sdk-version 28 --target-sdk-version 34 --version-code/--version-name`
  explicitly (Gradle normally supplies them). Library AAR manifests only
  declare minSdk 28 (ORT 24) plus core's permissions, which the app
  manifest already lists, so no manifest merging is needed.
- Generate `R.java` via `aapt2 link --java` and hand-write `BuildConfig`
  with `VERSION_CODE/VERSION_NAME/APP_VERSION/MUSE_GADGET_SDK_VERSION/
  CUSTOM_WAKE_VERSION` matching `app/build.gradle.kts`.
- Verify the result by listing dex class descriptors and checking at
  least `com/google/gson/stream/JsonReader`, `okhttp3/OkHttpClient`,
  `okio/Buffer`, and
  `org/bouncycastle/jce/provider/BouncyCastleProvider`,
  `ai/onnxruntime/OrtEnvironment`, and
  `jp/nuits/echomuse/customwake/WakeEngine` are present, and
  compare the class set against the previous known-good APK.
- Obfuscation is unnecessary (source is public); sign with the same
  preserved key so the update installs in place.
- Packaging: `resources.arsc` and native `.so` libraries must be stored
  uncompressed (STORED) in the zip. Targeting Android R+ (API 30+)
  rejects a deflated `resources.arsc` at install time with
  `Failure [-124: ... resources.arsc ... stored uncompressed and aligned
  on a 4-byte boundary]` — this bit the first v0.2.2 manual repack.
  Always run `zipalign -p -f 4` on the unsigned APK before signing
  (`-p` page-aligns stored `.so` files), then confirm with
  `zipalign -c -v 4` and `apksigner verify` on the signed result.
  Signing after alignment does not break alignment; never re-zip or
  re-align after signing.

- Manifest placeholders: hand builds run aapt2 directly, so Gradle
  manifest-merger placeholders such as `${applicationId}` are NOT
  substituted and end up literally in the binary manifest. The update
  provider authority was `${applicationId}.fileprovider` in
  v0.2.3..v0.2.4-beta.2, so PackageInstaller reported "No content
  provider found" and online updates could not install. Keep manifest
  values literal, and after packaging verify with
  `aapt2 dump xmltree <apk> --file AndroidManifest.xml` that the
  provider authority is `jp.nuits.echomuse.fileprovider` and no
  `${...}` placeholder remains anywhere. Note the provider is the
  app's own `UpdateFileProvider` (no AndroidX FileProvider dependency);
  the class was present in every manual build — only the authority
  string was wrong. Devices on a broken build need one adb/manual
  install of a fixed build before online updates work again.
