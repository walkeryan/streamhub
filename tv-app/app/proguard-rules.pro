# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class com.streamhub.tv.**$$serializer { *; }
-keepclassmembers class com.streamhub.tv.** { *** Companion; }
-keepclasseswithmembers class com.streamhub.tv.** { kotlinx.serialization.KSerializer serializer(...); }
# Ktor CIO
-dontwarn io.ktor.**
-dontwarn org.slf4j.**
-dontwarn java.lang.management.**
# Media3 FFmpeg extension (optional, loaded reflectively when present)
-keep class androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer { <init>(...); }
# Prebuilt FFmpeg audio renderer added by -Pstreamhub.ffmpegDecoder=true (same: found by name at runtime)
-keep class io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer { <init>(...); }

# window.StreamHubTV: the page calls these methods by name, so R8 must keep them (and the annotation).
-keepattributes JavascriptInterface
-keepclassmembers class com.streamhub.tv.shell.ShellBridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Crash reports (core/data .../crash/CrashReports.kt) are sent to the server as text and read there as
# they are. So the release build shrinks and optimizes but keeps every class and method name: without
# -dontobfuscate a report reads "at a3.b.o(SourceFile:12)" and its screen "native:a".
# The line numbers in a report are still R8's own (it moves code between methods); README.md,
# "Reading a crash report of a release build", says how to turn them into source lines.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
# The app's own exception classes are not folded into one another either: a report names the
# exception by its class.
-keep,allowshrinking class com.streamhub.tv.** extends java.lang.Throwable
