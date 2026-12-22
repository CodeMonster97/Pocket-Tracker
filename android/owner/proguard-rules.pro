# PocketFinder Owner R8 rules
-repackageclasses ''
-allowaccessmodification
-optimizationpasses 5

# Keep annotations that osmdroid / Android inspect.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*

# osmdroid references optional third-party map formats and OSMDroid bonus packs.
-dontwarn org.osmdroid.**
-keep class org.osmdroid.** { *; }
-keep class org.osmdroid.tileprovider.modules.** { *; }
-dontwarn org.metalev.multitouch.**
-dontwarn uk.co.senab.**
-dontwarn com.google.**
