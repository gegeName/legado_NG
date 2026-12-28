# These names and signatures are called by separately compiled Spider JARs.
-keep class com.github.catvod.** { *; }
-keep class io.legado.features.tvbox.config.** { *; }
-keep class io.legado.features.tvbox.provider.Episode { *; }

# Spider JARs resolve Gson from the host class loader and must see its original API.
-keep public class com.google.gson.*,com.google.gson.annotations.*,com.google.gson.reflect.*,com.google.gson.stream.* {
    public *;
    protected *;
}
