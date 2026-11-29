# Only for the r8SerializationCheck task (build.gradle.kts), not for the app.
# Added to the release build's own rules for that one R8 run.

-keep class io.github.androidimdad.agypocket.R8SerializationProbe {
    public static void main(java.lang.String[]);
}

# The app's classes refer to Android, AndroidX, OkHttp and other classes that
# are not on this JVM run's class path. The probe does not reach them.
-dontwarn **
