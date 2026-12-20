@file:OptIn(cc.noharry.agent.spi.ExperimentalAgentRuntimeApi::class)

package cc.noharry.bothy.server.runtime

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.bothy.server.server.BothyPersona
import cc.noharry.bothy.server.tools.BothyRunFacts
import cc.noharry.bothy.server.tools.BothyRuns
import cc.noharry.bothy.server.tools.WEB_SEARCH_RULE
import cc.noharry.bothy.server.tools.WEB_VERIFY_KIND
import cc.noharry.bothy.server.tools.WEB_VERIFY_RULE
import cc.noharry.bothy.server.tools.bothySkills
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RuntimePromptTest {
    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test fun theSystemPromptOpensWithXiaobosIdentity() {
        assertTrue(BothyPersona.identity.startsWith("You are 小博 (Xiaobo), the assistant of the Bothy sample app"))
    }

    @Test fun allBothySkillsHaveReadableAssetsAndVoiceSkillStaysInSystemPrompt() {
        val skills = bothySkills(context)
        skills.forEach { skill ->
            val body = context.assets.open(skill.assetPath).bufferedReader().use { it.readText() }
            assertTrue("skill ${skill.id} asset must not be blank", body.isNotBlank())
            assertFalse("skill ${skill.id} must not contain replacement char", body.contains('\uFFFD'))
        }
        val voice = skills.single { it.id == "debug_voice_progress" }
        assertTrue(voice.systemPrompt && voice.preload && voice.enabled)
        val voiceBody = context.assets.open(voice.assetPath).bufferedReader().use { it.readText() }
        assertTrue(voiceBody.contains("channel=speech, phase=progress"))
    }

    @Test
    fun theVerifyRuleIsBothysOnlyWhileTheTypeIsOffered() {
        val with = BothyRuns.systemRules(BothyRunFacts("", webSearch = false, subagentTypes = setOf(WEB_VERIFY_KIND))).joinToString("\n")
        val without = BothyRuns.systemRules(BothyRunFacts("", webSearch = false, subagentTypes = emptySet())).joinToString("\n")

        assertTrue(with.contains("agent=web-verify") && with.contains("do not wait_agent"))
        assertTrue(with.contains("speak at most two short sentences") && with.contains("details stay on the card"))
        assertFalse(without.contains("web-verify"))
    }

    @Test
    fun webAnswersAreCheckedInOneParallelStepAndNotSentToTheVerifier() {
        val both = BothyRuns.systemRules(BothyRunFacts("", webSearch = true, subagentTypes = setOf(WEB_VERIFY_KIND))).joinToString("\n")
        val noSearch = BothyRuns.systemRules(BothyRunFacts("", webSearch = false, subagentTypes = setOf(WEB_VERIFY_KIND))).joinToString("\n")

        assertTrue(both.contains("several search calls in the same response") && both.contains("answer once"))
        assertTrue(both.contains("decide which fit today before you calculate, route today only those"))
        assertTrue(both.indexOf(WEB_SEARCH_RULE) in 0 until both.indexOf(WEB_VERIFY_RULE))
        assertTrue(WEB_VERIFY_RULE.contains("what you found by searching the web yourself"))
        assertTrue(WEB_VERIFY_RULE.contains("Never for navigating to a place the user named; fuel, charging, parking"))
        assertTrue(WEB_VERIFY_RULE.contains("in the same response as show_card"))
        assertFalse(noSearch.contains(WEB_SEARCH_RULE))
    }
}
