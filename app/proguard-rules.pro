# Keep AndroidManifest components and JSON serialization classes intact if needed.
-keepattributes *Annotation*

# OkHttp (updater): optional TLS providers it probes for at runtime
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# HyperOS-style recents overlay + root helper client (reflection-free but instantiated by
# Service/Receiver/BootReceiver and Compose runtime; keep names stable for logging/debugging).
-keep class com.quicklauncher.app.recents.** { *; }
