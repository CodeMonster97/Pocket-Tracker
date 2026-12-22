# PocketFinder Owner R8 rules
-repackageclasses ''
-allowaccessmodification
-optimizationpasses 5

# Keep annotations that Google Play services / Android inspect.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# Google Maps SDK for Android.
-keep class com.google.android.gms.maps.** { *; }
-keep class com.google.android.gms.common.** { *; }
-dontwarn com.google.android.gms.**
