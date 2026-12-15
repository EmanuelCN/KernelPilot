# kotlinx.serialization: keep generated serializers for @Serializable classes.
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class **$$serializer { *; }
# libsu reflection-free; nothing extra needed.

# JNI uses the battery reader's class and method names.
-keep class io.github.kernelpilot.monitor.NativeBattery { native <methods>; }
