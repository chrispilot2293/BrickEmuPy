# Keep Chaquopy Python bridge classes and callbacks
-keep class com.chaquo.python.** { *; }
-keep class com.brickemupy.android.emulation.EmulatorCallbacks { *; }
-keep class com.brickemupy.android.emulation.EmulatorBridge { *; }
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
