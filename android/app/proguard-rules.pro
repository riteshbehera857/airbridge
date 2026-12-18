# AirBridge app rules. Keep protocol models and their generated serializers.
-keep class dev.airbridge.core.** { *; }
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

# BouncyCastle is used for identity certificate generation.
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
