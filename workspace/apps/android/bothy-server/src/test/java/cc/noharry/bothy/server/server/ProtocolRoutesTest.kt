package cc.noharry.bothy.server.server

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.agent.appserver.protocol.AppServerMethods
import cc.noharry.agent.appserver.protocol.MethodKind
import cc.noharry.bothy.protocol.ProtocolMethods
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Every Bothy-specific client request declared in [ProtocolMethods] is registered by Bothy's KMP 1.0 route modules. */
@RunWith(RobolectricTestRunner::class)
class ProtocolRoutesTest {
    @Test
    fun theServerAnswersEveryBothyClientRequestOfTheProtocol() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val coreNames = AppServerMethods.all.filter { it.kind == MethodKind.CLIENT_REQUEST }.mapTo(HashSet()) { it.name }
        val bothyDeclared = ProtocolMethods.all
            .filter { it.kind == MethodKind.CLIENT_REQUEST && it.name !in coreNames }
            .map { it.name }
        val registered = (bothyRoutes(app) + BothyHostRoutes(app) { emptyList() })
            .flatMap { it.toExtensionRoutes("test") }
            .map { it.method }
            .filter { it !in coreNames }

        assertEquals(bothyDeclared.sorted(), registered.sorted())
    }
}
