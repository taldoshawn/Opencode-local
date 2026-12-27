# Works around a native crash in JIT-compiled OkHttp hostname parsing by keeping the IDN table out of that method.
-keep,allowobfuscation class okhttp3.internal.idn.** { <fields>; <methods>; }

-keep class io.github.muntashirakon.crypto.spake2.Spake2Context { *; }

# AndroidJUnitRunner shares this dependency with the target. Keep it when instrumenting the minified standalone variant.
-keep class androidx.tracing.** { *; }
-keep class ai.opencode.app.local.ChatShellService { *; }

# API-gated helpers must stay out of callers that load on Android versions without the platform types.
-keep class ai.opencode.feature.composer.SpeechSupportApi33 { *; }
-keep class ai.opencode.feature.composer.SpeechDownloadApi34 { *; }
-keep class ai.opencode.feature.system.intents.SystemSearchIndexPlatform { *; }
