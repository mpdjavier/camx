# CamX MVP: minificación desactivada.
# Mantener clases de WebRTC si en el futuro se activa R8.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
