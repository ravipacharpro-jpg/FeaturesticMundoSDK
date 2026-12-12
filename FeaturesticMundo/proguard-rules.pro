-repackageclasses 'com.featurestic.mundo.i'
-allowaccessmodification
-keep class net_62v.external.** { *; }
-keep public class com.featurestic.mundo.core.MundoEngine { public *; }
-keep public class com.featurestic.mundo.core.MundoEngine$VirtualAppRecord { public *; }
-keep public class com.featurestic.mundo.core.MundoStreamproofGuard { public *; }
-keep public class com.featurestic.mundo.telemetry.MundoTelemetry { public *; }
-keep public class com.featurestic.mundo.manifest.MundoStubActivity* { *; }
-keep public class com.featurestic.mundo.core.MundoNative { public *; }
-keepclasseswithmembernames class * {
    native <methods>;
}
