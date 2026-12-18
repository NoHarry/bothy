package cc.noharry.agent.appserver.a2a

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A2aNamingGateTest {
    private val agents = listOf("Grok Bot")
    private val nicknames = listOf("云端助手", "个人助手")

    @Test
    fun backgroundWorkTheUserDidNotHandToTheAgentIsNotSent() {
        val reason = gate("在后台分别帮我查一下成都、重庆、西安这周末有什么好看的展览")
            .checkDenialReason("mcp__experimental_a2a_user_grok_bot__a2a_message_send", """{"text":"查展览"}""")
        assertNotNull(reason)
        assertTrue(reason!!.contains("spawn_agent"))
        assertNull(gate("随便").checkDenialReason("spawn_agent", "{}"))
    }

    @Test
    fun namingTheAgentAgreeingToItOrAnsweringItsQuestionIsSent() {
        assertNull(send("让 grok 帮我查一下明天的会议", """{"text":"查会议"}"""))
        assertNull(send("让云端助手帮我查一下明天的会议", """{"text":"查会议"}"""))
        assertNull(send("交给我的个人助手去订", """{"text":"订会议室"}"""))
        assertTrue(namesAgent("好的\n（回答你刚才的问题：要不要设成提醒，或者把行程发给你的个人助手备份？）", listOf("Grok Bot"), nicknames))
        val agreed = A2aNamingGate("好的", agents, nicknames, previousQuestion = "这个要交给 Grok Bot 去发吗？")
        assertNull(agreed.checkDenialReason("a2a_message_send", "{}"))
        assertNull(send("发到 zhang@example.com", """{"text":"zhang@example.com","taskId":"task-7"}"""))
    }

    @Test
    fun aNicknameCountsOnlyWhenTheHostHasIt() {
        assertFalse(namesAgent("让云端助手帮我查一下明天的会议", agents, nicknames = emptyList()))
        val reason = A2aNamingGate("让云端助手帮我查", agents, nicknames = emptyList())
            .checkDenialReason("mcp__experimental_a2a_user_grok_bot__a2a_message_send", "{}")
        assertNotNull(reason)
        assertFalse(reason!!.contains("(or say"))
        assertTrue(namesAgent("Ask My Cloud Assistant to book it", agents, nicknames = listOf("my cloud assistant")))
    }

    @Test
    fun genericWordsInALabelDoNotCountAsItsName() {
        assertFalse(namesAgent("帮我问问 AI 助手", listOf("AI Agent")))
        assertTrue(namesAgent("让小秘书订个会议室", listOf("小秘书")))
    }

    private fun gate(input: String) = A2aNamingGate(input, agents, nicknames)

    private fun send(input: String, arguments: String): String? =
        gate(input).checkDenialReason("mcp__experimental_a2a_user_grok_bot__a2a_message_send", arguments)
}
