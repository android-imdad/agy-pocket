# R8 rules for the release build (minify + shrinkResources).
#
# OkHttp, Okio, CameraX, DataStore, Compose and kotlinx.coroutines ship their
# own consumer rules in their AARs and jars, and zxing's core reads no class by
# reflection, so they need nothing here.

# --- kotlinx.serialization ----------------------------------------------------
# The library's jar carries R8 rules for @Serializable classes. These repeat
# them for this app's classes (protocol messages, the stored Macs, update
# settings, the GitHub release reply, navigation routes), so serializers that
# are looked up by reflection keep working: Navigation's typed routes call
# serializer(KType), which finds a class's serializer through its Companion
# (or INSTANCE for objects) and the generated $$serializer class.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,EnclosingMethod,Signature

# In "-if ... class io.github.androidimdad.agypocket.**", <1> is only the part
# after the package, so the kept class is named in full below.

# The Companion field of a @Serializable class, and its serializer() method.
-if @kotlinx.serialization.Serializable class io.github.androidimdad.agypocket.**
-keepclassmembers class io.github.androidimdad.agypocket.<1> {
    static io.github.androidimdad.agypocket.<1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class io.github.androidimdad.agypocket.** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

# @Serializable objects (data object routes): INSTANCE and serializer().
-if @kotlinx.serialization.Serializable class io.github.androidimdad.agypocket.** {
    public static ** INSTANCE;
}
-keepclassmembers class io.github.androidimdad.agypocket.<1> {
    public static io.github.androidimdad.agypocket.<1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}

# The generated serializers themselves.
-keep,includedescriptorclasses class io.github.androidimdad.agypocket.**$$serializer { *; }
