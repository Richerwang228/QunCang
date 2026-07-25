# TDLib's Java API is generated and crosses a fixed JNI boundary. Keep the
# native entry point names and the generated TdApi model intact. This is
# deliberately conservative for the first release; app code remains shrinkable.
-keep class org.drinkless.tdlib.Client { *; }
-keep class org.drinkless.tdlib.TdApi { *; }
-keep class org.drinkless.tdlib.TdApi$* { *; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Keep useful source/line information for locally decoded release crashes.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Apache Commons Compress exposes an optional Zstandard adapter. This app only
# uses ZIP/Zip64 and does not package zstd-jni, so the unreachable adapter may
# be removed without adding a native dependency.
-dontwarn com.github.luben.zstd.ZstdInputStream
