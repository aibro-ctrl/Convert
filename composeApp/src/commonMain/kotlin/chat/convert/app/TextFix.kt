package chat.convert.app

/** Punto-style fixer: English layout -> Russian, common typos and punctuation spacing. */

private val EN_TO_RU: Map<Char, Char> = mapOf(
    'q' to 'й', 'w' to 'ц', 'e' to 'у', 'r' to 'к', 't' to 'е', 'y' to 'н', 'u' to 'г', 'i' to 'ш', 'o' to 'щ', 'p' to 'з',
    '[' to 'х', ']' to 'ъ', 'a' to 'ф', 's' to 'ы', 'd' to 'в', 'f' to 'а', 'g' to 'п', 'h' to 'р', 'j' to 'о', 'k' to 'л', 'l' to 'д',
    ';' to 'ж', '\'' to 'э', 'z' to 'я', 'x' to 'ч', 'c' to 'с', 'v' to 'м', 'b' to 'и', 'n' to 'т', 'm' to 'ь',
    ',' to 'б', '.' to 'ю', '/' to '.', '`' to 'ё', '?' to ',', '&' to '?', '@' to '"', '#' to '№',
    '$' to ';', '^' to ':', '<' to 'б', '>' to 'ю', '~' to 'Ё',
    'Q' to 'Й', 'W' to 'Ц', 'E' to 'У', 'R' to 'К', 'T' to 'Е', 'Y' to 'Н', 'U' to 'Г', 'I' to 'Ш', 'O' to 'Щ', 'P' to 'З',
    '{' to 'Х', '}' to 'Ъ', 'A' to 'Ф', 'S' to 'Ы', 'D' to 'В', 'F' to 'А', 'G' to 'П', 'H' to 'Р', 'J' to 'О', 'K' to 'Л', 'L' to 'Д',
    ':' to 'Ж', '"' to 'Э', 'Z' to 'Я', 'X' to 'Ч', 'C' to 'С', 'V' to 'М', 'B' to 'И', 'N' to 'Т', 'M' to 'Ь',
)

private val COMMON_RU = setOf(
    "привет", "здравствуй", "здравствуйте", "пока", "спасибо", "пожалуйста", "извини", "извините",
    "да", "нет", "хорошо", "плохо", "нормально", "отлично", "сегодня", "завтра", "вчера", "сейчас", "потом",
    "как", "дела", "где", "когда", "что", "кто", "почему", "зачем", "какой", "какая", "какое", "какие",
    "это", "то", "тут", "там", "здесь", "туда", "сюда", "ещё", "уже", "тоже", "очень", "просто",
    "я", "ты", "он", "она", "оно", "мы", "вы", "они", "меня", "тебя", "его", "её", "нас", "вас", "их",
    "мой", "твой", "наш", "ваш", "свой", "моя", "твоя", "наша", "ваша",
    "быть", "есть", "был", "была", "было", "были", "буду", "будешь", "будет", "будем", "будете", "будут",
    "делать", "делаю", "делаешь", "делает", "делаем", "делаете", "делают", "сделать", "сделал", "сделала",
    "идти", "иду", "идёшь", "идешь", "идёт", "идет", "идём", "идем", "идут", "пойти", "прийти", "приду",
    "говорить", "говорю", "говоришь", "говорит", "говорим", "говорите", "говорят", "сказать", "сказал", "скажи",
    "знать", "знаю", "знаешь", "знает", "знаем", "знаете", "знают", "понимать", "понимаю", "понимаешь", "понял",
    "хотеть", "хочу", "хочешь", "хочет", "хотим", "хотите", "хотят", "любить", "люблю", "любишь", "любит",
    "мочь", "могу", "можешь", "может", "можем", "можете", "могут", "нужно", "надо", "должен", "должна", "должны",
    "можно", "нельзя", "хороший", "плохой", "большой", "маленький", "новый", "старый", "молодой", "красивый",
    "день", "ночь", "утро", "вечер", "неделя", "месяц", "год", "час", "минута", "секунда", "время",
    "дом", "работа", "школа", "университет", "друг", "подруга", "друзья", "ребята", "человек", "люди",
    "любовь", "жизнь", "радость", "еда", "вода", "хлеб", "молоко", "мясо", "рыба", "овощи", "кофе", "чай",
    "машина", "автобус", "поезд", "самолёт", "самолет", "корабль", "город", "деревня", "страна", "мир", "земля", "небо",
    "солнце", "луна", "звезда", "дождь", "снег", "ветер", "деньги", "телефон", "сообщение", "звонок", "звонки",
    "и", "или", "но", "а", "чтобы", "потому", "если", "в", "на", "под", "над", "за", "перед", "около", "между",
    "к", "от", "до", "из", "с", "без", "для", "про", "по", "у", "о", "об", "во", "со", "ко", "не", "ни",
    "неделю", "минуту", "секунду", "дома", "работе", "школе", "университете",
)

private val COMMON_EN = setOf(
    "the", "and", "you", "are", "for", "with", "that", "this", "have", "from", "they", "what", "when", "where",
    "hello", "hi", "thanks", "thank", "please", "sorry", "yes", "no", "good", "bad", "today", "tomorrow", "yesterday",
    "how", "who", "why", "can", "will", "would", "should", "could", "about", "there", "their", "your", "our",
    "message", "call", "phone", "time", "day", "night", "morning", "evening", "friend", "friends", "work", "home",
    "world", "test", "is", "it", "be", "to", "of", "in", "on", "at", "my", "me", "we", "he", "she", "do", "does", "did",
    "not", "so", "if", "then", "here", "now", "ok", "okay", "see", "later", "love", "like",
)

private val TYPOS = mapOf(
    "превет" to "привет", "превед" to "привет", "привт" to "привет",
    "здраствуй" to "здравствуй", "здраствуйте" to "здравствуйте", "здравуствуй" to "здравствуй",
    "пожалуста" to "пожалуйста", "пожалуйсто" to "пожалуйста", "пажалуйста" to "пожалуйста",
    "спосибо" to "спасибо", "спсаибо" to "спасибо", "болшое" to "большое", "болшая" to "большая",
    "сечас" to "сейчас", "щас" to "сейчас", "счас" to "сейчас", "сегодя" to "сегодня", "севодня" to "сегодня",
    "завтро" to "завтра", "вчира" to "вчера", "канечно" to "конечно", "конешно" to "конечно",
    "харашо" to "хорошо", "хоршо" to "хорошо", "че" to "что", "чо" to "что", "чё" to "что",
    "ниче" to "ничего", "ничё" to "ничего", "толко" to "только", "токо" to "только",
    "сколко" to "сколько", "скока" to "сколько", "когдо" to "когда", "жизь" to "жизнь",
    "adress" to "address", "recieve" to "receive", "teh" to "the", "thier" to "their", "definately" to "definitely",
    "seperate" to "separate", "occured" to "occurred", "wich" to "which",
)

private fun isLatin(ch: Char) = ch in 'a'..'z' || ch in 'A'..'Z'
private fun isCyrillic(ch: Char) = ch in 'а'..'я' || ch in 'А'..'Я' || ch == 'ё' || ch == 'Ё'

private fun mapLayout(text: String): String = buildString {
    for (ch in text) append(EN_TO_RU[ch] ?: ch)
}

private fun levenshtein(a: String, b: String): Int {
    val prev = IntArray(b.length + 1) { it }
    val cur = IntArray(b.length + 1)
    for (i in 1..a.length) {
        cur[0] = i
        for (j in 1..b.length) {
            cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        }
        for (j in 0..b.length) prev[j] = cur[j]
    }
    return prev[b.length]
}

private fun preserveCase(source: String, replacement: String): String {
    val first = source.firstOrNull() ?: return replacement
    return if (first.isUpperCase() && first != first.lowercaseChar()) replacement.replaceFirstChar { it.uppercaseChar() } else replacement
}

private fun closestWord(word: String, dictionary: Set<String>): String? {
    val lower = word.lowercase()
    if (lower in dictionary || lower.length < 4) return null
    var best: String? = null
    var bestDistance = 2
    for (candidate in dictionary) {
        if (kotlin.math.abs(candidate.length - lower.length) > 1) continue
        val d = levenshtein(lower, candidate)
        if (d < bestDistance) { bestDistance = d; best = candidate }
    }
    return best
}

private fun fixWord(word: String): String {
    val hasCyr = word.any(::isCyrillic)
    val hasLat = word.any(::isLatin)
    if (hasCyr && hasLat) return word
    val lower = word.lowercase()
    TYPOS[lower]?.let { return preserveCase(word, it) }
    return when {
        hasCyr -> closestWord(word, COMMON_RU)?.let { preserveCase(word, it) } ?: word
        hasLat -> closestWord(word, COMMON_EN)?.let { preserveCase(word, it) } ?: word
        else -> word
    }
}

private fun fixWords(text: String): String {
    val out = StringBuilder()
    val word = StringBuilder()
    fun flush() {
        if (word.isNotEmpty()) { out.append(fixWord(word.toString())); word.clear() }
    }
    for (ch in text) {
        if (ch.isLetter() || ch == '\'' || ch == '-') word.append(ch) else { flush(); out.append(ch) }
    }
    flush()
    return out.toString()
}

private fun tidyPunctuation(text: String): String {
    var result = text
    result = Regex("[ \\t]{2,}").replace(result, " ")
    result = Regex("[ \\t]+\\n").replace(result, "\n")
    result = Regex("\\n[ \\t]+").replace(result, "\n")
    result = Regex("([.,!?;:])(?=[А-Яа-яЁёA-Za-z])").replace(result, "$1 ")
    result = Regex(" +([.,!?;:])").replace(result, "$1")
    return result.trim()
}

private fun words(text: String, cyrillic: Boolean): List<String> {
    val regex = if (cyrillic) Regex("[а-яё]+") else Regex("[a-z]+")
    return regex.findAll(text.lowercase()).map { it.value }.toList()
}

/** Fixes wrong keyboard layout, typical typos and punctuation spacing. */
fun quickFixText(text: String): String {
    if (text.isBlank()) return text
    var result = text
    val hasCyr = result.any(::isCyrillic)
    val hasLat = result.any(::isLatin)
    if (hasLat && !hasCyr) {
        val mapped = mapLayout(result)
        val enScore = words(result, false).count { it in COMMON_EN || it in TYPOS }
        val ruScore = words(mapped, true).count { it in COMMON_RU || it in TYPOS }
        val convert = ruScore > enScore || (ruScore > 0 && enScore == 0) ||
            (enScore == 0 && ruScore == 0 && result.any { it in "?&,.;[]`" })
        if (convert) result = mapped
    }
    result = fixWords(result)
    result = tidyPunctuation(result)
    return result
}
