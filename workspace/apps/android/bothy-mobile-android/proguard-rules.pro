# App-level R8 rules for Bothy Mobile (Compose Multiplatform).
# Server, runtime, and plugin rules are inherited from bothy-mobile-server/consumer-rules.pro.
-keep class cc.noharry.bothy.mobile.BothyMobileApplication { *; }
-keep class cc.noharry.bothy.mobile.MainActivity { *; }
-keep class cc.noharry.bothy.mobile.AndroidDeviceCapabilitiesBridge { *; }
