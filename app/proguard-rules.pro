-keep class hev.htproxy.** { *; }
-dontwarn hev.htproxy.**

# Ktor / SLF4J JVM-only optional classes not present on Android
-dontwarn java.lang.management.**
-dontwarn org.slf4j.impl.**
-dontwarn org.fusesource.jansi.**
-dontwarn com.typesafe.config.**
-dontwarn io.ktor.**

# Keep only ServiceLoader & reflection entry points used by Ktor CIO + WebSockets
-keep class io.ktor.client.engine.cio.CIOEngineContainer { *; }
-keep class * implements io.ktor.client.HttpClientEngineContainer { *; }
-keep class * implements io.ktor.server.config.ConfigLoader { *; }
-keepnames class kotlinx.coroutines.**
