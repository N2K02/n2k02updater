# Preserve the exact private JNI entry in the consuming minified app.
-keepclasseswithmembers,includedescriptorclasses class dev.n2k02.updater.NativeMetadataScanner {
    native <methods>;
}
