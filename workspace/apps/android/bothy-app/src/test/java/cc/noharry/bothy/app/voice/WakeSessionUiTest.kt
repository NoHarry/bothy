package cc.noharry.bothy.app.voice
import cc.noharry.bothy.app.session.IDLE_MINUTE_STEPS
import cc.noharry.bothy.app.session.stepped
import org.junit.Assert.assertEquals
import org.junit.Test

/** The session settings' stepper for the quiet window. */
class WakeSessionUiTest {
    @Test fun steppersMoveToTheNextStepAndStopAtTheEnds() {
        assertEquals(10, stepped(5, IDLE_MINUTE_STEPS, up = true))
        assertEquals(3, stepped(5, IDLE_MINUTE_STEPS, up = false))
        assertEquals(10, stepped(7, IDLE_MINUTE_STEPS, up = true))
        assertEquals(5, stepped(7, IDLE_MINUTE_STEPS, up = false))
        assertEquals(240, stepped(240, IDLE_MINUTE_STEPS, up = true))
    }
}
