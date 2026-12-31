-keep class hev.htproxy.** { *; }
-dontwarn hev.htproxy.**

# Ktor / SLF4J JVM-only optional classes not present on Android
-dontwarn java.lang.management.**
-dontwarn org.slf4j.impl.**
-dontwarn io.ktor.**
-keep class io.ktor.** { *; }
-keepnames class kotlinx.coroutines.**
