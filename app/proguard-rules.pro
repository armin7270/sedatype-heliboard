# Keep native methods
-keepclassmembers class * {
    native <methods>;
}

# Keep classes that are used as a parameter type of methods that are also marked as keep
# to preserve changing those methods' signature.
-keep class helium314.keyboard.latin.dictionary.Dictionary
-keep class helium314.keyboard.latin.NgramContext
-keep class helium314.keyboard.latin.makedict.ProbabilityInfo

# after upgrading to gradle 8, stack traces contain "unknown source"
-keepattributes SourceFile,LineNumberTable
-dontobfuscate

# SedaType voice layer: JNI bridges + engine classes must survive minify
-keep class ir.tipstopnetwork.sedatype.** { *; }
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class ai.onnxruntime.** { *; }
-keep class org.vosk.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn ai.onnxruntime.**
-dontwarn org.vosk.**
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
-dontwarn javax.swing.**
-keep class com.sun.jna.** { *; }
