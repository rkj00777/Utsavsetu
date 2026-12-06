
# ONNX Runtime Android JNI & Native Classes
-keep class ai.onnxruntime.** { *; }
-keepclassmembers class ai.onnxruntime.** {
    native <methods>;
    *;
}
-dontwarn ai.onnxruntime.**
