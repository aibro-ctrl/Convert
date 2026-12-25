package chat.convert.backend.repo

import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.random.Random

/** Real daily horoscope provider ported from /bot/horoscope.py (ignio XML + 1001goroskop + mail.ru fallback). */
class HoroscopeProvider(private val db: Db) {
    data class Sign(val key: String, val title: String, val emoji: String)

    data class Block(val text: String, val success: List<String> = emptyList(), val avoid: List<String> = emptyList())

    data class Forecast(
        val general: String,
        val business: String,
        val love: String,
        val success: List<String>,
        val avoid: List<String>,
        val sourceDate: String,
        val stale: Boolean,
        val fallback: Boolean,
    )

    data class CacheRow(
        val sign: String, val day: String, val fetchedDay: String, val sourceDate: String,
        val general: String, val business: String, val love: String,
        val success: List<String>, val avoid: List<String>, val stale: Boolean,
    )

    companion object {
        val SIGNS = listOf(
            Sign("aries", "Овен", "♈"), Sign("taurus", "Телец", "♉"), Sign("gemini", "Близнецы", "♊"),
            Sign("cancer", "Рак", "♋"), Sign("leo", "Лев", "♌"), Sign("virgo", "Дева", "♍"),
            Sign("libra", "Весы", "♎"), Sign("scorpio", "Скорпион", "♏"), Sign("sagittarius", "Стрелец", "♐"),
            Sign("capricorn", "Козерог", "♑"), Sign("aquarius", "Водолей", "♒"), Sign("pisces", "Рыбы", "♓"),
        )
        private val byTitle = SIGNS.associateBy { it.title.lowercase() }
        private val byKey = SIGNS.associateBy { it.key }
        private val aliases = mapOf(
            "овен" to "aries", "овны" to "aries", "баран" to "aries", "бараны" to "aries",
            "телец" to "taurus", "тельца" to "taurus", "бык" to "taurus",
            "близнец" to "gemini", "близнецы" to "gemini", "близняшки" to "gemini",
            "рак" to "cancer", "рака" to "cancer", "раки" to "cancer", "раком" to "cancer",
            "лев" to "leo", "льва" to "leo", "львы" to "leo", "львом" to "leo",
            "дева" to "virgo", "девы" to "virgo", "девой" to "virgo",
            "весы" to "libra", "весов" to "libra", "весами" to "libra",
            "скорпион" to "scorpio", "скорпиона" to "scorpio", "скорпионы" to "scorpio",
            "стрелец" to "sagittarius", "стрельца" to "sagittarius", "стрельцы" to "sagittarius",
            "козерог" to "capricorn", "козерога" to "capricorn", "козероги" to "capricorn",
            "водолей" to "aquarius", "водолея" to "aquarius", "водолеи" to "aquarius",
            "рыбы" to "pisces", "рыб" to "pisces", "рыба" to "pisces",
            "aries" to "aries", "taurus" to "taurus", "gemini" to "gemini", "cancer" to "cancer",
            "leo" to "leo", "virgo" to "virgo", "libra" to "libra", "scorpio" to "scorpio",
            "sagittarius" to "sagittarius", "capricorn" to "capricorn", "aquarius" to "aquarius", "pisces" to "pisces",
        )

        private const val SOURCE_XML = "https://ignio.com/r/export/utf/xml/daily/com.xml"
        private const val SOURCE_1001 = "https://1001goroskop.ru/?znak={sign}"
        private const val SOURCE_MAIL = "https://horo.mail.ru/prediction/{sign}/today/"
        private const val MAX_SOURCE_WORDS = 90
        private const val MAX_SUMMARY_WORDS = 45
        private const val MAX_BLOCK_WORDS = 45
        private const val MAX_AGE_DAYS = 3

        private val successPrefixes = listOf("Что сегодня принесет", "Что принесет", "В чем сегодня")
        private val avoidPrefixes = listOf("За что сегодня", "От чего", "Чего избегать")
        private val stopMarkers = listOf("Д. и Н. Зима", "Календарь-гороскоп", "Все гороскопы на сегодня", "Содержание")

        private val generalLines = listOf(
            "День просит спокойного темпа: сначала дела, потом эмоции.",
            "Хороший момент, чтобы разобраться с тем, что давно откладывалось.",
            "Не принимайте решения на волне первого впечатления — оно сегодня обманчиво.",
            "Ваша сила сегодня — в ясности: чем проще формулировка, тем больше пользы.",
            "Люди вокруг настроены доброжелательно — не бойтесь обратиться за помощью.",
            "День подходит для порядка в делах и в мыслях.",
            "Не пытайтесь успеть всё: выберите одно главное и доведите до конца.",
            "Новая информация придёт вовремя — слушайте внимательнее.",
            "Сегодня лучше не спорить, а наблюдать: картина сложится сама.",
            "Маленький шаг вперёд сегодня важнее большого плана на завтра.",
        )
        private val financeLines = listOf(
            "Не спешите с крупными покупками — сегодня важнее перепроверить цифры.",
            "Деньги придут через людей: не откажите в помощи, вернётся с лихвой.",
            "Хороший момент закрыть старый долг или вернуть одолженное.",
            "Мелкие траты съедят больше, чем кажется. Сохраняйте чеки.",
            "Будет повод потратиться на себя — разрешите, но в рамках.",
            "Не одалживайте до конца месяца: вернуть будет труднее, чем кажется.",
            "Возможен неожиданный доход — не тратьте его в тот же день.",
            "Крупные денежные решения лучше отложить на завтра.",
            "Бюджет сойдётся, если не поддаться импульсу до обеда.",
            "Вложение в обучение сегодня окупится быстрее обычного.",
        )
        private val loveLines = listOf(
            "Разговор, который вы откладывали, пройдёт легче, чем ожидаете.",
            "Небольшой жест внимания сегодня стоит больше любых слов.",
            "Ревность беспочвенна — не ищите проблему там, где её нет.",
            "Хороший день для свидания, даже если оно спонтанное.",
            "Скажите вслух то, что давно держите в себе: вас услышат.",
            "Не решайте за другого, что он чувствует. Просто спросите.",
            "Старое знакомство может напомнить о себе неожиданно.",
            "Уступите в мелочи — выиграете в главном.",
            "Ваша искренность сегодня особенно притягательна.",
            "Дайте близкому человеку паузу, и он вернётся сам.",
        )
        private val moods = listOf("🙂 спокойный", "😃 бодрый", "😌 созерцательный", "🤔 вдумчивый", "🔥 энергичный")

        fun resolveSign(raw: String?, birthday: String?): Sign? {
            if (!raw.isNullOrBlank()) {
                val normalized = raw.trim().lowercase().replace("ё", "е")
                byTitle[normalized]?.let { return it }
                val compact = normalized.replace(Regex("[\\s.,!?]+"), "")
                aliases[compact]?.let { key -> byKey[key]?.let { return it } }
                Regex("[а-яa-z]+").findAll(normalized).forEach { match ->
                    aliases[match.value]?.let { key -> byKey[key]?.let { return it } }
                }
                return null
            }
            return signFromBirthday(birthday)
        }

        fun signFromBirthday(birthday: String?): Sign? {
            val m = Regex("^(\\d{1,2})[.\\-/](\\d{1,2})(?:[.\\-/]\\d{2,4})?$").matchEntire(birthday?.trim().orEmpty()) ?: return null
            val day = m.groupValues[1].toInt(); val month = m.groupValues[2].toInt()
            runCatching { LocalDate.of(2000, month, day) }.getOrNull() ?: return null
            val boundaries = listOf(
                Triple(1, 20, "aquarius"), Triple(2, 19, "pisces"), Triple(3, 21, "aries"),
                Triple(4, 20, "taurus"), Triple(5, 21, "gemini"), Triple(6, 21, "cancer"),
                Triple(7, 23, "leo"), Triple(8, 23, "virgo"), Triple(9, 23, "libra"),
                Triple(10, 23, "scorpio"), Triple(11, 22, "sagittarius"), Triple(12, 22, "capricorn"),
            )
            var found = "capricorn"
            for ((bm, bd, key) in boundaries) {
                if (month > bm || (month == bm && day >= bd)) found = key
            }
            return byKey[found]
        }

        private fun todayKey(): String = LocalDate.now(ZoneOffset.UTC).toString()
        private fun todayDisplay(): String = LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))

        private fun normalizeText(text: String): String = text.replace(Regex("\\s+"), " ").trim()

        private fun cutSentences(text: String, maxWords: Int): String {
            val value = normalizeText(text)
            if (value.isEmpty()) return ""
            val sentences = value.split(Regex("(?<=[.!?…])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
            if (sentences.isEmpty()) return value
            val picked = ArrayList<String>()
            var total = 0
            for (sentence in sentences) {
                val words = sentence.split(Regex("\\s+")).size
                if (picked.isNotEmpty() && total + words > maxWords) break
                picked.add(sentence)
                total += words
            }
            return picked.joinToString(" ").trim()
        }

        private fun htmlUnescape(value: String): String {
            var text = value
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
                .replace("&laquo;", "«").replace("&raquo;", "»").replace("&mdash;", "—").replace("&ndash;", "–")
                .replace("&hellip;", "…").replace("&ldquo;", "“").replace("&rdquo;", "”")
                .replace("&lsquo;", "‘").replace("&rsquo;", "’").replace("&bdquo;", "„").replace("&copy;", "©")
            text = Regex("&#(\\d+);").replace(text) { m -> runCatching { m.groupValues[1].toInt().toChar().toString() }.getOrDefault(m.value) }
            text = Regex("&#x([0-9a-fA-F]+);").replace(text) { m -> runCatching { m.groupValues[1].toInt(16).toChar().toString() }.getOrDefault(m.value) }
            return text
        }

        private fun htmlToLines(raw: String): List<String> {
            var text = raw.replace(Regex("(?is)<script.*?</script>"), "").replace(Regex("(?is)<style.*?</style>"), "")
            text = text.replace(Regex("(?i)<br\\s*/?>"), "\n").replace(Regex("(?i)</(p|div|li|h[1-6])>"), "\n")
            text = htmlUnescape(text.replace(Regex("<[^>]+>"), "\n"))
            return text.split('\n').map { normalizeText(it) }.filter { it.isNotEmpty() }
        }

        private fun stripStop(lines: List<String>): List<String> {
            val result = ArrayList<String>()
            for (line in lines) {
                if (stopMarkers.any { line.startsWith(it) }) break
                result.add(line)
            }
            return result
        }

        private fun httpGet(url: String, timeoutMs: Int = 8000): ByteArray? = runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            conn.setRequestProperty("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.5")
            conn.setRequestProperty("Connection", "close")
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()

        private fun decodeHtml(bytes: ByteArray): String {
            val utf = String(bytes, Charsets.UTF_8)
            val head = utf.take(2500).lowercase()
            val cp1251 = head.contains("windows-1251") || head.contains("cp1251") || head.contains("charset=windows-1251")
            return if (cp1251) String(bytes, Charset.forName("windows-1251")) else if (utf.contains('\uFFFD')) String(bytes, Charset.forName("windows-1251")) else utf
        }

        private fun fetchXml(): Pair<String, Map<String, String>> {
            val bytes = httpGet(SOURCE_XML) ?: return "" to emptyMap()
            return runCatching {
                val factory = DocumentBuilderFactory.newInstance()
                runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes))
                val root = doc.documentElement
                val dateNode = root.getElementsByTagName("date").item(0) as? Element
                val sourceDate = dateNode?.getAttribute("today")?.takeIf { it.isNotBlank() } ?: todayDisplay()
                val signs = HashMap<String, String>()
                for (sign in SIGNS) {
                    val node = root.getElementsByTagName(sign.key).item(0) as? Element ?: continue
                    val todayNode = node.getElementsByTagName("today").item(0) as? Element ?: continue
                    val text = normalizeText(todayNode.textContent.orEmpty())
                    if (text.isNotEmpty()) signs[sign.key] = cutSentences(text, MAX_SOURCE_WORDS)
                }
                sourceDate to signs
            }.getOrDefault("" to emptyMap())
        }

        private fun fetch1001Block(sign: String, kind: String): Block? {
            var url = SOURCE_1001.replace("{sign}", sign)
            if (kind != "general") url += "&tm=$kind"
            val bytes = httpGet(url) ?: return null
            val lines = htmlToLines(decodeHtml(bytes))
            val heading = when (kind) {
                "general" -> "Гороскоп на сегодня"
                "business" -> "Бизнес-гороскоп на сегодня"
                "love" -> "Любовный гороскоп на сегодня"
                else -> return null
            }
            val start = lines.indexOfFirst { it.startsWith(heading) && it.contains(":") }
            if (start < 0) return null
            val tail = stripStop(lines.subList(start + 1, minOf(lines.size, start + 40)))
            val bodyIndex = tail.indexOfFirst { line -> line.length >= 60 && !Regex("^[А-Яа-я]+, \\d").containsMatchIn(line) }
            if (bodyIndex < 0) return null
            val body = cutSentences(tail[bodyIndex], MAX_SOURCE_WORDS)
            if (kind != "business") return Block(body)
            val success = ArrayList<String>()
            val avoid = ArrayList<String>()
            var current: MutableList<String>? = null
            for (line in tail.drop(bodyIndex + 1)) {
                val clean = line.trimStart('•', '-', '–', '—', '*', '·', ' ').trim()
                if (successPrefixes.any { line.startsWith(it) || clean.startsWith(it) }) { current = success; continue }
                if (avoidPrefixes.any { line.startsWith(it) || clean.startsWith(it) }) { current = avoid; continue }
                val list = current ?: continue
                if (clean.length < 3 || clean.length > 160) continue
                if (stopMarkers.any { clean.lowercase().startsWith(it.lowercase()) } || clean.startsWith("Д. и Н. Зима") || clean.startsWith("Календарь") || clean.startsWith("Все гороскопы")) break
                if (clean.endsWith(":") && clean.length < 60) break
                list.add(clean.trimEnd(' ', '.', ';'))
            }
            return Block(body, success.take(3), avoid.take(3))
        }

        private suspend fun fetch1001Sign(sign: String): Map<String, Block> = coroutineScope {
            val kinds = listOf("general", "business", "love")
            val blocks = kinds.map { kind ->
                async(Dispatchers.IO) { runCatching { fetch1001Block(sign, kind) }.getOrNull() }
            }.awaitAll()
            val result = HashMap<String, Block>()
            kinds.forEachIndexed { index, kind -> blocks[index]?.let { result[kind] = it } }
            result
        }

        private fun fetchMailRuGeneral(sign: String): String {
            val bytes = httpGet(SOURCE_MAIL.replace("{sign}", sign)) ?: return ""
            val lines = htmlToLines(decodeHtml(bytes))
            val paragraphs = ArrayList<String>()
            for (line in lines) {
                if (line.length < 110) continue
                if (line.startsWith("Гороскоп") || line.endsWith("?")) continue
                if (line.length > 1200) continue
                paragraphs.add(line)
                if (paragraphs.size >= 3) break
            }
            if (paragraphs.isEmpty()) return ""
            return cutSentences(paragraphs.take(2).joinToString(" "), MAX_SOURCE_WORDS)
        }

        private fun fallbackSections(sign: Sign, dayKey: String): List<Pair<String, String>> {
            val signIndex = SIGNS.indexOfFirst { it.key == sign.key }.coerceAtLeast(0)
            val banks = listOf(
                Triple("✨ В целом", generalLines, 18),
                Triple("💰 Финансовый", financeLines, 16),
                Triple("❤️ Любовный", loveLines, 16),
            )
            val sections = ArrayList<Pair<String, String>>()
            banks.forEachIndexed { categoryIndex, (heading, bank, limit) ->
                val parts = ArrayList<String>()
                val used = HashSet<String>()
                for (extra in 0..1) {
                    val rnd = Random(("${heading}:${sign.key}:$dayKey:$extra").hashCode())
                    val index = ((rnd.nextInt(bank.size) + signIndex * 7 + categoryIndex + extra) % bank.size + bank.size) % bank.size
                    val phrase = cutSentences(bank[index], limit)
                    if (phrase.isNotEmpty() && used.add(phrase)) parts.add(phrase)
                }
                if (parts.isNotEmpty()) sections.add(heading to parts.joinToString(" "))
            }
            return sections
        }

        private fun luckyNumber(sign: Sign, dayKey: String): Int = Random("${sign.key}:$dayKey".hashCode()).nextInt(1, 100)
        private fun mood(sign: Sign, dayKey: String): String = moods[Random("mood:${sign.key}:$dayKey".hashCode()).nextInt(moods.size)]

        private fun rowToCache(sign: String, r: CacheRow?): Forecast? = r?.let {
            Forecast(it.general, it.business, it.love, it.success, it.avoid, it.sourceDate, it.stale, false)
        }

        private fun jsonValue(value: Any?): JsonElement = when (value) {
            is String -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            is Boolean -> JsonPrimitive(value)
            is List<*> -> buildJsonArray { value.forEach { add(jsonValue(it)) } }
            is Map<*, *> -> buildJsonObject { value.forEach { (k, v) -> put(k.toString(), jsonValue(v)) } }
            else -> JsonPrimitive(value?.toString() ?: "")
        }

        fun reportJson(report: Map<String, Any>): JsonObject = jsonValue(report) as JsonObject

        fun buildReport(sign: Sign, forecast: Forecast, birthdaySign: Boolean, birthday: String): Map<String, Any> {
            val dayKey = todayKey()
            val today = todayDisplay()
            val sections = ArrayList<Pair<String, String>>()
            val general = cutSentences(normalizeText(forecast.general), MAX_SUMMARY_WORDS)
            if (forecast.fallback) {
                sections.addAll(fallbackSections(sign, dayKey))
            } else {
                if (general.isNotBlank()) sections.add("✨ В целом" to general)
                val business = cutSentences(normalizeText(forecast.business), MAX_BLOCK_WORDS)
                if (business.isNotBlank()) sections.add("💰 Финансовый и деловой" to business)
                val love = cutSentences(normalizeText(forecast.love), MAX_BLOCK_WORDS)
                if (love.isNotBlank()) sections.add("❤️ Любовный" to love)
            }
            val unique = ArrayList<Pair<String, String>>()
            val seen = HashSet<String>()
            for (section in sections) {
                val value = normalizeText(section.second)
                if (value.isEmpty()) continue
                val key = value.lowercase().take(160)
                if (seen.add(key)) unique.add(section.first to value)
            }
            val header = buildString {
                append("${sign.emoji} ${sign.title} · гороскоп на $today")
                if (birthdaySign) append(" (по дате рождения ${birthday.ifBlank { "—" }})")
            }
            val lines = ArrayList<String>()
            lines.add(header)
            for ((heading, text) in unique) {
                lines.add("")
                lines.add("$heading\n$text")
            }
            if (forecast.success.isNotEmpty() || forecast.avoid.isNotEmpty()) {
                lines.add("")
                lines.add("🍀 Совет дня")
                val tips = ArrayList<String>()
                if (forecast.success.isNotEmpty()) tips.add("• Лучше: " + forecast.success.take(3).joinToString("; "))
                if (forecast.avoid.isNotEmpty()) tips.add("• Избегать: " + forecast.avoid.take(3).joinToString("; "))
                lines.add(tips.joinToString("\n"))
            }
            val number = luckyNumber(sign, dayKey)
            val mood = mood(sign, dayKey)
            lines.add("")
            lines.add("🔢 Число дня: $number · настрой: $mood")
            if (forecast.stale || forecast.fallback) {
                if (forecast.sourceDate.isNotBlank() && !forecast.fallback) lines.add("Источник недоступен, текст за ${forecast.sourceDate}")
                else lines.add("Источник недоступен — показан резервный текст")
            }
            val message = lines.joinToString("\n").trimEnd()
            return linkedMapOf(
                "sign" to sign.title,
                "signKey" to sign.key,
                "emoji" to sign.emoji,
                "date" to today,
                "dateIso" to dayKey,
                "birthdaySign" to birthdaySign,
                "birthday" to birthday,
                "header" to header,
                "general" to unique.firstOrNull { it.first.startsWith("✨") }?.second.orEmpty(),
                "business" to unique.firstOrNull { it.first.startsWith("💰") }?.second.orEmpty(),
                "love" to unique.firstOrNull { it.first.startsWith("❤️") }?.second.orEmpty(),
                "success" to forecast.success,
                "avoid" to forecast.avoid,
                "sections" to unique.map { mapOf("heading" to it.first, "text" to it.second) },
                "number" to number,
                "mood" to mood,
                "stale" to (forecast.stale || forecast.fallback),
                "fallback" to forecast.fallback,
                "sourceDate" to forecast.sourceDate,
                "text" to message,
            )
        }
    }

    private fun loadCache(sign: String): CacheRow? = db.readOnly { c ->
        c.queryOne(
            """select sign, day, fetched_day, source_date, general, business, love, success::text as success, avoid::text as avoid, stale
               from horoscope_cache where sign = ?""",
            sign,
        ) { rs ->
            val success = runCatching { appJson.parseToJsonElement(rs.getString("success")) as JsonArray }.getOrNull()
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            val avoid = runCatching { appJson.parseToJsonElement(rs.getString("avoid")) as JsonArray }.getOrNull()
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
            CacheRow(
                rs.getString("sign"), rs.getString("day"), rs.getString("fetched_day"), rs.getString("source_date") ?: "",
                rs.getString("general") ?: "", rs.getString("business") ?: "", rs.getString("love") ?: "",
                success, avoid, rs.getBoolean("stale"),
            )
        }
    }

    private fun saveCache(sign: String, today: String, sourceDate: String, general: String, business: String, love: String, success: List<String>, avoid: List<String>) {
        val successJson = buildJsonArray { success.forEach { add(JsonPrimitive(it)) } }.toString()
        val avoidJson = buildJsonArray { avoid.forEach { add(JsonPrimitive(it)) } }.toString()
        db.tx { c ->
            c.exec(
                """insert into horoscope_cache (sign, day, fetched_day, source_date, general, business, love, success, avoid, stale, fetched_at, updated_at)
                   values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, false, now(), now())
                   on conflict (sign) do update set day = excluded.day, fetched_day = excluded.fetched_day, source_date = excluded.source_date,
                     general = excluded.general, business = excluded.business, love = excluded.love,
                     success = excluded.success, avoid = excluded.avoid, stale = false, fetched_at = now(), updated_at = now()""",
                sign, today, today, sourceDate, general, business, love, successJson, avoidJson,
            )
        }
    }

    suspend fun getForecast(sign: Sign): Forecast {
        val today = todayKey()
        val cached = loadCache(sign.key)
        val sameDay = cached != null && cached.fetchedDay == today
        val hasText = cached != null && (cached.general.isNotBlank() || cached.business.isNotBlank() || cached.love.isNotBlank())
        val hasTips = cached != null && (cached.success.isNotEmpty() || cached.avoid.isNotEmpty())
        if (sameDay && hasText && hasTips) {
            return Forecast(cached!!.general, cached.business, cached.love, cached.success, cached.avoid, cached.sourceDate, false, false)
        }
        if (sameDay && hasText && !hasTips) {
            val business = withContext(Dispatchers.IO) { runCatching { fetch1001Block(sign.key, "business") }.getOrNull() }
            val success = business?.success?.takeIf { it.isNotEmpty() } ?: cached!!.success
            val avoid = business?.avoid?.takeIf { it.isNotEmpty() } ?: cached.avoid
            val businessText = business?.text?.takeIf { it.isNotBlank() } ?: cached.business
            saveCache(sign.key, today, cached.sourceDate.ifBlank { todayDisplay() }, cached.general, businessText, cached.love, success, avoid)
            return Forecast(cached.general, businessText, cached.love, success, avoid, cached.sourceDate, false, false)
        }

        val (xml, details) = coroutineScope {
            val xmlDeferred = async(Dispatchers.IO) { runCatching { fetchXml() }.getOrNull() ?: ("" to emptyMap()) }
            val detailsDeferred = async { runCatching { fetch1001Sign(sign.key) }.getOrNull() ?: emptyMap() }
            xmlDeferred.await() to detailsDeferred.await()
        }
        var general = details["general"]?.text?.takeIf { it.isNotBlank() } ?: xml.second[sign.key].orEmpty()
        if (general.isBlank()) {
            general = withContext(Dispatchers.IO) { runCatching { fetchMailRuGeneral(sign.key) }.getOrNull().orEmpty() }
        }
        val businessBlock = details["business"]
        val love = details["love"]?.text.orEmpty()
        val business = businessBlock?.text.orEmpty()
        val success = businessBlock?.success.orEmpty()
        val avoid = businessBlock?.avoid.orEmpty()
        val sourceDate = xml.first.ifBlank { todayDisplay() }
        if (general.isNotBlank() || business.isNotBlank() || love.isNotBlank()) {
            saveCache(sign.key, today, sourceDate, general, business, love, success, avoid)
            return Forecast(general, business, love, success, avoid, sourceDate, false, false)
        }
        if (cached != null && (cached.general.isNotBlank() || cached.business.isNotBlank() || cached.love.isNotBlank())) {
            val ageDays = runCatching { java.time.Duration.between(LocalDate.parse(cached.fetchedDay).atStartOfDay(ZoneOffset.UTC).toInstant(), java.time.Instant.now()).toDays() }.getOrDefault(0L)
            if (ageDays <= MAX_AGE_DAYS) {
                return Forecast(cached.general, cached.business, cached.love, cached.success, cached.avoid, cached.sourceDate, true, false)
            }
        }
        return Forecast("", "", "", emptyList(), emptyList(), "", true, true)
    }
}
