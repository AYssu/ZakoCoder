# Release reflection boundaries. Keep these in sync with the pinned dependencies.
# Do not keep entire application/dependency packages or suppress all R8 warnings.

# terminal-emulator JNI.java is resolved by Java_com_termux_terminal_JNI_* in
# third_party/terminal-emulator/src/main/jni/termux.c (name-based JNI, not registration).
-keep,allowoptimization class com.termux.terminal.JNI {
    native <methods>;
}

# LSP4J 1.0.0 AnnotationUtil scans runtime annotations and generic method types.
# DefaultLanguageClient/LanguageServer endpoints use dynamic proxies and delegates.
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault
-keep @interface org.eclipse.lsp4j.jsonrpc.services.Json* { *; }
-keep @interface org.eclipse.lsp4j.jsonrpc.json.ResponseJsonAdapter { *; }
-keepclasseswithmembers,allowoptimization class * {
    @org.eclipse.lsp4j.jsonrpc.services.JsonRequest <methods>;
}
-keepclasseswithmembers,allowoptimization class * {
    @org.eclipse.lsp4j.jsonrpc.services.JsonNotification <methods>;
}
-keepclasseswithmembers,allowoptimization class * {
    @org.eclipse.lsp4j.jsonrpc.services.JsonDelegate <methods>;
}

# Gson's shipped consumer rules preserve its annotations, not LSP4J's unannotated
# wire fields. Restrict retention to protocol DTOs, not LSP4J implementation code.
# Keeping the class also preserves its generic signature under R8 full mode.
-keep,allowobfuscation class org.eclipse.lsp4j.* {
    <init>();
}
-keepclassmembers class org.eclipse.lsp4j.* {
    !static !transient <fields>;
}
-keep,allowobfuscation class org.eclipse.lsp4j.jsonrpc.messages.* {
    <init>();
}
-keepclassmembers class org.eclipse.lsp4j.jsonrpc.messages.* {
    !static !transient <fields>;
}
# EnumTypeAdapter reflects the exact field "value" and enum names. Numeric LSP
# values are not ordinal values, so renaming/removing this field corrupts the wire.
-keepclassmembers enum org.eclipse.lsp4j.** {
    <fields>;
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# TextMate 0.24.7 -> jcodings 1.0.64 loads registry names using Class.forName,
# then getField("INSTANCE"). Other encoder methods remain shrinkable/optimizable.
-keep,allowoptimization class org.jcodings.specific.*Encoding {
    public static ** INSTANCE;
}
-keep,allowoptimization class org.jcodings.transcode.specific.*Transcoder {
    public static ** INSTANCE;
}

# libsu launches this own RootService by its class name in a separate root process.
-keep class dev.zakocoder.app.device.VirtualScreenRootService { *; }
-keep class dev.zakocoder.app.device.IVirtualScreen$Stub { *; }
-keep class dev.zakocoder.app.device.IVirtualScreen$Stub$Proxy { *; }
