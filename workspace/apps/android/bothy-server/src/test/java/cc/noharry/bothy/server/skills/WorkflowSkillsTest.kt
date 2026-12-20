package cc.noharry.bothy.server.skills

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import cc.noharry.bothy.server.tools.withSections
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WorkflowSkillsTest {
    private lateinit var context: Context
    private lateinit var triggers: List<Regex>

    @Before
    fun loadManifest() {
        context = ApplicationProvider.getApplicationContext()
        val raw = context.assets.open("runtime-workspace/skills/travel-planning/runtime.json").bufferedReader().use { it.readText() }
        triggers = Json.parseToJsonElement(raw).jsonObject.getValue("triggers").jsonArray
            .map { Regex(it.jsonPrimitive.content) }
    }

    private fun carriesTrip(input: String): Boolean = triggers.any { it.containsMatchIn(input) }

    @Test fun aTripIsPlannedWithTheTravelSkillButADayPlanOrARouteIsNot() {
        listOf(
            "下周五从上海出发去成都玩三天，帮我规划一下行程，带上来回的机票和酒店推荐",
            "国庆想去云南旅游",
            "帮我排一个西安3日游",
            "下周五从上海飞乌鲁木齐玩四天，帮我规划行程，带上机票和酒店",
            "下周六从上海坐高铁去杭州玩两天，帮我安排一下行程",
            "下周六从上海自驾去莫干山玩两天，帮我排个行程",
            "周末想自驾游去千岛湖",
        ).forEach { input ->
            assertTrue(input, carriesTrip(input))
        }
        listOf("我明天的行程是什么", "导航去虹桥机场", "去公司", "推荐一下杭州西湖边的酒店").forEach { input ->
            assertFalse(input, carriesTrip(input))
        }
        val raw = context.assets.open("runtime-workspace/skills/travel-planning/SKILL.md").bufferedReader().use { it.readText() }
        assertTrue(raw.contains("多日旅行规划"))
        val connected = raw.withSections(setOf("a2a"))
        val alone = raw.withSections(emptySet())
        assertEquals(1, Regex("(?m)^6\\. ").findAll(connected).count())
        assertEquals(1, Regex("(?m)^6\\. ").findAll(alone).count())
        assertTrue(connected.contains("或者把行程发给你的个人助手备份？」") && !connected.contains("<!--"))
        assertTrue(alone.contains("设成提醒？」") && !alone.contains("个人助手") && !alone.contains("<!--"))
    }
}
