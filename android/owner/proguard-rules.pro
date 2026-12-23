# PocketFinder Owner R8 rules
-repackageclasses ''
-allowaccessmodification
-optimizationpasses 5

# Keep annotations that Android and reflection inspect.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*
