# QuickJSInterrupt resolves QuickJSContext's private `runtime` (JSRuntime*) field via
# reflection to register JS_SetInterruptHandler. R8 optimization could strip the field if it
# only sees the reflective access; keep it and the JNI surface stable in release builds.
-keepclassmembers class com.whl.quickjs.wrapper.QuickJSContext {
    private long runtime;
}
-keep class me.rerere.common.quickjs.QuickJSInterrupt { *; }
-keepclasseswithmembers class me.rerere.common.quickjs.QuickJSInterrupt {
    native <methods>;
}
