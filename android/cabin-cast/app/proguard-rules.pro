# Cabin Cast keeps WebRTC and OkHttp entry points if minify is turned on later.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
