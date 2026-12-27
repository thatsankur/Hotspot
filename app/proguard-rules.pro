# WireGuard's bundled native library resolves these names via JNI.
-keep class com.wireguard.android.backend.GoBackend {
    native <methods>;
}
