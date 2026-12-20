@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server

import cc.noharry.agent.runtime.DefaultAgentRuntime
import cc.noharry.agent.runtime.RuntimeConfig
import cc.noharry.agent.session.SessionOptions
import cc.noharry.agent.store.MemorySessionStore
import cc.noharry.bothy.server.model.BothyFixtureModel
import kotlinx.coroutines.runBlocking

internal object AgentRuntimeSmoke {
    @JvmStatic
    fun runSmoke(): String {
        val runtime = DefaultAgentRuntime(
            store = MemorySessionStore(),
            config = RuntimeConfig(modelClient = BothyFixtureModel()),
        )
        return runBlocking {
            try {
                val session = runtime.createSession(SessionOptions(title = "sample-session"))
                "${session.id.value}:${runtime.javaClass.name.length}"
            } finally {
                runtime.shutdown()
            }
        }
    }
}
