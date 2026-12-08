# WebRTC uses JNI – keep its classes intact
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
-dontwarn okhttp3.**
-dontwarn okio.**
# security-crypto (Tink) references compile-only annotations
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
