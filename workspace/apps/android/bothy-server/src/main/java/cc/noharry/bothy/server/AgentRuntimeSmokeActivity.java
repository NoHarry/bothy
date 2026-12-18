package cc.noharry.bothy.server;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;

public final class AgentRuntimeSmokeActivity extends Activity {
    private static final String SMOKE_PREFIX = "agent-runtime-smoke:";
    private static volatile String lastRuntimeSmoke;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lastRuntimeSmoke = SMOKE_PREFIX + AgentRuntimeSmoke.runSmoke();
        View marker = new View(this);
        marker.setContentDescription(lastRuntimeSmoke);
        setContentView(marker);
    }
}
