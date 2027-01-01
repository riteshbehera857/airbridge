# AirBridge app rules. Keep protocol models and their generated serializers.
-keep class dev.airbridge.core.** { *; }
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod

# Keep kotlinx.serialization runtime, generated serializers, and companions.
-keepattributes RuntimeVisibleAnnotations, AnnotationDefault
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class **$$serializer { *; }
-keepclassmembers class * {
    @kotlinx.serialization.Serializable *;
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1>$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class **
-keepclasseswithmembers class <1>$** {
    kotlinx.serialization.KSerializer serializer(...);
}
-dontnote kotlinx.serialization.**

# Keep Android manifest components.
-keep class dev.airbridge.app.storage.AirBridgeDocumentsProvider { *; }
-keep class dev.airbridge.app.service.AirBridgeService { *; }
-keep class dev.airbridge.app.service.RelayStartReceiver { *; }
-keep class dev.airbridge.app.relay.AirBridgeNotificationListener { *; }
-keep class dev.airbridge.app.relay.SendClipboardTileService { *; }
-keep class dev.airbridge.app.ShareReceiverActivity { *; }
-keep class dev.airbridge.app.relay.ClipboardCaptureActivity { *; }
-keep class dev.airbridge.app.ui.MainActivity { *; }

# BouncyCastle is used for identity certificate generation.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
