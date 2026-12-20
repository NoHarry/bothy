package cc.noharry.bothy.tui

/**
 * 8-bit half-block pixel art mascot faithfully modeled after Bothy's `bothy_mark.png` icon (Candidate B):
 * terracotta pitched roof, little stone chimney, round mossy-green buddy, and crisp glint eyes.
 * Renders cleanly on 6 terminal rows x 16 columns with transparent background around the silhouette.
 */
internal object TuiMascot {
    const val WIDTH_COLS: Int = 16

    // 12 pixel rows x 16 pixel cols -> packed vertically into 6 terminal lines via half-blocks.
    private val PIXEL_GRID: List<String> = listOf(
        "......RRRR..CC..",
        "....RRRRrrrrCc..",
        "..RRRRrGGrrRRC..",
        ".RRrGGGGGGGGrrR.",
        "..GGGGGGGGGGgg..",
        ".GGGWEGGGGWEggg.",
        ".GGGEEGGGGEEggg.",
        ".GggEEggggEEggd.",
        ".ggggggggggggdd.",
        "..ggggggggggdd..",
        "...ggggggggdd...",
        ".....dddddd.....",
    )

    private val PALETTE: Map<Char, Triple<Int, Int, Int>> = mapOf(
        'R' to Triple(236, 120, 66),  // #ec7842 bright terracotta roof
        'r' to Triple(194, 80, 38),   // #c25026 shaded roof tile
        'C' to Triple(192, 190, 184), // #c0beb8 light stone chimney
        'c' to Triple(138, 136, 130), // #8a8882 shaded stone chimney
        'G' to Triple(152, 192, 114), // #98c072 sunlit moss green
        'g' to Triple(116, 156, 84),  // #749c54 main moss green
        'd' to Triple(82, 116, 58),   // #52743a deep moss shadow
        'E' to Triple(24, 28, 34),    // #181c22 crisp dark eye
        'W' to Triple(248, 250, 252), // #f8fafc bright eye glint
    )

    private val PLAIN_FALLBACK: List<String> = listOf(
        "     /\\   []    ",
        "   /    \\ ||    ",
        "  /______\\||    ",
        "  | o   o |     ",
        "  |       |     ",
        "   \\_____/      ",
    )

    fun renderLines(ansi: Boolean): List<String> {
        if (!ansi) return PLAIN_FALLBACK
        val out = ArrayList<String>(PIXEL_GRID.size / 2)
        var y = 0
        while (y < PIXEL_GRID.size) {
            val topRow = PIXEL_GRID[y]
            val botRow = PIXEL_GRID.getOrNull(y + 1) ?: ".".repeat(WIDTH_COLS)
            out += renderRowPair(topRow, botRow)
            y += 2
        }
        return out
    }

    private fun renderRowPair(topRow: String, botRow: String): String {
        val sb = StringBuilder(256)
        for (x in 0 until WIDTH_COLS) {
            val top = PALETTE[topRow.getOrElse(x) { '.' }]
            val bot = PALETTE[botRow.getOrElse(x) { '.' }]
            when {
                top == null && bot == null -> sb.append(' ')
                top != null && bot == null -> sb.append(fg(top)).append('▀').append(RESET)
                top == null && bot != null -> sb.append(fg(bot)).append('▄').append(RESET)
                top == bot -> sb.append(fg(top!!)).append('█').append(RESET)
                else -> sb.append(fg(top!!)).append(bg(bot!!)).append('▀').append(RESET)
            }
        }
        return sb.toString()
    }

    private fun fg(rgb: Triple<Int, Int, Int>): String = "\u001B[38;2;${rgb.first};${rgb.second};${rgb.third}m"
    private fun bg(rgb: Triple<Int, Int, Int>): String = "\u001B[48;2;${rgb.first};${rgb.second};${rgb.third}m"

    private const val RESET = "\u001B[0m"
}
