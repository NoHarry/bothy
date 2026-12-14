# Public facade for the Flutter host bridge.
-keep class cc.noharry.bothy.mobile.server.BothyMobileServer { *; }
-keep class cc.noharry.bothy.mobile.server.MobileDeviceStatus { *; }

# Manifest-discovered app server plugins instantiated by class name (PluginDiscovery).
-keep class cc.noharry.agent.appserver.models.ModelsPlugin {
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

# kotlinx.serialization DTOs decoded from services.json in agent-app-models.
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.CatalogData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.CatalogData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.ServiceData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.ServiceData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.ModelData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.ModelData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.EndpointData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.EndpointData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.PriceListData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.PriceListData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.UsageFieldsData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.UsageFieldsData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.ErrorData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.ErrorData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.RetryData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.RetryData$** { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.PriceData { *; }
-keep,includedescriptorclasses class cc.noharry.agent.appserver.models.PriceData$** { *; }

# Built-in script execution (agent-exec-js) is intentionally excluded from Bothy Mobile.
-dontwarn cc.noharry.agent.exec.js.**
