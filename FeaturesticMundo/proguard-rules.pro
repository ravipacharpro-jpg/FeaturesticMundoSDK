-repackageclasses 'com.featurestic.mundo.i'
-allowaccessmodification
-keep class net_62v.external.** { *; }
-keep public class com.featurestic.mundo.core.MundoEngine { public *; }
-keep public class com.featurestic.mundo.core.MundoEngine$VirtualAppRecord { public *; }
-keep public class com.featurestic.mundo.core.MundoStreamproofGuard { public *; }
-keep public class com.featurestic.mundo.telemetry.MundoTelemetry { public *; }
-keep public class com.featurestic.mundo.manifest.MundoStubActivity* { *; }
-keep public class com.featurestic.mundo.core.MundoNative { public *; }
# Keep the Instrumentation hook: R8 was stripping execStartActivity as unused,
# which disabled OAuth / Google Sign-In routing to Mundo*Activity.
-keep class com.featurestic.mundo.core.MundoInstrumentation { *; }
-keepclassmembers class android.app.Instrumentation {
    public android.app.ActivityResult execStartActivity(...);
}
-keepclasseswithmembernames class * {
    native <methods>;
}
