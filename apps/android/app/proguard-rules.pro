# UniFFI resolves native symbols and callback/structure fields by name through JNA.
-keep class com.sun.jna.** { *; }
-keepclasseswithmembers class app.doubao.wedged.ffi.** { native <methods>; }
-keep class app.doubao.wedged.ffi.** implements com.sun.jna.Callback { *; }
-keep class app.doubao.wedged.ffi.** extends com.sun.jna.Structure { *; }

# Native's optional desktop window helpers are never called on Android.
-dontwarn java.awt.Component
-dontwarn java.awt.GraphicsEnvironment
-dontwarn java.awt.HeadlessException
-dontwarn java.awt.Window
