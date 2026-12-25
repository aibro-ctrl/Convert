package chat.convert.backend.repo

import chat.convert.backend.api.MessageDto
import chat.convert.backend.api.RoomFeatures
import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import chat.convert.backend.db.uuidOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.random.Random

/**
 * Native "Конверт Помощник" modules ported from the Telegram bot concept:
 * birthdays, horoscope, tamagotchi, games, secret santa and captcha. Everything is exposed through
 * the app UI and controlled per room by the creator/helpers via conversation features.
 */
class BotFeaturesService(
    private val db: Db,
    private val messages: MessagesRepository,
) {
    private val horoscopeProvider = HoroscopeProvider(db)

    companion object {
        val BOT_ID: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000b1")
        const val BOT_USERNAME = "convert_bot"
        const val BOT_NAME = "Конверт Помощник"

        private val zodiac = listOf(
            Triple("Козерог", 12 to 22, 1 to 19), Triple("Водолей", 1 to 20, 2 to 18),
            Triple("Рыбы", 2 to 19, 3 to 20), Triple("Овен", 3 to 21, 4 to 19),
            Triple("Телец", 4 to 20, 5 to 20), Triple("Близнецы", 5 to 21, 6 to 20),
            Triple("Рак", 6 to 21, 7 to 22), Triple("Лев", 7 to 23, 8 to 22),
            Triple("Дева", 8 to 23, 9 to 22), Triple("Весы", 9 to 23, 10 to 22),
            Triple("Скорпион", 10 to 23, 11 to 21), Triple("Стрелец", 11 to 22, 12 to 21),
        )
        private val signAliases = mapOf(
            "козерог" to "Козерог", "водолей" to "Водолей", "рыбы" to "Рыбы", "овен" to "Овен",
            "телец" to "Телец", "близнецы" to "Близнецы", "рак" to "Рак", "лев" to "Лев",
            "дева" to "Дева", "весы" to "Весы", "скорпион" to "Скорпион", "стрелец" to "Стрелец",
        )
        private val anagramWords = listOf("конверт", "сообщение", "дружба", "праздник", "питомец", "гороскоп", "команда", "подарок", "путешествие", "звездопад", "клавиатура", "уведомление")
        private val quizQuestions = listOf(
            Triple("Столица Франции?", listOf("Париж", "Лион", "Марсель", "Ницца"), "Париж"),
            Triple("Сколько цветов у радуги?", listOf("5", "6", "7", "9"), "7"),
            Triple("Какая планета ближе всего к Солнцу?", listOf("Венера", "Меркурий", "Земля", "Марс"), "Меркурий"),
            Triple("Столица Японии?", listOf("Киото", "Осака", "Токио", "Нагоя"), "Токио"),
            Triple("Сколько дней в високосном году?", listOf("364", "365", "366", "367"), "366"),
            Triple("Кто написал «Война и мир»?", listOf("Достоевский", "Толстой", "Чехов", "Гоголь"), "Толстой"),
        )
        private val crocWords = listOf("слон", "космонавт", "пицца", "радуга", "баскетбол", "динозавр", "гитара", "самолет", "мороженое", "библиотека", "фейерверк", "подводная лодка")
        private val horoscopeStart = listOf("Сегодня хороший день для", "Звёзды советуют", "Удачный момент для", "Стоит обратить внимание на", "Вдохновение подскажет")
        private val horoscopeEnd = listOf("новых знакомств и тёплых разговоров.", "спокойного планирования и порядка.", "смелых идей и небольшого риска.", "заботы о себе и близких.", "неожиданных приятных новостей.")
    }

    // ---- user profile: birthday & privacy ----
    fun getProfile(userId: UUID): JsonObject = db.readOnly { c ->
        val settings = c.queryOne("select settings::text as settings from profiles where id = ?", userId) { it.getString("settings") ?: "{}" }
        val obj = runCatching { appJson.parseToJsonElement(settings ?: "{}").jsonObject }.getOrNull() ?: buildJsonObject { }
        val birthday = obj["birthday"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val greetings = obj["birthdayGreetings"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
        buildJsonObject {
            put("birthday", birthday)
            put("birthdayGreetings", greetings)
            put("zodiac", birthday?.let { zodiacFor(it) })
        }
    }

    fun setProfile(userId: UUID, birthday: String?, birthdayGreetings: Boolean?): JsonObject = db.tx { c ->
        val patch = buildJsonObject {
            if (birthday != null) {
                val normalized = normalizeBirthday(birthday)
                if (normalized == null) throw ServiceException(400, "Укажите дату рождения в формате ДД.ММ")
                put("birthday", normalized)
            }
            if (birthdayGreetings != null) put("birthdayGreetings", birthdayGreetings)
        }
        c.exec("update profiles set settings = coalesce(settings, '{}'::jsonb) || ?::jsonb, updated_at = now() where id = ?", patch.toString(), userId)
        getProfileInTx(c, userId)
    }

    private fun getProfileInTx(c: Connection, userId: UUID): JsonObject {
        val settings = c.queryOne("select settings::text as settings from profiles where id = ?", userId) { it.getString("settings") ?: "{}" } ?: "{}"
        val obj = runCatching { appJson.parseToJsonElement(settings).jsonObject }.getOrNull() ?: buildJsonObject { }
        val birthday = obj["birthday"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return buildJsonObject {
            put("birthday", birthday)
            put("birthdayGreetings", obj["birthdayGreetings"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true)
            put("zodiac", birthday?.let { zodiacFor(it) })
        }
    }

    private fun normalizeBirthday(raw: String): String? {
        val m = Regex("^(\\d{1,2})[.\\-/](\\d{1,2})$").matchEntire(raw.trim()) ?: return null
        val d = m.groupValues[1].toInt(); val mo = m.groupValues[2].toInt()
        return try { LocalDate.of(2000, mo, d); "%02d.%02d".format(d, mo) } catch (_: Exception) { null }
    }

    private fun zodiacFor(birthday: String): String? {
        val parts = birthday.split('.'); val d = parts.getOrNull(0)?.toIntOrNull() ?: return null; val m = parts.getOrNull(1)?.toIntOrNull() ?: return null
        if (m !in 1..12 || d !in 1..31) return null
        val value = m * 100 + d
        return when {
            value >= 1222 || value <= 119 -> "Козерог"
            value <= 218 -> "Водолей"
            value <= 320 -> "Рыбы"
            value <= 419 -> "Овен"
            value <= 520 -> "Телец"
            value <= 620 -> "Близнецы"
            value <= 722 -> "Рак"
            value <= 822 -> "Лев"
            value <= 922 -> "Дева"
            value <= 1022 -> "Весы"
            value <= 1121 -> "Скорпион"
            else -> "Стрелец"
        }
    }

    // ---- horoscope (full daily forecast from the same three sources as the bot) ----
    private fun resolveHoroscopeSign(userId: UUID, signRaw: String?): Pair<HoroscopeProvider.Sign, Pair<Boolean, String>> {
        val profile = getProfile(userId)
        val birthday = profile["birthday"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val explicit = !signRaw.isNullOrBlank()
        val sign = HoroscopeProvider.resolveSign(signRaw, birthday) ?: HoroscopeProvider.SIGNS.first()
        val byBirthday = !explicit && birthday.isNotBlank() && HoroscopeProvider.signFromBirthday(birthday)?.key == sign.key
        return sign to (byBirthday to birthday)
    }

    suspend fun horoscope(userId: UUID, signRaw: String?): JsonObject {
        val (sign, birthdayInfo) = resolveHoroscopeSign(userId, signRaw)
        val forecast = horoscopeProvider.getForecast(sign)
        val report = HoroscopeProvider.buildReport(sign, forecast, birthdayInfo.first, birthdayInfo.second)
        return buildJsonObject {
            HoroscopeProvider.reportJson(report).forEach { (k, v) -> put(k, v) }
            put("availableSigns", buildJsonArray { HoroscopeProvider.SIGNS.forEach { add(JsonPrimitive(it.title)) } })
        }
    }

    // ---- tamagotchi ----
    private fun decayedPet(c: Connection, userId: UUID): JsonObject? {
        val row = c.queryOne("select species, name, hunger, happiness, energy, health, level, xp, coins, last_action_at from user_pets where user_id = ?", userId) { rs ->
            val last = rs.instant("last_action_at")
            val hours = java.time.Duration.between(last, Instant.now()).seconds.coerceAtLeast(0) / 3600.0
            listOf(rs.getString("species"), rs.getString("name"), rs.getInt("hunger"), rs.getInt("happiness"), rs.getInt("energy"), rs.getInt("health"), rs.getInt("level"), rs.getInt("xp"), rs.getInt("coins"), hours)
        } ?: return null
        val hours = row[9] as Double
        val hunger = ((row[2] as Int) - (hours * 3).toInt()).coerceIn(0, 100)
        val happiness = ((row[3] as Int) - (hours * 2).toInt()).coerceIn(0, 100)
        val energy = ((row[4] as Int) - (hours * 2).toInt()).coerceIn(0, 100)
        val health = ((row[5] as Int) - if (hunger < 20 || happiness < 20) (hours * 2).toInt() else 0).coerceIn(0, 100)
        return buildJsonObject {
            put("species", row[0] as String); put("name", row[1] as String)
            put("hunger", hunger); put("happiness", happiness); put("energy", energy); put("health", health)
            put("level", row[6] as Int); put("xp", row[7] as Int); put("coins", row[8] as Int)
            put("mood", when { health <= 10 -> "очень плохо"; hunger < 25 -> "голодный"; happiness < 25 -> "грустный"; energy < 25 -> "сонный"; else -> "отлично" })
        }
    }

    fun getPet(userId: UUID): JsonObject = db.readOnly { c -> decayedPet(c, userId) ?: buildJsonObject { } }

    fun adoptPet(userId: UUID, speciesRaw: String?, nameRaw: String?): JsonObject = db.tx { c ->
        val existing = decayedPet(c, userId)
        if (existing != null) return@tx existing
        val species = speciesRaw?.trim()?.lowercase()?.takeIf { it in setOf("cat", "dog", "fox", "panda", "dragon", "rabbit", "penguin", "turtle", "parrot", "snake") } ?: "cat"
        val name = nameRaw?.trim()?.take(40)?.takeIf { it.isNotEmpty() } ?: when (species) {
            "dog" -> "Шарик"; "fox" -> "Рыжик"; "panda" -> "Бамбук"; "dragon" -> "Спарк"; else -> "Мурзик"
        }
        c.exec("insert into user_pets (user_id, species, name) values (?, ?, ?) on conflict (user_id) do nothing", userId, species, name)
        decayedPet(c, userId)!!
    }

    fun petAction(userId: UUID, action: String): JsonObject = db.tx { c ->
        val pet = decayedPet(c, userId) ?: throw ServiceException(404, "Питомец ещё не заведён")
        val cooldownKey = "petAction:${action.lowercase()}"
        // Persist decay first, then apply action with a short in-memory-ish cooldown stored in settings? Keep simple: 5s DB check not needed.
        fun v(k: String) = pet[k]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        var hunger = v("hunger"); var happiness = v("happiness"); var energy = v("energy"); var health = v("health"); var xp = v("xp"); var level = v("level"); var coins = v("coins")
        var message: String
        when (action.lowercase()) {
            "feed" -> { hunger = (hunger + 25).coerceAtMost(100); happiness = (happiness + 3).coerceAtMost(100); message = "Питомец с аппетитом поел 🍖" }
            "play" -> { happiness = (happiness + 25).coerceAtMost(100); energy = (energy - 10).coerceAtLeast(0); xp += 15; message = "Питомец весело поиграл 🎾" }
            "walk" -> { happiness = (happiness + 15).coerceAtMost(100); energy = (energy - 12).coerceAtLeast(0); hunger = (hunger - 8).coerceAtLeast(0); xp += 20; message = "Питомец отлично погулял 🚶" }
            "sleep" -> { energy = (energy + 30).coerceAtMost(100); message = "Питомец сладко поспал 💤" }
            "clean" -> { happiness = (happiness + 10).coerceAtMost(100); health = (health + 10).coerceAtMost(100); message = "Питомец теперь чистый 🧹" }
            "heal" -> { health = (health + 30).coerceAtMost(100); coins = (coins - 5).coerceAtLeast(0); message = "Питомец подлечился 💊" }
            else -> throw ServiceException(400, "Неизвестное действие")
        }
        while (xp >= level * 100) { xp -= level * 100; level += 1; coins += 10 }
        coins += 2
        c.exec("update user_pets set hunger = ?, happiness = ?, energy = ?, health = ?, level = ?, xp = ?, coins = ?, last_action_at = now() where user_id = ?",
            hunger, happiness, energy, health, level, xp, coins, userId)
        val updated = decayedPet(c, userId)!!
        buildJsonObject {
            updated.forEach { (k, valJson) -> put(k, valJson) }
            put("message", message)
        }
    }

    // ---- room games (rules ported from /bot/games.py: difficulty, rounds, hints, leaderboard) ----
    data class GameEvent(val conversationId: UUID, val message: MessageDto, val directUserId: UUID? = null)

    private data class ActiveGame(
        val kind: String,
        val prompt: String,
        val answer: String,
        val data: JsonObject,
        val startedBy: UUID,
        val startedAt: Instant,
    )

    private fun difficultyTitle(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "легко", "1" -> "Легко"
        "сложно", "3" -> "Сложно"
        else -> "Средне"
    }

    private fun normalizeDifficulty(raw: String?): String = when (raw?.trim()?.lowercase()) {
        "легко", "1" -> "легко"
        "сложно", "3" -> "сложно"
        else -> "средне"
    }

    private fun gameTitle(kind: String): String = when (kind) {
        "anagram" -> "Анаграммы"
        "quiz" -> "Викторина"
        "crocodile" -> "Крокодил"
        else -> "Игра"
    }

    private fun normalizeGuess(raw: String): String =
        raw.trim().lowercase().replace('ё', 'е').replace(Regex("[^0-9a-zа-я]+"), "")

    private fun gamePool(kind: String, difficulty: String): List<Pair<String, String>> {
        val diff = normalizeDifficulty(difficulty)
        return when (kind) {
            "anagram", "crocodile" -> (GameWordBank.anagramWords[diff] ?: GameWordBank.anagramWords["средне"] ?: emptyList())
                .map { "" to it }
            else -> (GameWordBank.quizQuestions[diff] ?: GameWordBank.quizQuestions["средне"] ?: emptyList())
        }
    }

    private fun scrambleWord(word: String): String {
        val letters = word.lowercase().toMutableList()
        if (letters.size < 2) return word.uppercase()
        repeat(20) {
            letters.shuffle()
            if (letters.joinToString("") != word.lowercase()) return letters.joinToString("").uppercase()
        }
        return letters.joinToString("").uppercase()
    }

    private fun hintPattern(word: String, revealed: Set<Int>): String =
        word.uppercase().mapIndexed { index, ch -> if (index in revealed) ch else '*' }.joinToString("")

    private fun loadActiveGame(c: Connection, conversationId: UUID): ActiveGame? =
        c.queryOne(
            "select kind, prompt, answer, data::text as data, started_by, started_at from room_games where conversation_id = ?",
            conversationId,
        ) { rs ->
            val data = runCatching { appJson.parseToJsonElement(rs.getString("data")).jsonObject }.getOrNull() ?: buildJsonObject { }
            ActiveGame(
                kind = rs.getString("kind"),
                prompt = rs.getString("prompt"),
                answer = rs.getString("answer"),
                data = data,
                startedBy = rs.uuid("started_by"),
                startedAt = rs.instant("started_at"),
            )
        }

    private fun jsonInt(obj: JsonObject, key: String, fallback: Int = 0): Int =
        obj[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: fallback

    private fun jsonString(obj: JsonObject, key: String): String? =
        obj[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun jsonIntSet(obj: JsonObject, key: String): MutableSet<Int> =
        (obj[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.toIntOrNull() }?.toMutableSet() ?: mutableSetOf()

    private fun encodeMessage(message: MessageDto): JsonObject =
        appJson.encodeToJsonElement(MessageDto.serializer(), message) as JsonObject

    private fun renderRound(kind: String, difficulty: String, roundNo: Int, prompt: String, answer: String, driverName: String?): String {
        val level = difficultyTitle(difficulty)
        return when (kind) {
            "anagram" -> "🎮 $level · Анаграммы · раунд $roundNo\n\n${prompt.uppercase()}\n\n💡 Разгадайте слово! Пишите ответ в чат."
            "crocodile" -> "🐊 Крокодил · $level · раунд $roundNo\n\n🕵️ Объясняет: ${driverName ?: "Ведущий"}\n🔒 Слово отправлено ведущему в личные сообщения\n\n💡 Угадывайте слово в чате!"
            else -> "🎮 Викторина · $level · раунд $roundNo\n\n$prompt\n\n💡 Ответ — слово из ${answer.length} букв! Пишите ответ в чат."
        }
    }

    private fun postCrocodileWord(c: Connection, driverId: UUID, word: String, difficulty: String, roundNo: Int): Pair<UUID, MessageDto> {
        ensureBotProfile(c)
        val key = listOf(BOT_ID.toString(), driverId.toString()).sorted().joinToString(":")
        val conversationId = c.queryOne("select id from conversations where direct_key = ?", key) { it.uuid("id") } ?: run {
            val id = c.queryOne(
                "insert into conversations (type, created_by, direct_key) values ('direct', ?, ?) returning id",
                BOT_ID, key,
            ) { it.uuid("id") }!!
            c.exec(
                "insert into conversation_members (conversation_id, user_id, role) values (?, ?, 'owner'), (?, ?, 'member') on conflict do nothing",
                id, BOT_ID, id, driverId,
            )
            id
        }
        val msg = postBotMessageInTx(
            c, conversationId,
            "🐊 Крокодил · ${difficultyTitle(difficulty)} · раунд $roundNo\n\nВаше слово: $word\n\nОбъясните его в чате, не называя. Следующий раунд ведёт тот, кто угадает.",
        )
        return conversationId to msg
    }

    private fun beginRound(
        c: Connection,
        conversationId: UUID,
        base: ActiveGame,
        difficultyOverride: String? = null,
        driverId: UUID? = null,
        driverName: String? = null,
    ): List<GameEvent> {
        val kind = base.kind
        val difficulty = normalizeDifficulty(difficultyOverride ?: jsonString(base.data, "difficulty"))
        val data = base.data
        val used = jsonIntSet(data, "used")
        var lastIndex = jsonInt(data, "lastIndex", -1)
        val pool = gamePool(kind, difficulty)
        if (pool.isEmpty()) {
            c.exec("delete from room_games where conversation_id = ?", conversationId)
            val msg = postBotMessageInTx(c, conversationId, "⚠️ Нет данных для «${difficultyTitle(difficulty)}».")
            return listOf(GameEvent(conversationId, msg))
        }
        if (used.size >= pool.size) {
            used.clear()
            if (lastIndex in pool.indices) used.add(lastIndex)
        }
        val available = pool.indices.filter { it !in used }
        val index = available.random(Random(System.currentTimeMillis()))
        used.add(index)
        lastIndex = index
        val pair = pool[index]
        val answer = pair.second
        val display = if (kind == "anagram") scrambleWord(answer) else pair.first
        val roundNo = jsonInt(data, "roundNo", 0) + 1
        val effectiveDriverId = driverId ?: jsonString(data, "driverId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val effectiveDriverName = driverName ?: jsonString(data, "driverName") ?: "Ведущий"
        val nextData = buildJsonObject {
            put("difficulty", difficulty)
            put("roundNo", roundNo)
            put("used", buildJsonArray { used.forEach { add(JsonPrimitive(it)) } })
            put("lastIndex", lastIndex)
            put("hintCount", 0)
            put("revealed", buildJsonArray { })
            put("misses", jsonInt(data, "misses", 0))
            if (kind == "crocodile") {
                effectiveDriverId?.let { put("driverId", it.toString()) }
                put("driverName", effectiveDriverName)
            }
        }
        val prompt = when (kind) {
            "anagram" -> display
            "crocodile" -> "Объясните слово"
            else -> display
        }
        c.exec(
            "update room_games set prompt = ?, answer = ?, data = ?::jsonb, started_at = now() where conversation_id = ?",
            prompt, answer, nextData.toString(), conversationId,
        )
        val card = renderRound(kind, difficulty, roundNo, display, answer, effectiveDriverName.takeIf { kind == "crocodile" })
        val events = ArrayList<GameEvent>()
        events += GameEvent(conversationId, postBotMessageInTx(c, conversationId, card))
        if (kind == "crocodile" && effectiveDriverId != null) {
            val (directConversationId, directMessage) = postCrocodileWord(c, effectiveDriverId, answer, difficulty, roundNo)
            events += GameEvent(directConversationId, directMessage, directUserId = effectiveDriverId)
        }
        return events
    }

    private fun postLeaderboard(c: Connection, conversationId: UUID): MessageDto {
        val rows = c.query(
            """select s.kind, s.difficulty, p.username, coalesce(p.display_name, p.username) as name, s.points
               from room_game_scores s join profiles p on p.id = s.user_id
               where s.conversation_id = ? order by s.kind, s.difficulty, s.points desc, p.username""",
            conversationId,
        ) { listOf(it.getString("kind"), it.getString("difficulty"), it.getString("username"), it.getString("name"), it.getInt("points")) }
        val medals = listOf("🥇", "🥈", "🥉", "4️⃣", "5️⃣")
        val lines = ArrayList<String>()
        lines += "🏆 Таблица лидеров"
        for (kind in listOf("anagram", "quiz", "crocodile")) {
            lines += "🎮 ${gameTitle(kind)}"
            for (diff in listOf("легко", "средне", "сложно")) {
                lines += "  ${difficultyTitle(diff)}"
                val top = rows.filter { it[0] == kind && it[1] == diff }.take(5)
                if (top.isEmpty()) lines += "    Пока нет игроков 🎯"
                else top.forEachIndexed { i, r -> lines += "    ${medals.getOrElse(i) { "${i + 1}." }} ${r[3]} — ${r[4]} очк." }
            }
        }
        val combined = c.query(
            """select p.username, coalesce(p.display_name, p.username) as name, sum(s.points) as total
               from room_game_scores s join profiles p on p.id = s.user_id
               where s.conversation_id = ? group by p.username, p.display_name order by total desc, p.username limit 5""",
            conversationId,
        ) { Triple(it.getString("username"), it.getString("name"), it.getInt("total")) }
        lines += "📊 Общий рейтинг"
        if (combined.isEmpty()) lines += "  Пока нет игроков."
        else combined.forEachIndexed { i, (_, name, total) -> lines += "  ${medals.getOrElse(i) { "${i + 1}." }} $name — $total очк." }
        return postBotMessageInTx(c, conversationId, lines.joinToString("\n"))
    }

    private fun gameResult(message: MessageDto?, events: List<GameEvent>, correct: Boolean? = null, ignored: Boolean? = null): JsonObject = buildJsonObject {
        val main = events.filter { it.directUserId == null }.map { it.message }.ifEmpty { listOfNotNull(message) }
        if (main.isNotEmpty()) {
            put("message", encodeMessage(main.first()))
            put("messages", buildJsonArray { main.forEach { add(encodeMessage(it)) } })
        }
        val direct = events.firstOrNull { it.directUserId != null }
        if (direct != null) {
            put("directMessage", encodeMessage(direct.message))
            put("directUserId", direct.directUserId.toString())
        }
        correct?.let { put("correct", it) }
        ignored?.let { put("ignored", it) }
    }

    fun gameState(conversationId: UUID, userId: UUID): JsonObject = db.readOnly { c ->
        requireMember(c, conversationId, userId)
        val game = loadActiveGame(c, conversationId)
        val scores = c.query(
            """select p.username, coalesce(p.display_name, p.username) as name, sum(s.points) as total from room_game_scores s join profiles p on p.id = s.user_id
               where s.conversation_id = ? group by p.username, p.display_name order by total desc, p.username limit 10""", conversationId,
        ) { Triple(it.getString("username"), it.getString("name"), it.getInt("total")) }
        buildJsonObject {
            put("active", game != null)
            game?.let { g ->
                put("kind", g.kind)
                put("difficulty", jsonString(g.data, "difficulty") ?: "средне")
                put("roundNo", jsonInt(g.data, "roundNo", 1))
                put("prompt", if (g.kind == "crocodile") "Крокодил" else g.prompt)
            }
            put("scores", buildJsonArray { scores.forEach { (u, n, p) -> add(buildJsonObject { put("username", u); put("name", n); put("points", p) }) } })
        }
    }

    fun startGame(conversationId: UUID, userId: UUID, kindRaw: String, difficultyRaw: String? = null): JsonObject = db.tx { c ->
        requireFeature(c, conversationId, userId, "games")
        val kind = kindRaw.lowercase()
        if (kind !in setOf("anagram", "quiz", "crocodile")) throw ServiceException(400, "Неизвестная игра")
        val difficulty = normalizeDifficulty(difficultyRaw)
        val driverName = if (kind == "crocodile") {
            c.queryOne("select coalesce(display_name, username) as n from profiles where id = ?", userId) { it.getString("n") } ?: "Ведущий"
        } else null
        val initialData = buildJsonObject {
            put("difficulty", difficulty)
            put("roundNo", 0)
            put("used", buildJsonArray { })
            put("lastIndex", -1)
            put("hintCount", 0)
            put("revealed", buildJsonArray { })
            put("misses", 0)
            if (kind == "crocodile") {
                put("driverId", userId.toString())
                put("driverName", driverName ?: "Ведущий")
            }
        }
        c.exec("delete from room_games where conversation_id = ?", conversationId)
        c.exec(
            "insert into room_games (conversation_id, kind, prompt, answer, data, started_by, started_at) values (?, ?, '', '', ?::jsonb, ?, now())",
            conversationId, kind, initialData.toString(), userId,
        )
        val base = ActiveGame(kind, "", "", initialData, userId, Instant.now())
        val events = beginRound(c, conversationId, base, difficulty, userId, driverName)
        val result = gameResult(null, events)
        buildJsonObject {
            result.forEach { (k, v) -> put(k, v) }
            put("state", gameStateInTx(c, conversationId, userId))
        }
    }

    fun gameAction(conversationId: UUID, userId: UUID, action: String, text: String): JsonObject = db.tx { c ->
        requireFeature(c, conversationId, userId, "games")
        when (action.lowercase()) {
            "stop" -> {
                val existed = loadActiveGame(c, conversationId) != null
                c.exec("delete from room_games where conversation_id = ?", conversationId)
                val msg = postBotMessageInTx(c, conversationId, if (existed) "⏹ Игра остановлена." else "ℹ️ В этом чате нет запущенной игры.")
                val result = gameResult(msg, listOf(GameEvent(conversationId, msg)))
                buildJsonObject { result.forEach { (k, v) -> put(k, v) }; put("state", gameStateInTx(c, conversationId, userId)) }
            }
            "guess" -> {
                val rawCommand = text.trim().lowercase().replace("ё", "е").removePrefix("!").trim()
                val game = loadActiveGame(c, conversationId)
                if (rawCommand == "лидеры") {
                    val msg = postLeaderboard(c, conversationId)
                    val result = gameResult(msg, listOf(GameEvent(conversationId, msg)))
                    return@tx buildJsonObject { result.forEach { (k, v) -> put(k, v) }; put("state", gameStateInTx(c, conversationId, userId)) }
                }
                if (rawCommand == "стоп") {
                    c.exec("delete from room_games where conversation_id = ?", conversationId)
                    val msg = postBotMessageInTx(c, conversationId, if (game != null) "⏹ Игра остановлена." else "ℹ️ В этом чате нет запущенной игры.")
                    val result = gameResult(msg, listOf(GameEvent(conversationId, msg)))
                    return@tx buildJsonObject { result.forEach { (k, v) -> put(k, v) }; put("state", gameStateInTx(c, conversationId, userId)) }
                }
                if (game == null) return@tx buildJsonObject { put("ignored", true); put("state", gameStateInTx(c, conversationId, userId)) }
                val difficulty = normalizeDifficulty(jsonString(game.data, "difficulty"))
                if (rawCommand == "слово") {
                    val driverName = jsonString(game.data, "driverName")
                    val msg = postBotMessageInTx(c, conversationId, renderRound(game.kind, difficulty, jsonInt(game.data, "roundNo", 1), game.prompt, game.answer, driverName))
                    val result = gameResult(msg, listOf(GameEvent(conversationId, msg)))
                    return@tx buildJsonObject { result.forEach { (k, v) -> put(k, v) }; put("state", gameStateInTx(c, conversationId, userId)) }
                }
                val guess = normalizeGuess(text)
                if (guess.isEmpty()) return@tx buildJsonObject { put("ignored", true); put("state", gameStateInTx(c, conversationId, userId)) }
                val expected = normalizeGuess(game.answer)
                val driverId = jsonString(game.data, "driverId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (game.kind == "crocodile" && driverId == userId) {
                    if (guess == expected) {
                        val msg = postBotMessageInTx(c, conversationId, "🕵️ Вы ведущий этого раунда — ваше слово угадывают другие. Объясните его словами 😉")
                        val result = gameResult(msg, listOf(GameEvent(conversationId, msg)), correct = false)
                        return@tx buildJsonObject { result.forEach { (k, v) -> put(k, v) }; put("state", gameStateInTx(c, conversationId, userId)) }
                    }
                    return@tx buildJsonObject { put("ignored", true); put("state", gameStateInTx(c, conversationId, userId)) }
                }
                if (guess != expected) {
                    return@tx buildJsonObject { put("correct", false); put("ignored", true); put("state", gameStateInTx(c, conversationId, userId)) }
                }
                c.exec(
                    """insert into room_game_scores (conversation_id, kind, difficulty, user_id, points) values (?, ?, ?, ?, 1)
                       on conflict (conversation_id, kind, difficulty, user_id) do update set points = room_game_scores.points + 1""",
                    conversationId, game.kind, difficulty, userId,
                )
                val winnerName = c.queryOne("select coalesce(display_name, username) as n from profiles where id = ?", userId) { it.getString("n") } ?: "Игрок"
                val pointMsg = postBotMessageInTx(c, conversationId, "✅ $winnerName +1 очко")
                c.exec("update room_games set data = jsonb_set(data, '{misses}', '0') where conversation_id = ?", conversationId)
                val refreshed = loadActiveGame(c, conversationId)!!
                val nextEvents = beginRound(
                    c, conversationId, refreshed, difficulty,
                    driverId = if (game.kind == "crocodile") userId else null,
                    driverName = if (game.kind == "crocodile") winnerName else null,
                )
                val events = listOf(GameEvent(conversationId, pointMsg)) + nextEvents
                val result = gameResult(pointMsg, events, correct = true)
                buildJsonObject { result.forEach { (k, v) -> put(k, v) }; put("state", gameStateInTx(c, conversationId, userId)) }
            }
            else -> throw ServiceException(400, "Неизвестное действие игры")
        }
    }

    /** Periodic game tick: posts hints, reveals timed-out rounds and starts the next round. */
    fun advanceGames(): List<GameEvent> = db.tx { c ->
        val ids = c.query("select conversation_id from room_games") { it.uuid("conversation_id") }
        val result = ArrayList<GameEvent>()
        for (conversationId in ids) {
            val game = loadActiveGame(c, conversationId) ?: continue
            val difficulty = normalizeDifficulty(jsonString(game.data, "difficulty"))
            val elapsed = java.time.Duration.between(game.startedAt, Instant.now()).seconds
            if (game.kind == "crocodile") {
                if (elapsed >= 180) {
                    val misses = jsonInt(game.data, "misses", 0) + 1
                    if (misses >= 5) {
                        c.exec("delete from room_games where conversation_id = ?", conversationId)
                        val msg = postBotMessageInTx(c, conversationId, "⏹ Крокодил остановлена. Никто не угадал 5 слов подряд.\nЧтобы сыграть снова — запустите игру из меню помощника.")
                        result += GameEvent(conversationId, msg)
                    } else {
                        val reveal = postBotMessageInTx(c, conversationId, "⏰ Время вышло\n✅ Слово было: ${game.answer}")
                        result += GameEvent(conversationId, reveal)
                        c.exec("update room_games set data = jsonb_set(data, '{misses}', ?::jsonb) where conversation_id = ?", misses.toString(), conversationId)
                        val refreshed = loadActiveGame(c, conversationId)!!
                        result += beginRound(c, conversationId, refreshed, difficulty)
                    }
                }
            } else {
                val hints = jsonInt(game.data, "hintCount", 0)
                if (hints < 3 && elapsed >= (hints + 1L) * 60L) {
                    val revealed = jsonIntSet(game.data, "revealed")
                    val available = game.answer.indices.filter { it !in revealed }
                    if (available.isNotEmpty()) revealed.add(available.random(Random(System.currentTimeMillis())))
                    val hintNo = hints + 1
                    val data = buildJsonObject {
                        game.data.forEach { (k, v) -> put(k, v) }
                        put("hintCount", hintNo)
                        put("revealed", buildJsonArray { revealed.forEach { add(JsonPrimitive(it)) } })
                    }
                    c.exec("update room_games set data = ?::jsonb where conversation_id = ?", data.toString(), conversationId)
                    val msg = postBotMessageInTx(c, conversationId, "💡 Подсказка $hintNo/3: ${hintPattern(game.answer, revealed)}")
                    result += GameEvent(conversationId, msg)
                } else if (hints >= 3 && elapsed >= 240) {
                    val misses = jsonInt(game.data, "misses", 0) + 1
                    if (misses >= 5) {
                        c.exec("delete from room_games where conversation_id = ?", conversationId)
                        val msg = postBotMessageInTx(c, conversationId, "⏹ ${gameTitle(game.kind)} остановлена. Никто не угадал 5 слов подряд.\nЧтобы сыграть снова — запустите игру из меню помощника.")
                        result += GameEvent(conversationId, msg)
                    } else {
                        val reveal = postBotMessageInTx(c, conversationId, "😔 Никто не угадал\n✅ Ответ: ${game.answer}")
                        result += GameEvent(conversationId, reveal)
                        c.exec("update room_games set data = jsonb_set(data, '{misses}', ?::jsonb) where conversation_id = ?", misses.toString(), conversationId)
                        val refreshed = loadActiveGame(c, conversationId)!!
                        result += beginRound(c, conversationId, refreshed, difficulty)
                    }
                }
            }
        }
        result
    }

    private fun isGameStarter(c: Connection, conversationId: UUID, userId: UUID): Boolean =
        c.queryOne("select started_by from room_games where conversation_id = ?", conversationId) { it.uuid("started_by") } == userId

    private fun gameStateInTx(c: Connection, conversationId: UUID, userId: UUID): JsonObject {
        val game = loadActiveGame(c, conversationId)
        val scores = c.query(
            """select p.username, coalesce(p.display_name, p.username) as name, sum(s.points) as total from room_game_scores s join profiles p on p.id = s.user_id
               where s.conversation_id = ? group by p.username, p.display_name order by total desc, p.username limit 10""", conversationId,
        ) { Triple(it.getString("username"), it.getString("name"), it.getInt("total")) }
        return buildJsonObject {
            put("active", game != null)
            game?.let { g ->
                put("kind", g.kind)
                put("difficulty", jsonString(g.data, "difficulty") ?: "средне")
                put("roundNo", jsonInt(g.data, "roundNo", 1))
            }
            put("scores", buildJsonArray { scores.forEach { (u, n, p) -> add(buildJsonObject { put("username", u); put("name", n); put("points", p) }) } })
        }
    }

    // ---- secret santa ----
    fun santaState(conversationId: UUID, userId: UUID): JsonObject = db.readOnly { c ->
        requireMember(c, conversationId, userId)
        santaStateInTx(c, conversationId, userId)
    }

    private fun santaStateInTx(c: Connection, conversationId: UUID, userId: UUID): JsonObject {
        val parts = c.query(
            """select p.id, p.username, coalesce(p.display_name, p.username) as name, s.wish, s.assigned_to
               from santa_participants s join profiles p on p.id = s.user_id where s.conversation_id = ? order by p.username""", conversationId,
        ) { rs -> listOf(rs.uuid("id"), rs.getString("username"), rs.getString("name"), rs.getString("wish"), rs.uuidOrNull("assigned_to")) }
        val drawn = parts.any { it[4] != null }
        val my = parts.firstOrNull { it[0] == userId }
        val recipientId = my?.get(4) as? UUID
        val recipient = recipientId?.let { rid -> parts.firstOrNull { it[0] == rid } }
        return buildJsonObject {
            put("participants", buildJsonArray { parts.forEach { p -> add(buildJsonObject { put("userId", (p[0] as UUID).toString()); put("username", p[1] as String); put("name", p[2] as String) }) } })
            put("joined", my != null)
            put("myWish", (my?.get(3) as? String) ?: "")
            put("drawn", drawn)
            if (recipient != null) put("recipient", buildJsonObject { put("userId", (recipient[0] as UUID).toString()); put("username", recipient[1] as String); put("name", recipient[2] as String); put("wish", recipient[3] as String) })
        }
    }

    fun santaAction(conversationId: UUID, userId: UUID, action: String, wish: String?): JsonObject = db.tx { c ->
        val access = requireFeature(c, conversationId, userId, "secretSanta")
        when (action.lowercase()) {
            "join", "wish" -> {
                val existing = c.queryOne("select wish from santa_participants where conversation_id = ? and user_id = ?", conversationId, userId) { it.getString("wish") }
                val finalWish = (wish ?: existing ?: "").trim().take(300)
                c.exec("insert into santa_participants (conversation_id, user_id, wish, updated_at) values (?, ?, ?, now()) on conflict (conversation_id, user_id) do update set wish = excluded.wish, updated_at = now()", conversationId, userId, finalWish)
                val msg = postBotMessageInTx(c, conversationId, if (existing == null) "🎅 Тайный Санта: новый участник! Не забудьте указать пожелание." else "🎅 Пожелание для Тайного Санты обновлено.")
                buildJsonObject { put("message", appJson.encodeToJsonElement(MessageDto.serializer(), msg)); put("state", santaStateInTx(c, conversationId, userId)) }
            }
            "leave" -> {
                if (c.queryOne("select 1 as x from santa_participants where conversation_id = ? and user_id = ? and assigned_to is not null", conversationId, userId) { true } == true) {
                    throw ServiceException(400, "Жеребьёвка уже проведена")
                }
                c.exec("delete from santa_participants where conversation_id = ? and user_id = ?", conversationId, userId)
                buildJsonObject { put("state", santaStateInTx(c, conversationId, userId)) }
            }
            "draw" -> {
                if (access.role !in setOf("owner", "admin")) throw ServiceException(403, "Жеребьёвку проводит создатель или помощник")
                val ids = c.query("select user_id from santa_participants where conversation_id = ?", conversationId) { it.uuid("user_id") }
                if (ids.size < 3) throw ServiceException(400, "Для жеребьёвки нужно минимум 3 участника")
                if (ids.any { c.queryOne("select 1 as x from santa_participants where conversation_id = ? and user_id = ? and assigned_to is not null", conversationId, it) { true } == true }) {
                    throw ServiceException(400, "Жеребьёвка уже проведена")
                }
                var shuffled: List<UUID>
                do { shuffled = ids.shuffled(Random(System.currentTimeMillis())) } while (shuffled.indices.any { ids[it] == shuffled[it] })
                ids.forEachIndexed { i, giver -> c.exec("update santa_participants set assigned_to = ?, updated_at = now() where conversation_id = ? and user_id = ?", shuffled[i], conversationId, giver) }
                val msg = postBotMessageInTx(c, conversationId, "🎅 Жеребьёвка Тайного Санты завершена! Загляните в «Помощник комнаты», чтобы узнать своего подопечного.")
                buildJsonObject { put("message", appJson.encodeToJsonElement(MessageDto.serializer(), msg)); put("state", santaStateInTx(c, conversationId, userId)) }
            }
            else -> throw ServiceException(400, "Неизвестное действие Тайного Санты")
        }
    }

    // ---- captcha ----
    fun captchaStatus(conversationId: UUID, userId: UUID): JsonObject = db.tx { c ->
        val access = requireMember(c, conversationId, userId)
        val features = featuresOf(c, conversationId)
        val exempt = access.role in setOf("owner", "admin")
        if (!features.captcha || exempt) return@tx buildJsonObject { put("required", false); put("enabled", features.captcha) }
        val row = c.queryOne("select challenge, solved_at from room_captcha where conversation_id = ? and user_id = ?", conversationId, userId) { it.getString("challenge") to it.instantOrNull("solved_at") }
        if (row != null && row.second != null) return@tx buildJsonObject { put("required", false); put("enabled", true); put("solved", true) }
        val challenge = row?.first ?: run {
            val a = Random.nextInt(2, 12); val b = Random.nextInt(2, 12)
            val text = "$a + $b"; val answer = (a + b).toString()
            c.exec("insert into room_captcha (conversation_id, user_id, challenge, answer) values (?, ?, ?, ?)", conversationId, userId, text, answer)
            text
        }
        buildJsonObject { put("required", true); put("enabled", true); put("solved", false); put("challenge", challenge) }
    }

    fun solveCaptcha(conversationId: UUID, userId: UUID, answer: String): JsonObject = db.tx { c ->
        requireMember(c, conversationId, userId)
        val row = c.queryOne("select answer from room_captcha where conversation_id = ? and user_id = ?", conversationId, userId) { it.getString("answer") }
            ?: throw ServiceException(400, "Капча не требуется")
        if (row.trim() != answer.trim()) throw ServiceException(400, "Неверный ответ на капчу", "CAPTCHA_INVALID")
        c.exec("update room_captcha set solved_at = now() where conversation_id = ? and user_id = ?", conversationId, userId)
        buildJsonObject { put("success", true) }
    }

    /** Throws 403 CAPTCHA_REQUIRED when a room requires captcha and this member has not solved it. */
    fun requireCaptchaSolved(conversationId: UUID, userId: UUID) {
        db.readOnly { c ->
            val access = membership(c, conversationId, userId) ?: return@readOnly
            val features = featuresOf(c, conversationId)
            if (!features.captcha || access.role in setOf("owner", "admin")) return@readOnly
            val solved = c.queryOne("select solved_at from room_captcha where conversation_id = ? and user_id = ?", conversationId, userId) { it.instantOrNull("solved_at") }
            if (solved == null) throw ServiceException(403, "Подтвердите, что вы не робот, чтобы писать в этот чат", "CAPTCHA_REQUIRED")
        }
    }

    // ---- birthday job ----
    /** Posts birthday greetings into every group chat where the room feature and user privacy allow it. */
    fun processBirthdaysToday(): List<Pair<UUID, MessageDto>> {
        val today = LocalDate.now(ZoneOffset.UTC)
        val mmdd = "%02d.%02d".format(today.dayOfMonth, today.monthValue)
        return db.tx { c ->
            val users = c.query(
                """select p.id from profiles p where p.deleted_at is null
                   and p.settings->>'birthday' = ?
                   and coalesce((p.settings->>'birthdayGreetings')::boolean, true) = true""", mmdd,
            ) { it.uuid("id") }
            val result = ArrayList<Pair<UUID, MessageDto>>()
            for (uid in users) {
                val rooms = c.query(
                    """select c.id from conversations c join conversation_members cm on cm.conversation_id = c.id
                       where cm.user_id = ? and cm.left_at is null and c.deleted_at is null
                       and c.type in ('group', 'private') and coalesce(c.is_favorites, false) = false
                       and coalesce((c.features->>'birthdays')::boolean, true) = true""", uid,
                ) { it.uuid("id") }
                for (roomId in rooms) {
                    val inserted = c.exec("insert into bot_birthday_greetings (user_id, conversation_id, greeted_on) values (?, ?, ?::date) on conflict do nothing", uid, roomId, today.toString())
                    if (inserted == 0) continue
                    val name = c.queryOne("select coalesce(display_name, username) as n from profiles where id = ?", uid) { it.getString("n") } ?: "Именинник"
                    val msg = postBotMessageInTx(c, roomId, "🎂 Сегодня день рождения у $name! Поздравляем и желаем всего самого доброго 🎉")
                    result.add(roomId to msg)
                }
            }
            result
        }
    }

    fun checkBirthdaysOnProfileUpdate(userId: UUID) {
        // Placeholder hook: applicable greetings are posted by the periodic job in Application.
    }

    fun postBotMessage(conversationId: UUID, content: String): MessageDto = db.tx { c -> postBotMessageInTx(c, conversationId, content) }

    suspend fun postHoroscopeToRoom(conversationId: UUID, userId: UUID): MessageDto {
        db.tx { c -> requireFeature(c, conversationId, userId, "horoscope") }
        val (sign, birthdayInfo) = resolveHoroscopeSign(userId, null)
        val forecast = horoscopeProvider.getForecast(sign)
        val report = HoroscopeProvider.buildReport(sign, forecast, birthdayInfo.first, birthdayInfo.second)
        val text = report["text"] as? String ?: ""
        return db.tx { c -> postBotMessageInTx(c, conversationId, text) }
    }

    private fun postBotMessageInTx(c: Connection, conversationId: UUID, content: String): MessageDto {
        ensureBotProfile(c)
        val metadata = buildJsonObject { put("bot", true) }
        val fedThread = c.queryOne(
            "select thread_id from federated_conversations where id = ? and deleted_at is null",
            conversationId,
        ) { it.uuid("thread_id") }
        if (fedThread != null) {
            val now = Instant.now()
            val projections = c.query(
                "select id from federated_conversations where thread_id = ? and conversation_type = 'group' and deleted_at is null",
                fedThread,
            ) { it.uuid("id") }
            var selectedId: UUID? = null
            for (projectionId in projections) {
                val id = UUID.randomUUID()
                c.exec(
                    """insert into federated_messages
                       (id, thread_id, owner_user_id, client_id, sender_id, sender_username, sender_display_name, sender_avatar_url, content, type, metadata, attachments, created_at)
                       values (?, ?, (select owner_user_id from federated_conversations where id = ?), null, ?, ?, ?, null, ?, 'text', ?::jsonb, '[]'::jsonb, ?)""",
                    id, fedThread, projectionId, BOT_ID.toString(), BOT_USERNAME, BOT_NAME, content, metadata.toString(), now,
                )
                c.exec("update federated_conversations set last_message_at = ?, updated_at = ? where id = ?", now, now, projectionId)
                if (projectionId == conversationId) selectedId = id
            }
            val myId = selectedId ?: UUID.randomUUID()
            return MessageDto(
                id = myId.toString(), conversationId = conversationId.toString(), senderId = BOT_ID.toString(),
                senderUsername = BOT_USERNAME, senderDisplayName = BOT_NAME, content = content, type = "text", createdAt = now.toString(),
            )
        }
        val id = c.queryOne(
            "insert into messages (conversation_id, sender_id, content, type, metadata) values (?, ?, ?, 'text', ?::jsonb) returning id",
            conversationId, BOT_ID, content, metadata.toString(),
        ) { it.uuid("id") }!!
        c.exec("update conversations set last_message_at = now(), updated_at = now() where id = ?", conversationId)
        return messages.loadMessage(c, id, null)!!
    }

    private fun ensureBotProfile(c: Connection) {
        runCatching { c.exec("insert into auth.users (id, email) values (?, ?) on conflict (id) do nothing", BOT_ID, "bot@convert.local") }
        c.exec(
            """insert into profiles (id, email, username, display_name, role, is_bot) values (?, ?, ?, ?, 'user', true)
               on conflict (id) do update set deleted_at = null, is_bot = true""",
            BOT_ID, "bot@convert.local", BOT_USERNAME, BOT_NAME,
        )
    }

    // ---- helpers ----
    private fun featuresOf(c: Connection, conversationId: UUID): RoomFeatures {
        val local = c.queryOne("select features::text as features from conversations where id = ?", conversationId) { rs ->
            runCatching { appJson.decodeFromString(RoomFeatures.serializer(), rs.getString("features") ?: "{}") }.getOrNull() ?: RoomFeatures()
        }
        if (local != null) return local
        return c.queryOne("select features::text as features from federated_conversations where id = ? and deleted_at is null", conversationId) { rs ->
            runCatching { appJson.decodeFromString(RoomFeatures.serializer(), rs.getString("features") ?: "{}") }.getOrNull() ?: RoomFeatures()
        } ?: RoomFeatures()
    }

    private fun membership(c: Connection, conversationId: UUID, userId: UUID): Access? {
        val local = c.queryOne(
            """select cm.role, cm.muted, cm.last_read_at, cm.is_favorites, cm.last_read_message_id, c.type from conversation_members cm
               join conversations c on c.id = cm.conversation_id
               where cm.conversation_id = ? and cm.user_id = ? and cm.left_at is null and c.deleted_at is null""",
            conversationId, userId,
        ) { Access(conversationId, it.getString("type"), it.getString("role"), it.getBoolean("muted"), it.instantOrNull("last_read_at"), it.getBoolean("is_favorites"), it.uuidOrNull("last_read_message_id")) }
        if (local != null) return local
        // Federated group projections live in federated_conversations; membership and role come from members_json.
        val membersJson = c.queryOne(
            "select members_json::text as members from federated_conversations where id = ? and owner_user_id = ? and deleted_at is null",
            conversationId, userId,
        ) { it.getString("members") } ?: return null
        val members = runCatching { appJson.parseToJsonElement(membersJson) as? JsonArray }.getOrNull() ?: return null
        val member = members.firstOrNull { (it as? JsonObject)?.get("userId")?.jsonPrimitive?.contentOrNull == userId.toString() } as? JsonObject ?: return null
        val role = member["role"]?.jsonPrimitive?.contentOrNull ?: "member"
        return Access(conversationId, "group", role, false, null, false, null)
    }

    private fun requireMember(c: Connection, conversationId: UUID, userId: UUID): Access =
        membership(c, conversationId, userId) ?: throw ServiceException(403, "Вы не участник этого чата")

    private fun requireFeature(c: Connection, conversationId: UUID, userId: UUID, feature: String): Access {
        val access = requireMember(c, conversationId, userId)
        val f = featuresOf(c, conversationId)
        val enabled = when (feature) {
            "games" -> f.games; "pets" -> f.pets; "birthdays" -> f.birthdays; "captcha" -> f.captcha; "horoscope" -> f.horoscope; "secretSanta" -> f.secretSanta; else -> false
        }
        if (!enabled) throw ServiceException(403, "Эта опция выключена в настройках комнаты", "FEATURE_DISABLED")
        return access
    }
}
