package cc.noharry.agent.appserver.image

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PictureBoardTest {
    @After
    fun clear() {
        PictureBoard.clear()
    }

    @Test
    fun tracksDrawingDrawnAndSettleTransitions() {
        PictureBoard.drawing("req-1", "sunset")
        assertNull(PictureBoard.all.value["req-1"]?.reference)
        PictureBoard.settle("req-1")
        assertNull(PictureBoard.all.value["req-1"])

        PictureBoard.drawing("req-2", "cat")
        PictureBoard.drawn("req-2", "generated-images/s/a.png", "cat")
        PictureBoard.settle("req-2")
        assertEquals("generated-images/s/a.png", PictureBoard.all.value["req-2"]?.reference)
    }
}
