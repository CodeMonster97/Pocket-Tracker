# ---- PocketFinder R8 / R8 full-mode rules ------------------------------------

# Inline/merge aggressively and flatten package names for smaller DEX.
-repackageclasses ''
-allowaccessmodification
-optimizationpasses 5

# Strip logging calls from release code (also avoids leaking payload details).
-assumenosideeffects class android.util.Log {
    public static *** v(...);
    public static *** d(...);
    public static *** i(...);
    public static *** w(...);
    public static *** e(...);
}

# Keep annotations that some Play Services / Firebase reflection paths inspect.
-keepattributes Signature,InnerClasses,EnclosingMethod

# Firebase / Play Services ship their own consumer rules. Silence optional
# compile-time annotations that are not present at runtime.
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
