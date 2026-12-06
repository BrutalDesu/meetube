# TuneDAC Release R8 / ProGuard configuration

-keepattributes SourceFile,LineNumberTable
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Preserve custom annotations, Keep markers, and WebView JS bridges (PoToken, etc.)
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep <fields>;
    @androidx.annotation.Keep <methods>;
}
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# JNI native methods & TuneDAC Rust DSP / Dual-Deck engine / lifecycle entrypoints
-keep class com.newtube.mobile.dsp.MeetubeNative { *; }
-keep class com.newtube.mobile.dsp.DspLifecycle { *; }
-keep class com.newtube.mobile.dsp.DspLifecycle$** { *; }
-keep class com.newtube.mobile.dsp.RustAudioEngine { *; }
-keep class com.newtube.mobile.dsp.RustAudioEngine$** { *; }
-keep class com.newtube.mobile.dsp.DeviceAudioProfileManager { *; }
-keep class com.newtube.mobile.dsp.DeviceAudioProfileManager$** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Media3 custom AudioProcessors, AudioSinks & TuneDAC Hi-Res audio pipeline
-keep class * implements androidx.media3.common.audio.AudioProcessor { *; }
-keep class * extends androidx.media3.common.audio.BaseAudioProcessor { *; }
-keep class * extends androidx.media3.exoplayer.audio.ForwardingAudioSink { *; }
-keep class com.newtube.mobile.player.RustFeederAudioSink { *; }
-keep class com.newtube.mobile.player.RustFeederAudioSink$** { *; }
-keep class com.newtube.mobile.player.ParametricEq { *; }
-keep class com.newtube.mobile.player.ParametricEq$** { *; }
-keep class com.newtube.mobile.player.HeadphoneEq { *; }
-keep class com.newtube.mobile.player.HeadphoneEq$** { *; }
-keep class com.newtube.mobile.player.AudioEffects { *; }
-keep class com.newtube.mobile.player.AudioEffects$** { *; }
-keep class com.newtube.mobile.player.BassSwap { *; }
-keep class com.newtube.mobile.player.BassSwap$** { *; }
-keep class com.newtube.mobile.player.AudioPathMonitor { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneEq { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneEq$** { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneSpatial { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneSpatial$** { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneKaraoke { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneKaraoke$** { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneBitPerfect { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneLocal { *; }
-keep class com.newtube.mobile.ui.meetune.MeeTuneLocal$** { *; }
-keep class com.newtube.mobile.ui.playback.MeeTuneCrossfade { *; }
-keep class com.newtube.mobile.ui.playback.MeeTuneCrossfade$** { *; }

# Hi-Res External Music Addons & JSON/OpenSubsonic models
-keep class com.newtube.mobile.addons.** { *; }

# Upstream YouTube / MediaServiceCore reflection models, JsonPath adapters, Retrofit & Gson
-keep class * extends com.liskovsoft.googleapi.common.converters.jsonpath.typeadapter.JsonPathTypeAdapter { *; }
-keep @com.liskovsoft.googleapi.common.converters.jsonpath.JsonPath class * { *; }
-keep @com.liskovsoft.googleapi.common.converters.jsonpath.WithJsonPath class * { *; }
-keepclassmembers class * {
    @com.liskovsoft.googleapi.common.converters.jsonpath.JsonPath <fields>;
    @com.liskovsoft.googleapi.common.converters.regexp.RegExp <fields>;
    @com.google.gson.annotations.SerializedName <fields>;
}
-keep class com.liskovsoft.youtubeapi.** { *; }
-keep interface com.liskovsoft.youtubeapi.** { *; }
-keep class com.liskovsoft.googleapi.** { *; }
-keep interface com.liskovsoft.googleapi.** { *; }
-keep class com.liskovsoft.mediaserviceinterfaces.** { *; }
-keep interface com.liskovsoft.mediaserviceinterfaces.** { *; }
-keep class com.liskovsoft.sharedutils.** { *; }
-keep class com.liskovsoft.smartyoutubetv2.common.prefs.** { *; }

# J2V8 runtime & JavaScript callbacks
-keep class com.eclipsesource.v8.** { *; }

# SABR Protobuf & Cast/Presence reflection models
-keep class com.newtube.sabr.** { *; }
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }
-keep class com.newtube.mobile.casting.** { *; }
-keep class com.newtube.mobile.ui.meetune.DiscordPresence { *; }
-keep class com.newtube.mobile.ui.meetune.DiscordAddon { *; }

# Reflection-instantiated security/network & Serialization helpers
-keep class org.conscrypt.** { *; }
-keepclassmembers class * implements java.io.Serializable {
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    !static !transient <fields>;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}

# Expected optional/desktop/unused library references under R8 fullMode
-dontwarn org.conscrypt.**
-dontwarn org.brotli.dec.**
-dontwarn retrofit2.**
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.codehaus.mojo.animal_sniffer.IgnoreJRERequirement
-dontwarn com.jayway.jsonpath.**
-dontwarn org.slf4j.**
-dontwarn javax.annotation.**
-dontwarn java.lang.invoke.StringConcatFactory
-dontwarn org.mozilla.javascript.**
-dontwarn org.jsoup.**
-dontwarn org.xbill.DNS.**
-dontwarn com.sun.jna.**
-dontwarn javax.naming.**
-dontwarn lombok.Generated
