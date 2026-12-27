package com.lokesh.tally.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

data class Accent(
    val name: String,
    val strong: Color,
    val pastel: Color,
    val soft: Color,
    val partner: Color,
)

object Palette {
    /** Fresh Mint is index 0 (Tally's signature default); all 7 Tidy sibling accents included. */
    val accents = listOf(
        Accent("Mint", Color(0xFF22A97A), Color(0xFFA8E6CF), Color(0xFFE3F7EE), Color(0xFF9FD8FF)),
        Accent("Lavender", Color(0xFF7C6CF2), Color(0xFFB9A7FF), Color(0xFFEDE8FF), Color(0xFFFFB79A)),
        Accent("Peach", Color(0xFFF07B4F), Color(0xFFFFC7A8), Color(0xFFFFEEE4), Color(0xFFFF9EC0)),
        Accent("Sky", Color(0xFF3A8FE0), Color(0xFFA8D8FF), Color(0xFFE4F2FF), Color(0xFFA8E6CF)),
        Accent("Rose", Color(0xFFE5577F), Color(0xFFFFB3C8), Color(0xFFFFE7EE), Color(0xFFFFCF9E)),
        Accent("Butter", Color(0xFFD99A00), Color(0xFFFFE08A), Color(0xFFFFF5D6), Color(0xFFA8E6CF)),
        Accent("Graphite", Color(0xFF4A4A55), Color(0xFFBDBDC9), Color(0xFFEEEEF3), Color(0xFF9FB4FF)),
    )

    val pastels = listOf(
        Color(0xFFFFFFFF), // 0 neutral
        Color(0xFFDCD3FF), // 1 lavender
        Color(0xFFFFD9C4), // 2 peach
        Color(0xFFC6EEDD), // 3 mint
        Color(0xFFCDE6FF), // 4 sky
        Color(0xFFFFEBA8), // 5 butter
        Color(0xFFFFCCDA), // 6 rose
        Color(0xFFE6E0D6), // 7 sand
    )

    val pastelNames = listOf("Neutral", "Lavender", "Peach", "Mint", "Sky", "Butter", "Rose", "Sand")

    val vivid = listOf(
        Color(0xFF6E6E7E), // 0 neutral
        Color(0xFF7C6CF2), // 1 lavender
        Color(0xFFF07B4F), // 2 peach
        Color(0xFF22A97A), // 3 mint
        Color(0xFF3A8FE0), // 4 sky
        Color(0xFFD99A00), // 5 butter
        Color(0xFFE5577F), // 6 rose
        Color(0xFF9C8462), // 7 sand
    )

    fun surfaceTint(index: Int, dark: Boolean): Color {
        val i = index.coerceIn(0, pastels.lastIndex)
        return if (!dark) {
            if (i == 0) Color.White else lerp(Color.White, pastels[i], 0.55f)
        } else {
            if (i == 0) Color(0xFF1C1C21) else lerp(Color(0xFF1C1C21), vivid[i], 0.24f)
        }
    }

    val income = Color(0xFF22A97A)
    val expense = Color(0xFFFF5C6C)
    val invest = Color(0xFF3A8FE0)
    val transfer = Color(0xFF7C6CF2)
    val warning = Color(0xFFE0A800)
    val success = Color(0xFF22A97A)
    val danger = Color(0xFFFF5C6C)
}
