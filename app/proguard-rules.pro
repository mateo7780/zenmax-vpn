-keep class com.zenmax.vpn.** { *; }
# libbox is a gomobile JNI bridge — its API surface is reached by reflection from native code.
-keep class io.nekohasekai.libbox.** { *; }
-dontwarn org.json.**
-dontwarn io.nekohasekai.**
