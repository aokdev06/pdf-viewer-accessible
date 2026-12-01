# react-native-accessible-pdf — consumer R8 / ProGuard rules
# Applied automatically when apps minify (minifyEnabled true).

# Nitro HybridView + JNI entry points (class names are registered by string).
-keep class com.margelo.nitro.accessiblepdf.** { *; }
-keepclassmembers class com.margelo.nitro.accessiblepdf.** {
  native <methods>;
  public <init>(...);
}

# React Native package / view manager discovery.
-keep class com.margelo.nitro.accessiblepdf.AccessiblePdfPackage { *; }
-keep class com.margelo.nitro.accessiblepdf.views.** { *; }

# pdfbox-android uses reflection for security handlers + structure tree.
# Its AAR already ships a subset; keep the common surfaces used for text extract.
-keep class com.tom_roush.pdfbox.** { *; }
-dontwarn com.tom_roush.pdfbox.**
