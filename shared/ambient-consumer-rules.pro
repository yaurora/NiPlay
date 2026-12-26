# Entry points launched by app_process from the installed application classpath.
-keep class com.shilapi.xcertplay.mfi.LocalMfiProbe {
    public static void main(java.lang.String[]);
}

# JNI native declarations and exceptions thrown from C code (linux_i2c_jni.c).
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep class com.shilapi.xcertplay.transport.LinuxI2cNativeException {
    public <init>(int, java.lang.String);
}
