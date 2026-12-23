# ==============================================================================
# Hermes Android — Release R8 / ProGuard Keep Rules (Android 14 / API 34+)
#
# Audited against all app components, persisted enums, WorkManager workers,
# WebRTC, GeckoView WebExtension delegates, Health Connect, Firebase/ML Kit, AndroidSVG,
# CommonMark, OkHttp/Okio, and Jetpack Compose.
#
# Designed for R8 full mode (`proguard-android-optimize.txt`) once
# `isMinifyEnabled = true` is enabled in `app/build.gradle.kts`.
# ==============================================================================

# ------------------------------------------------------------------------------
# 1. Stack Traces, Generics, and Runtime Annotations
# ------------------------------------------------------------------------------
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepattributes Signature,InnerClasses,EnclosingMethod
-keepattributes RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations

# ------------------------------------------------------------------------------
# 2. App Persisted Enums, Parcelables, Serializables & Native JNI Entry Points
# ------------------------------------------------------------------------------
# Many Hermes Android stores persist enum constant names into JSON / SharedPreferences
# and decode them via `Enum.valueOf(...)` or `entries.find { it.name == ... }`
# (e.g., AvatarPlayback, LibraryArtifactKind, MermaidDirection, MobileReminderOutcome,
# NativeChatContract, ActionStatus, PromptPhase, RelayStage, ReadingSize, ResultKind,
# CronScheduleKind, CronIntervalUnit, SessionShelf, RewindResendPhase, HermesColorSource,
# HermesThemeMode, UpdateStep, UpdateIssue, VoiceInputMode, AutoRead, ReleaseAbi).
# Prevent R8 full-mode enum unboxing or constant-name obfuscation across upgrades.
-keep enum app.hermes.android.** {
    public static final <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Preserve Parcelable creators and Serializable hooks.
-keepclassmembers class * implements android.os.Parcelable {
    static ** CREATOR;
}
-keepclassmembers class * implements java.io.Serializable {
    static final long serialVersionUID;
    static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}

# Preserve native JNI methods across app & bundled libraries (ML Kit, GeckoView).
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# The prefixed WebRTC AAR has no consumer rules. Native code also looks up
# Java callbacks, constructor descriptors and JNI Zero helpers by name.
-keep class livekit.org.webrtc.** { *; }
-keep class livekit.org.jni_zero.** { *; }

# ------------------------------------------------------------------------------
# 3. AndroidX WorkManager 2.12.0 Workers (Upgrade-Safe Persisted FQCNs)
# ------------------------------------------------------------------------------
# WorkManager stores Worker fully-qualified class names in its SQLite DB across
# app restarts and upgrades. Keeping exact class names and the standard
# (Context, WorkerParameters) constructor avoids ClassNotFoundException on upgrade.
-keep class app.hermes.android.** extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class androidx.work.WorkerParameters
-keepnames class * extends androidx.work.InputMerger
-keepclassmembers class * extends androidx.work.InputMerger {
    void <init>();
}

# ------------------------------------------------------------------------------
# 4. Android Manifest Components & AppWidget / FileProvider / Services
# ------------------------------------------------------------------------------
# AGP generates aapt_rules.txt from merged manifests, including release-only
# ClientApkProvider / AppUpdateService. Keep explicit fallback rules for custom
# FileProvider, JobService, TileService, AccessibilityService, and AppWidgetProvider.
-keep public class app.hermes.android.ClientApkProvider {
    public <init>();
}
-keep public class app.hermes.android.ComposerFileProvider {
    public <init>();
}
-keep public class app.hermes.android.WorkspaceWidgetProvider {
    public <init>();
}
-keep public class app.hermes.android.HermesQuickTileService {
    public <init>();
}
-keep public class app.hermes.android.PhoneAssistService {
    public <init>();
}
-keep public class app.hermes.android.RelayMessagingService {
    public <init>();
}
-keep public class app.hermes.android.MobileConnectorBackgroundService {
    public <init>();
}
-keep public class app.hermes.android.gateway.GatewayService {
    public <init>();
}

# ------------------------------------------------------------------------------
# 5. Mozilla GeckoView 162 & Built-in WebExtension Comment-Mode Bridge
# ------------------------------------------------------------------------------
# GeckoView AAR ships consumer rules for org.mozilla.geckoview.** and JNI targets.
# Reinforce JNIObject subclasses and our WebExtension delegate implementations.
-keep class org.mozilla.geckoview.** { *; }
-keep class org.mozilla.gecko.mozglue.JNIObject { *; }
-keep class * extends org.mozilla.gecko.mozglue.JNIObject { *; }
-keep class * implements org.mozilla.geckoview.WebExtension$MessageDelegate {
    *;
}
-keep class * implements org.mozilla.geckoview.WebExtension$PortDelegate {
    *;
}
-dontwarn java.beans.**

# ------------------------------------------------------------------------------
# 6. AndroidX Health Connect 1.1.0 & Bundled Protobuf Lite
# ------------------------------------------------------------------------------
# Health Connect uses reflection for GeneratedMessageLite protos, ErrorCode fields,
# and Parcelable Permission / ExerciseRoute intents.
-keepclassmembers class * extends androidx.health.platform.client.proto.GeneratedMessageLite {
    <fields>;
}
-keepclassmembers class androidx.health.platform.client.error.ErrorCode { *; }
-keepnames class androidx.health.platform.client.permission.Permission
-keepnames class androidx.health.platform.client.exerciseroute.ExerciseRoute
-keep class androidx.health.connect.client.records.** { *; }
-dontwarn sun.misc.Unsafe

# ------------------------------------------------------------------------------
# 7. Firebase Cloud Messaging 26.0.3, Installations & ML Kit Chinese OCR 16.0.1
# ------------------------------------------------------------------------------
# FirebaseInitProvider is removed from AndroidManifest.xml and initialized
# programmatically on user opt-in; ComponentRegistrars must stay discoverable.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    <init>();
}
-keep class com.google.firebase.messaging.FirebaseMessagingRegistrar { *; }
-keep class com.google.firebase.installations.FirebaseInstallationsRegistrar { *; }
-keep class com.google.mlkit.vision.text.chinese.** { *; }
-dontwarn com.google.auto.value.**

# ------------------------------------------------------------------------------
# 8. AndroidSVG 1.4 & CommonMark 0.33.0
# ------------------------------------------------------------------------------
# AndroidSVG 1.4 AAR ships no consumer proguard.txt and uses reflection inside
# CanvasLegacy, SVGImageView, and SimpleAssetResolver plus enum name parsing.
-keep enum com.caverock.androidsvg.** {
    public static final <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keep class com.caverock.androidsvg.SVGImageView {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}
-keepclassmembers class com.caverock.androidsvg.CanvasLegacy { *; }
-keepclassmembers class com.caverock.androidsvg.SimpleAssetResolver { *; }

# CommonMark 0.33.0 ships no consumer proguard.txt; preserve Extension SPI & AST nodes.
-keep class * implements org.commonmark.Extension { *; }
-keep class org.commonmark.node.** { *; }

# ------------------------------------------------------------------------------
# 9. OkHttp 5.5.1, Okio 3.18.1, Jetpack Compose 1.13.1 & Kotlin Coroutines 1.11.0
# ------------------------------------------------------------------------------
# Optional JVM/alternate TLS platform providers probed reflectively by OkHttp.
-dontwarn javax.annotation.**
-dontwarn org.codehaus.mojo.animal_sniffer.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Preserve Compose Runtime / Snapshot & Coroutines service-loaded dispatchers
# (complements AAR/JAR consumer rules under R8 full mode).
-keep class androidx.compose.runtime.internal.ComposableLambdaImpl { *; }
-keepnames class kotlinx.coroutines.android.AndroidDispatcherFactory
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler
-keepclassmembers class kotlinx.coroutines.** {
    volatile <fields>;
}

# ------------------------------------------------------------------------------
# 10. AndroidX Startup & ProfileInstaller 1.4.1
# ------------------------------------------------------------------------------
-keep class * implements androidx.startup.Initializer {
    <init>();
}
-keep class androidx.profileinstaller.ProfileInstallReceiver { *; }
