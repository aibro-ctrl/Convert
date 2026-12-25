package chat.convert.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val LEADERBOARD_DIFFICULTIES = listOf("Легко", "Средне", "Сложно")

internal data class LeaderboardGame(
    val name: String,
    val difficulties: Map<String, List<String>>,
)

internal data class ParsedLeaderboard(
    val kind: String,
    val title: String,
    val games: List<LeaderboardGame>,
    val overallTitle: String,
    val overall: List<String>,
    val petEntries: List<String>,
)

private val EMPTY_MARKER = Regex("пока нет игроков|пока нет питомцев|пока ни у кого нет питомцев", RegexOption.IGNORE_CASE)
private val DIFFICULTY_RE = Regex("^(Легко|Средне|Сложно)\\s*:?\\s*(.*)$", RegexOption.IGNORE_CASE)
private val ENTRY_SPLIT = Regex("\\s+·\\s+")

private fun splitEntries(value: String): List<String> =
    value.split(ENTRY_SPLIT).map { it.trim() }.filter { it.isNotEmpty() && !EMPTY_MARKER.containsMatchIn(it) }

/** Mirrors the Web parser so both clients render the same room-game and pet leaderboards. */
internal fun parseLeaderboard(text: String): ParsedLeaderboard {
    val lines = text.split(Regex("\\r?\\n")).map { it.trim() }.filter { it.isNotEmpty() }
    val title = lines.firstOrNull() ?: "🏆 Таблица лидеров"
    if (title.startsWith("🏆 Рейтинг питомцев")) {
        return ParsedLeaderboard(
            kind = "pets",
            title = title,
            games = emptyList(),
            overallTitle = "",
            overall = emptyList(),
            petEntries = lines.drop(1).filter { !EMPTY_MARKER.containsMatchIn(it) },
        )
    }

    val games = mutableListOf<LeaderboardGame>()
    val overall = mutableListOf<String>()
    var overallTitle = ""
    var currentGame: String? = null
    var currentDifficulty: String? = null
    var currentEntries = mutableMapOf<String, MutableList<String>>()
    var inOverall = false

    fun flushGame() {
        val name = currentGame
        if (name != null) {
            games += LeaderboardGame(name, currentEntries.mapValues { it.value.toList() })
        }
        currentGame = null
        currentDifficulty = null
        currentEntries = mutableMapOf()
    }

    for (line in lines.drop(1)) {
        if (line.startsWith("📊")) {
            flushGame()
            inOverall = true
            overallTitle = line
            continue
        }
        if (line.startsWith("🎮")) {
            if (inOverall) inOverall = false
            flushGame()
            currentGame = line.replace(Regex("^🎮\\s*"), "").trim()
            continue
        }
        if (inOverall) {
            if (!EMPTY_MARKER.containsMatchIn(line)) overall += splitEntries(line)
            continue
        }
        val name = currentGame ?: continue
        val match = DIFFICULTY_RE.matchEntire(line)
        if (match != null) {
            val raw = match.groupValues[1]
            currentDifficulty = raw.replaceFirstChar { it.uppercase() }.lowercase().replaceFirstChar { it.uppercase() }
            val rest = match.groupValues[2].trim()
            if (rest.isNotEmpty()) {
                currentEntries.getOrPut(currentDifficulty!!) { mutableListOf() } += splitEntries(rest)
            }
            continue
        }
        val difficulty = currentDifficulty
        if (difficulty != null && !EMPTY_MARKER.containsMatchIn(line)) {
            currentEntries.getOrPut(difficulty) { mutableListOf() } += splitEntries(line)
        }
    }
    flushGame()
    return ParsedLeaderboard(
        kind = "games",
        title = title,
        games = games,
        overallTitle = overallTitle.ifBlank { "📊 Общий рейтинг" },
        overall = overall,
        petEntries = emptyList(),
    )
}

@Composable
internal fun LeaderboardContent(text: String) {
    val colors = convertColors
    val parsed = parseLeaderboard(text)
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.surface.copy(alpha = 0.55f)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(parsed.title, color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 15.sp)
        if (parsed.kind == "pets") {
            if (parsed.petEntries.isEmpty()) {
                Text("Пока нет питомцев — заведите первого в настройках «Тамагочи».", color = colors.textSecondary, fontSize = 12.sp)
            } else {
                parsed.petEntries.forEachIndexed { index, entry ->
                    val parts = entry.split(ENTRY_SPLIT)
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surface).padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("${index + 1}", color = colors.accent, fontWeight = FontWeight.Bold, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(parts.firstOrNull() ?: entry, color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                            if (parts.size > 1) Text(parts.drop(1).joinToString(" · "), color = colors.textSecondary, fontSize = 11.sp)
                        }
                    }
                }
            }
            return@Column
        }
        if (parsed.games.isEmpty()) {
            Text("Пока нет игроков — сыграйте первую игру в меню помощника.", color = colors.textSecondary, fontSize = 12.sp)
        } else {
            Surface(shape = RoundedCornerShape(12.dp), color = colors.surface, border = BorderStroke(1.dp, colors.border), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth()) {
                    Row(Modifier.fillMaxWidth().background(colors.accentSoft).padding(vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Игра", color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, textAlign = TextAlign.Center, modifier = Modifier.weight(1.35f))
                        LEADERBOARD_DIFFICULTIES.forEach { diff ->
                            Text(diff, color = colors.textPrimary, fontWeight = FontWeight.Bold, fontSize = 11.5.sp, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                        }
                    }
                    parsed.games.forEachIndexed { index, game ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 7.dp), verticalAlignment = Alignment.Top) {
                            Text(
                                "🎮 ${game.name}",
                                color = colors.textPrimary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 12.sp,
                                modifier = Modifier.weight(1.35f).padding(horizontal = 4.dp),
                            )
                            LEADERBOARD_DIFFICULTIES.forEach { diff ->
                                val entries = game.difficulties[diff].orEmpty()
                                Box(Modifier.weight(1f).padding(horizontal = 3.dp), contentAlignment = Alignment.TopCenter) {
                                    Text(
                                        if (entries.isEmpty()) "—" else entries.joinToString("\n"),
                                        color = if (entries.isEmpty()) colors.textTertiary else colors.textSecondary,
                                        fontSize = 11.sp,
                                        lineHeight = 14.sp,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                        if (index != parsed.games.lastIndex) {
                            Box(Modifier.fillMaxWidth().padding(horizontal = 6.dp).background(colors.border).height(1.dp))
                        }
                    }
                }
            }
        }
        if (parsed.overall.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(parsed.overallTitle, color = colors.textPrimary, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                parsed.overall.forEachIndexed { index, entry ->
                    Text("${index + 1}. $entry", color = colors.textSecondary, fontSize = 12.sp)
                }
            }
        }
    }
}
