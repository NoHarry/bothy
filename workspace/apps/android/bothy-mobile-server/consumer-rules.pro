# Public facade for the Flutter host bridge.
-keep class cc.noharry.bothy.mobile.server.BothyMobileServer { *; }
-keep class cc.noharry.bothy.mobile.server.MobileDeviceStatus { *; }

# Canonical KMP Runtime 1.0 AppServerPlugin implementations registered by Bothy Mobile.
-keep class cc.noharry.agent.appserver.models.CoreModelsPlugin {
    public static ** INSTANCE;
    public <init>();
}
-keep class cc.noharry.agent.androiduse.appserver.AndroidUsePlugin {
    public static ** INSTANCE;
    public <init>();
}
-keep class cc.noharry.agent.device.appserver.DeviceToolsPlugin {
    public static ** INSTANCE;
    public <init>();
}
-keep class cc.noharry.bothy.mobile.core.MobileCatalogPlugin {
    public <init>(...);
}
-keep class cc.noharry.bothy.mobile.core.MobileKmpMemoryPlugin {
    public <init>(...);
}

# Embedded provider catalog and wire client DTOs in cc.noharry:agent-models.
-keep,includedescriptorclasses class cc.noharry.agent.models.** { *; }

# QuickJS script execution (Zipline) is intentionally excluded from Bothy Mobile.
-dontwarn cc.noharry.agent.exec.js.**
-dontwarn app.cash.zipline.**
