# JNI resolves native entry points by their Java class and method names.
-keepclasseswithmembernames,includedescriptorclasses class org.opencv.** {
    native <methods>;
}
-keep class org.opencv.core.Mat { public <init>(long); }
-keep class org.opencv.core.CvException { public <init>(java.lang.String); }
# ONNX Runtime resolves Java types and fields from native code at runtime.
-keep class ai.onnxruntime.** { *; }
