# AScan Agent - ofuscacao release (blindagem)
# SEM keep generico de pacote: data.**, ui.** etc. sao ofuscados de verdade.
# Activity/Service do manifest sao mantidos automaticamente pelo AAPT/R8.
-keep class com.ascan.ascanagent.MainActivity { *; }

# Enums lidos por nome nas preferencias (AtkMode.valueOf etc.)
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

-keepattributes *Annotation*
-keepattributes Signature
-keepattributes InnerClasses
-keepattributes EnclosingMethod

# Compose
-keepclassmembers class * {
    @androidx.compose.runtime.Composable *;
}
-dontwarn androidx.compose.**

# OkHttp / org.json (ja vem com regras proprias; so silenciar avisos)
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn org.json.**
-dontwarn javax.annotation.**

# Ofuscacao mais agressiva, sem quebrar Compose/Kotlin
-allowaccessmodification
-repackageclasses ''
