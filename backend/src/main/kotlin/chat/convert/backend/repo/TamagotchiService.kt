package chat.convert.backend.repo

import chat.convert.backend.db.Db
import chat.convert.backend.db.appJson
import chat.convert.backend.db.exec
import chat.convert.backend.db.instant
import chat.convert.backend.db.instantOrNull
import chat.convert.backend.db.query
import chat.convert.backend.db.queryOne
import chat.convert.backend.db.strOrNull
import chat.convert.backend.db.uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.roundToInt
import kotlin.random.Random

/** Tamagotchi engine ported from /bot/pets.py: care, decay, sickness, vacation, battles and rating. */
class TamagotchiService(private val db: Db) {
    data class Species(val key: String, val emoji: String, val title: String, val atk: Int, val def: Int)
    data class ActionMeta(val key: String, val label: String, val done: String, val cdSeconds: Long, val xp: Int, val effects: Map<String, Int>)

    data class Pet(
        val userId: UUID,
        val species: String,
        val name: String,
        val food: Double,
        val joy: Double,
        val clean: Double,
        val energy: Double,
        val health: Double,
        val level: Int,
        val xp: Int,
        val coins: Int,
        val alive: Boolean,
        val sickKind: String?,
        val cooldowns: MutableMap<String, Long>,
        val lastTick: Instant,
        val lastActionAt: Instant,
        val created: Instant,
        val wins: Int,
        val losses: Int,
        val lastBattleAt: Instant?,
        val vacationUntil: Instant?,
        val dailyDay: Int,
        val dailyStreak: Int,
        val dailyTotal: Int,
        val careCount: Int = 0,
        val changed: Boolean = false,
    )

    companion object {
        val SPECIES_ORDER = listOf("cat", "dog", "dragon", "fox", "panda", "turtle", "parrot", "snake", "rabbit", "penguin")
        val SPECIES = linkedMapOf(
            "cat" to Species("cat", "🐱", "Кот", 3, 2),
            "dog" to Species("dog", "🐶", "Пёс", 2, 4),
            "dragon" to Species("dragon", "🐉", "Дракончик", 5, 1),
            "fox" to Species("fox", "🦊", "Лис", 4, 1),
            "panda" to Species("panda", "🐼", "Панда", 1, 5),
            "turtle" to Species("turtle", "🐢", "Черепаха", 1, 6),
            "parrot" to Species("parrot", "🦜", "Попугай", 3, 2),
            "snake" to Species("snake", "🐍", "Змей", 5, 2),
            "rabbit" to Species("rabbit", "🐰", "Кролик", 2, 3),
            "penguin" to Species("penguin", "🐧", "Пингвин", 3, 3),
        )
        private val defaultNames = mapOf("cat" to "Мурзик", "dog" to "Шарик", "fox" to "Рыжик", "panda" to "Бамбук", "dragon" to "Спарк", "turtle" to "Тортилла", "parrot" to "Кеша", "snake" to "Уж", "rabbit" to "Пушок", "penguin" to "Пингвинчик")

        val ACTIONS: Map<String, ActionMeta> = linkedMapOf(
            "feed" to ActionMeta("feed", "🍖 Кормить", "покормили", 3600, 2, mapOf("food" to 28, "joy" to 3, "energy" to 2)),
            "play" to ActionMeta("play", "🎾 Играть", "поиграли", 45 * 60, 4, mapOf("joy" to 22, "energy" to -14, "food" to -8, "clean" to -5)),
            "walk" to ActionMeta("walk", "🚶 Гулять", "погуляли", 90 * 60, 3, mapOf("joy" to 18, "energy" to -10, "clean" to -8, "food" to -6)),
            "clean" to ActionMeta("clean", "🧹 Убрать", "убрали", 90 * 60, 2, mapOf("clean" to 38, "joy" to 2)),
            "heal" to ActionMeta("heal", "💊 Лечить", "полечили", 3 * 3600, 5, mapOf("health" to 30, "food" to -4)),
            "sleep" to ActionMeta("sleep", "💤 Спать", "уложили спать", 2 * 3600, 1, mapOf("energy" to 40, "joy" to -3)),
            "vacation" to ActionMeta("vacation", "🏖 Отпуск", "отправили на передержку", 48 * 3600, 1, emptyMap()),
        )
        val ACTION_ORDER = listOf("feed", "play", "walk", "clean", "heal", "sleep", "vacation")
        private val SICKNESS = mapOf("hunger" to "истощение", "dirt" to "кожная зараза", "cold" to "простуда")
        private const val MAX_OFFLINE_HOURS = 48.0
        private const val VACATION_HOURS = 24.0
        private const val BATTLE_COOLDOWN_SEC = 10 * 60L

        fun nextLevelXp(level: Int): Int = 60 + 40 * (level - 1)
        fun stageOf(level: Int): String = when {
            level >= 8 -> "легенда"
            level >= 5 -> "взрослый"
            level >= 3 -> "подросток"
            else -> "малыш"
        }
        private fun clamp(v: Double): Double = v.coerceIn(0.0, 100.0)
        private fun humanLeft(seconds: Long): String {
            if (seconds <= 0) return "сейчас"
            val minutes = (seconds + 59) / 60
            if (minutes < 60) return "$minutes мин"
            val hours = minutes / 60
            val rest = minutes % 60
            if (hours < 24) return if (rest > 0) "$hours ч $rest мин" else "$hours ч"
            val days = hours / 24
            val rem = hours % 24
            return if (rem > 0) "$days дн $rem ч" else "$days дн"
        }
        private fun bar(value: Double, width: Int = 8): String {
            val filled = (value.coerceIn(0.0, 100.0) / 100.0 * width).roundToInt()
            return "█".repeat(filled) + "░".repeat(width - filled)
        }
        fun moodOf(p: Pet): String {
            if (!p.alive) return "🕯 память"
            if (!p.sickKind.isNullOrBlank()) return "🤒 болеет"
            if (p.health < 30) return "😰 совсем плохо"
            if (p.food < 25) return "🍽 голодный"
            if (p.clean < 25) return "🧼 грязный"
            if (p.joy < 25) return "😿 скучает"
            if (p.energy < 20) return "😴 сонный"
            val avg = (p.food + p.joy + p.clean + p.energy) / 4.0
            return when { avg >= 80 -> "😸 счастлив"; avg >= 55 -> "🙂 в порядке"; else -> "😐 так себе" }
        }
        fun healthStatus(p: Pet): String {
            if (!p.alive) return "Питомец ушёл"
            if (!p.sickKind.isNullOrBlank()) return "Болеет: ${SICKNESS[p.sickKind] ?: "болезнь"}"
            if (p.health < 30) return "Плохое"
            if (p.health < 70) return "Среднее"
            return "Хорошее"
        }
        fun ratingOf(level: Int, wins: Int, losses: Int): Int = (level * 5 + wins * 10 - losses * 3).coerceAtLeast(0)
    }

    private fun parseCooldowns(raw: String?): MutableMap<String, Long> {
        val obj = runCatching { appJson.parseToJsonElement(raw ?: "{}").jsonObject }.getOrNull() ?: return mutableMapOf()
        val out = mutableMapOf<String, Long>()
        obj.forEach { (k, v) -> v.jsonPrimitive.contentOrNull?.toLongOrNull()?.let { out[k] = it } }
        return out
    }

    private fun loadPet(c: Connection, userId: UUID, persistTick: Boolean = true): Pet? {
        val row = c.queryOne(
            """select user_id, species, name, hunger, happiness, energy, health, clean, level, xp, coins,
                      alive, sick_kind, cooldowns::text as cooldowns, last_action_at, last_tick_at, created_at,
                      battles_won, battles_losses, last_battle_at, vacation_until, daily_day, daily_streak, daily_total, care_count
               from user_pets where user_id = ?""",
            userId,
        ) { rs ->
            Pet(
                userId = rs.uuid("user_id"), species = rs.getString("species"), name = rs.getString("name"),
                food = rs.getInt("hunger").toDouble(), joy = rs.getInt("happiness").toDouble(),
                clean = rs.getInt("clean").toDouble(), energy = rs.getInt("energy").toDouble(), health = rs.getInt("health").toDouble(),
                level = rs.getInt("level"), xp = rs.getInt("xp"), coins = rs.getInt("coins"),
                alive = rs.getBoolean("alive"), sickKind = rs.getString("sick_kind"),
                cooldowns = parseCooldowns(rs.getString("cooldowns")),
                lastTick = rs.instant("last_tick_at"), lastActionAt = rs.instant("last_action_at"), created = rs.instant("created_at"),
                wins = rs.getInt("battles_won"), losses = rs.getInt("battles_losses"),
                lastBattleAt = rs.instantOrNull("last_battle_at"), vacationUntil = rs.instantOrNull("vacation_until"),
                dailyDay = rs.getInt("daily_day"), dailyStreak = rs.getInt("daily_streak"), dailyTotal = rs.getInt("daily_total"),
                careCount = rs.getInt("care_count"),
            )
        } ?: return null
        val ticked = tick(row)
        if (ticked.changed && persistTick) savePet(c, ticked)
        return ticked
    }

    private fun tick(p: Pet): Pet {
        val now = Instant.now()
        var last = p.lastTick
        val vac = p.vacationUntil
        if (vac != null && vac.isAfter(now)) {
            return p.copy(lastTick = now, changed = true)
        }
        if (vac != null && last.isBefore(vac)) last = vac
        val hoursRaw = Duration.between(last, now).seconds / 3600.0
        if (hoursRaw <= 0.01) return p
        val hours = hoursRaw.coerceAtMost(MAX_OFFLINE_HOURS)
        if (!p.alive) return p.copy(lastTick = now, changed = true)
        var food = clamp(p.food - 3.1 * hours)
        var joy = clamp(p.joy - 2.4 * hours)
        var clean = clamp(p.clean - 1.8 * hours)
        var energy = clamp(p.energy - 1.4 * hours)
        var health = p.health
        var sick = p.sickKind
        var risk = 0.0
        if (food <= 20) risk += 1.0
        if (clean <= 20) risk += 0.8
        if (joy <= 15) risk += 0.5
        if (!sick.isNullOrBlank()) risk += 0.7
        health = if (risk > 0) clamp(health - 0.35 * hours * risk)
        else if (minOf(food, clean, joy) > 55) clamp(health + 0.5 * hours)
        else health
        if (sick.isNullOrBlank()) {
            sick = when {
                clean <= 15 && health < 55 -> "dirt"
                food <= 12 && health < 55 -> "hunger"
                health < 40 -> "cold"
                else -> null
            }
        }
        var alive = true
        if (health <= 0.0) { health = 0.0; alive = false }
        return p.copy(food = food, joy = joy, clean = clean, energy = energy, health = health, sickKind = sick, alive = alive, lastTick = now, changed = true)
    }

    private fun savePet(c: Connection, p: Pet) {
        val cdJson = buildJsonObject { p.cooldowns.forEach { (k, v) -> put(k, v) } }.toString()
        c.exec(
            """update user_pets set species = ?, name = ?, hunger = ?, happiness = ?, clean = ?, energy = ?, health = ?,
                   level = ?, xp = ?, coins = ?, alive = ?, sick_kind = ?, cooldowns = ?::jsonb,
                   last_action_at = ?, last_tick_at = ?, battles_won = ?, battles_losses = ?, last_battle_at = ?,
                   vacation_until = ?, daily_day = ?, daily_streak = ?, daily_total = ?, care_count = ?, updated_at = now()
               where user_id = ?""",
            p.species, p.name, p.food.roundToInt(), p.joy.roundToInt(), p.clean.roundToInt(), p.energy.roundToInt(), p.health.roundToInt(),
            p.level, p.xp, p.coins, p.alive, p.sickKind, cdJson, java.sql.Timestamp.from(p.lastActionAt), java.sql.Timestamp.from(p.lastTick),
            p.wins, p.losses, p.lastBattleAt?.let { java.sql.Timestamp.from(it) }, p.vacationUntil?.let { java.sql.Timestamp.from(it) },
            p.dailyDay, p.dailyStreak, p.dailyTotal, p.careCount, p.userId,
        )
    }

    private fun gainXp(p: Pet, amount: Int): Pair<Pet, List<Int>> {
        var pet = p.copy(xp = p.xp + amount)
        val ups = ArrayList<Int>()
        while (pet.xp >= nextLevelXp(pet.level)) {
            pet = pet.copy(xp = pet.xp - nextLevelXp(pet.level), level = pet.level + 1, coins = pet.coins + 10)
            ups.add(pet.level)
        }
        return pet to ups
    }

    private fun speciesOf(key: String): Species = SPECIES[key] ?: SPECIES["cat"]!!

    private fun dailyBonus(c: Connection, p: Pet): Pair<Pet, String?> {
        if (!p.alive) return p to null
        val today = (Instant.now().epochSecond / 86400).toInt()
        if (p.dailyDay >= today) return p to null
        val streak = if (p.dailyDay == today - 1) p.dailyStreak + 1 else 1
        val boost = minOf(20.0, 10.0 + 2.0 * streak)
        var pet = p.copy(
            food = clamp(p.food + boost), joy = clamp(p.joy + boost), clean = clamp(p.clean + boost),
            energy = clamp(p.energy + boost), health = clamp(p.health + 6),
            dailyDay = today, dailyStreak = streak, dailyTotal = p.dailyTotal + 1, coins = minOf(9999, p.coins + 4),
        )
        val (withXp, ups) = gainXp(pet, 4 + minOf(6, streak))
        pet = withXp
        savePet(c, pet)
        val note = buildString {
            append("🎁 Новый день: +${boost.roundToInt()} ко всем статам")
            if (streak > 1) append(" · серия $streak дн. 🔥")
            append(" · +4 монеты")
            if (ups.isNotEmpty()) append("\n🎉 Новый уровень: ${ups.last()} (${stageOf(ups.last())}).")
        }
        return pet to note
    }

    private fun petJson(p: Pet, ownerName: String? = null, detailed: Boolean = true, message: String? = null, bonus: String? = null): JsonObject {
        val sp = speciesOf(p.species)
        val rating = ratingOf(p.level, p.wins, p.losses)
        val now = Instant.now()
        val vacationLeft = p.vacationUntil?.let { Duration.between(now, it).seconds }?.coerceAtLeast(0) ?: 0
        val cooldownLeft = ACTIONS.mapValues { (key, meta) ->
            val last = p.cooldowns[key] ?: 0L
            (meta.cdSeconds - (now.epochSecond - last)).coerceAtLeast(0)
        }
        val obj = buildJsonObject {
            put("userId", p.userId.toString())
            ownerName?.let { put("ownerName", it) }
            put("species", p.species)
            put("speciesName", sp.title)
            put("emoji", sp.emoji)
            put("name", p.name)
            put("alive", p.alive)
            put("level", p.level)
            put("stage", stageOf(p.level))
            put("xp", p.xp)
            put("nextLevelXp", nextLevelXp(p.level))
            put("coins", p.coins)
            put("food", p.food.roundToInt()); put("hunger", p.food.roundToInt())
            put("fun", p.joy.roundToInt()); put("happiness", p.joy.roundToInt())
            put("clean", p.clean.roundToInt())
            put("energy", p.energy.roundToInt())
            put("health", p.health.roundToInt())
            put("healthStatus", healthStatus(p))
            put("sick", p.sickKind?.let { SICKNESS[it] ?: it })
            put("mood", moodOf(p))
            put("wins", p.wins); put("losses", p.losses); put("rating", rating)
            put("dailyStreak", p.dailyStreak)
            put("vacationLeft", vacationLeft)
            put("cooldowns", buildJsonObject { cooldownLeft.forEach { (k, v) -> put(k, v) } })
            put("speciesList", buildJsonArray {
                SPECIES_ORDER.forEach { key -> val s = speciesOf(key); add(buildJsonObject { put("id", s.key); put("emoji", s.emoji); put("name", s.title) }) }
            })
            if (detailed) {
                put("foodBar", bar(p.food)); put("funBar", bar(p.joy)); put("cleanBar", bar(p.clean))
                put("energyBar", bar(p.energy)); put("healthBar", bar(p.health))
            }
        }
        val mutable = obj.toMutableMap()
        if (message != null) mutable["message"] = JsonPrimitive(message)
        if (bonus != null) mutable["dailyBonus"] = JsonPrimitive(bonus)
        return JsonObject(mutable)
    }

    private fun ownerName(c: Connection, userId: UUID): String? =
        c.queryOne("select coalesce(display_name, username) as n from profiles where id = ?", userId) { it.getString("n") }

    fun getPet(userId: UUID): JsonObject = db.tx { c ->
        var pet = loadPet(c, userId) ?: return@tx buildJsonObject { }
        var bonus: String? = null
        if (pet.alive) {
            val res = dailyBonus(c, pet)
            pet = res.first
            bonus = res.second
        }
        petJson(pet, ownerName(c, userId), detailed = true, bonus = bonus)
    }

    /** Public profile card visible to every user. */
    fun getPublicPet(userId: UUID): JsonObject = db.tx { c ->
        val pet = loadPet(c, userId) ?: return@tx buildJsonObject { }
        petJson(pet, ownerName(c, userId), detailed = false)
    }

    fun adopt(userId: UUID, speciesRaw: String?, nameRaw: String?): JsonObject = db.tx { c ->
        val existing = loadPet(c, userId)
        if (existing != null && existing.alive) return@tx petJson(existing, ownerName(c, userId), detailed = true)
        val species = speciesRaw?.trim()?.lowercase()?.takeIf { it in SPECIES } ?: "cat"
        val name = nameRaw?.trim()?.take(24)?.takeIf { it.length >= 2 } ?: defaultNames[species] ?: "Мурзик"
        c.exec("delete from user_pets where user_id = ?", userId)
        c.exec(
            """insert into user_pets (user_id, species, name, hunger, happiness, clean, energy, health, level, xp, coins,
                   alive, cooldowns, last_action_at, last_tick_at, created_at, updated_at)
               values (?, ?, ?, 100, 90, 95, 100, 100, 1, 0, 20, true, '{}'::jsonb, now(), now(), now(), now())""",
            userId, species, name,
        )
        val pet = loadPet(c, userId)!!
        petJson(pet, ownerName(c, userId), detailed = true, message = "✅ Питомец завёлся и ждёт заботы.")
    }

    fun rename(userId: UUID, nameRaw: String?): JsonObject = db.tx { c ->
        val name = nameRaw?.trim()?.take(24).orEmpty()
        if (name.length < 2) throw ServiceException(400, "Кличка должна быть 2–24 символа")
        val pet = loadPet(c, userId) ?: throw ServiceException(404, "Питомец ещё не заведён")
        val updated = pet.copy(name = name, changed = true)
        savePet(c, updated)
        petJson(updated, ownerName(c, userId), detailed = true, message = "✅ Теперь питомца зовут $name.")
    }

    fun action(userId: UUID, actionRaw: String): JsonObject = db.tx { c ->
        val action = actionRaw.trim().lowercase()
        val meta = ACTIONS[action] ?: throw ServiceException(400, "Неизвестное действие")
        val pet0 = loadPet(c, userId) ?: throw ServiceException(404, "Питомца пока нет — заведите его")
        if (!pet0.alive) throw ServiceException(400, "Питомца больше нет — можно завести нового.")
        val now = Instant.now()
        val left = ((pet0.cooldowns[action] ?: 0L) + meta.cdSeconds - now.epochSecond).coerceAtLeast(0)
        if (left > 0) throw ServiceException(429, "Ещё рано: «${meta.label}» будет через ${humanLeft(left)}.", "PET_COOLDOWN")
        if (action == "feed" && pet0.food >= 96) throw ServiceException(400, "Питомец сыт — еда сейчас не нужна.", "PET_NO_NEED")
        if (action == "heal" && pet0.sickKind.isNullOrBlank() && pet0.health >= 85) throw ServiceException(400, "Питомец здоров — лечить нечего.", "PET_NO_NEED")
        if (action == "sleep" && pet0.energy >= 90) throw ServiceException(400, "Питомец бодр и не хочет спать.", "PET_NO_NEED")
        if (action == "clean" && pet0.clean >= 96) throw ServiceException(400, "У питомца и так чисто.", "PET_NO_NEED")
        if (action == "vacation" && pet0.vacationUntil?.isAfter(now) == true) throw ServiceException(400, "Питомец уже на передержке.", "PET_NO_NEED")
        var pet = pet0.copy(cooldowns = pet0.cooldowns.toMutableMap().also { it[action] = now.epochSecond }, lastActionAt = now, careCount = pet0.careCount + 1, changed = true)
        fun apply(name: String, delta: Int): Double {
            val cur = when (name) { "food" -> pet.food; "joy" -> pet.joy; "clean" -> pet.clean; "energy" -> pet.energy; else -> pet.health }
            return clamp(cur + delta)
        }
        meta.effects.forEach { (key, delta) ->
            val value = apply(key, delta)
            pet = when (key) {
                "food" -> pet.copy(food = value); "joy" -> pet.copy(joy = value); "clean" -> pet.copy(clean = value)
                "energy" -> pet.copy(energy = value); else -> pet.copy(health = value)
            }
        }
        if (action == "heal") pet = pet.copy(sickKind = null, health = clamp(pet.health + 5))
        if (action == "vacation") pet = pet.copy(vacationUntil = now.plusSeconds((VACATION_HOURS * 3600).toLong()))
        val (withXp, ups) = gainXp(pet, meta.xp)
        pet = withXp
        savePet(c, pet)
        val note = buildString {
            append("Вы ${meta.done}.")
            if (ups.isNotEmpty()) append(" 🎉 Новый уровень: ${ups.last()} (${stageOf(ups.last())}).")
            if (!pet.sickKind.isNullOrBlank()) append(" 🤒 Питомец всё ещё болеет — нужно «💊 Лечить».")
        }
        petJson(pet, ownerName(c, userId), detailed = true, message = note)
    }

    private fun battleBlocked(p: Pet): String? {
        if (!p.alive) return "питомца больше нет"
        if (p.health < 30) return "питомец слишком слаб — полечите его"
        if (p.food < 15) return "питомец голоден — покормите его"
        return null
    }

    private fun simulateBattle(a: Pet, b: Pet, rng: Random): Pair<String, List<String>> {
        val sa = speciesOf(a.species); val sb = speciesOf(b.species)
        var hpA = 40 + a.level * 8 + ((a.health + a.energy) / 12.0).roundToInt()
        var hpB = 40 + b.level * 8 + ((b.health + b.energy) / 12.0).roundToInt()
        val atkA = 6 + a.level * 2 + sa.atk + (a.joy / 30.0).roundToInt()
        val atkB = 6 + b.level * 2 + sb.atk + (b.joy / 30.0).roundToInt()
        val defA = 3 + a.level + sa.def + (a.clean / 35.0).roundToInt()
        val defB = 3 + b.level + sb.def + (b.clean / 35.0).roundToInt()
        val rounds = ArrayList<String>()
        var round = 0
        while (round < 6 && hpA > 0 && hpB > 0) {
            round++
            val dmgA = (atkA - defB * 0.45).roundToInt().coerceAtLeast(2) + if (rng.nextInt(100) < 15) 3 else 0
            val dmgB = (atkB - defA * 0.45).roundToInt().coerceAtLeast(2) + if (rng.nextInt(100) < 15) 3 else 0
            hpB -= dmgA
            hpA -= dmgB
            rounds += "Раунд $round: $dmgA ↔ $dmgB"
        }
        val winner = when {
            hpA <= 0 && hpB > 0 -> "b"
            hpB <= 0 && hpA > 0 -> "a"
            hpA > hpB -> "a"
            hpB > hpA -> "b"
            else -> "draw"
        }
        rounds += "Осталось сил: ${hpA.coerceAtLeast(0)} ↔ ${hpB.coerceAtLeast(0)}"
        return winner to rounds
    }

    private fun applyBattleResult(c: Connection, winnerId: UUID, loserId: UUID, now: Instant) {
        val winner = loadPet(c, winnerId) ?: return
        val loser = loadPet(c, loserId) ?: return
        val (winnerXp, wUps) = gainXp(winner.copy(wins = winner.wins + 1, lastBattleAt = now, coins = minOf(9999, winner.coins + 5)), 8)
        val (loserXp, lUps) = gainXp(loser.copy(losses = loser.losses + 1, lastBattleAt = now, coins = minOf(9999, loser.coins + 2)), 3)
        savePet(c, winnerXp)
        savePet(c, loserXp)
        c.exec(
            "insert into pet_battles (challenger_id, opponent_id, winner_id, created_at) values (?, ?, ?, ?)",
            winnerId, loserId, winnerId, java.sql.Timestamp.from(now),
        )
        if (wUps.isNotEmpty() || lUps.isNotEmpty()) {
            // Level-up notes are included in the returned card text by the caller if needed.
        }
    }

    private fun battleText(a: Pet, b: Pet, winner: String, rounds: List<String>): String {
        val sa = speciesOf(a.species); val sb = speciesOf(b.species)
        val lines = ArrayList<String>()
        lines += "⚔️ Бой питомцев"
        lines += "${sa.emoji} ${a.name} (ур. ${a.level}) vs ${sb.emoji} ${b.name} (ур. ${b.level})"
        lines += ""
        lines += rounds
        lines += ""
        lines += when (winner) {
            "a" -> "🏆 Победил ${sa.emoji} ${a.name}!"
            "b" -> "🏆 Победил ${sb.emoji} ${b.name}!"
            else -> "🤝 Ничья — оба хороши!"
        }
        return lines.joinToString("\n")
    }

    fun battle(initiatorId: UUID, targetId: UUID): JsonObject = db.tx { c ->
        if (initiatorId == targetId) throw ServiceException(400, "С собой не воюют — найдите соперника.")
        val mine = loadPet(c, initiatorId) ?: throw ServiceException(404, "У вас нет питомца — заведите его")
        val theirs = loadPet(c, targetId) ?: throw ServiceException(404, "У соперника нет питомца")
        battleBlocked(mine)?.let { throw ServiceException(400, "Ваш питомец: $it.") }
        battleBlocked(theirs)?.let { throw ServiceException(400, "Питомец соперника: $it.") }
        val now = Instant.now()
        val left = BATTLE_COOLDOWN_SEC - Duration.between(mine.lastBattleAt ?: Instant.EPOCH, now).seconds
        if (left > 0) throw ServiceException(429, "Бой будет доступен через ${humanLeft(left)}.", "PET_COOLDOWN")
        val rng = Random(now.epochSecond)
        val (winner, rounds) = simulateBattle(mine, theirs, rng)
        when (winner) {
            "a" -> applyBattleResult(c, initiatorId, targetId, now)
            "b" -> applyBattleResult(c, targetId, initiatorId, now)
            else -> { savePet(c, mine.copy(lastBattleAt = now)); savePet(c, theirs.copy(lastBattleAt = now)) }
        }
        val text = battleText(mine, theirs, winner, rounds)
        val updated = petJson(loadPet(c, initiatorId)!!, ownerName(c, initiatorId), detailed = true, message = text)
        val mutable = updated.toMutableMap()
        mutable["winner"] = JsonPrimitive(winner)
        mutable["battleText"] = JsonPrimitive(text)
        JsonObject(mutable)
    }

    fun rankedBattle(userId: UUID): JsonObject = db.tx { c ->
        val mine = loadPet(c, userId) ?: throw ServiceException(404, "У вас нет питомца — заведите его")
        battleBlocked(mine)?.let { throw ServiceException(400, "Ваш питомец: $it.") }
        val now = Instant.now()
        val left = BATTLE_COOLDOWN_SEC - Duration.between(mine.lastBattleAt ?: Instant.EPOCH, now).seconds
        if (left > 0) throw ServiceException(429, "Бой будет доступен через ${humanLeft(left)}.", "PET_COOLDOWN")
        val todayStart = Instant.now().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
        val candidates = c.query(
            """select p.user_id from user_pets p
               where p.user_id <> ? and p.alive = true and abs(p.level - ?) <= 2
                 and not exists (select 1 from pet_battles b where b.challenger_id = ? and b.opponent_id = p.user_id and b.created_at >= ?)
               order by abs(p.level - ?), random() limit 1""",
            userId, mine.level, userId, java.sql.Timestamp.from(todayStart), mine.level,
        ) { it.uuid("user_id") }
        val targetId = candidates.firstOrNull() ?: c.query(
            "select user_id from user_pets where user_id <> ? and alive = true order by abs(level - ?), random() limit 1",
            userId, mine.level,
        ) { it.uuid("user_id") }.firstOrNull() ?: throw ServiceException(404, "Соперников пока нет — заведите питомцев другим участникам.")
        val theirs = loadPet(c, targetId) ?: throw ServiceException(404, "Соперник уже недоступен")
        battleBlocked(theirs)?.let { throw ServiceException(400, "Питомец соперника: $it.") }
        val rng = Random(now.epochSecond + 7)
        val (winner, rounds) = simulateBattle(mine, theirs, rng)
        when (winner) {
            "a" -> applyBattleResult(c, userId, targetId, now)
            "b" -> applyBattleResult(c, targetId, userId, now)
            else -> { savePet(c, mine.copy(lastBattleAt = now)); savePet(c, theirs.copy(lastBattleAt = now)) }
        }
        val text = buildString {
            append(battleText(mine, theirs, winner, rounds))
            append("\n\nЭто рейтинговый бой по планам. Ждать, пока соперник зайдёт, не нужно.")
        }
        val updated = petJson(loadPet(c, userId)!!, ownerName(c, userId), detailed = true, message = text)
        val mutable = updated.toMutableMap()
        mutable["winner"] = JsonPrimitive(winner)
        mutable["battleText"] = JsonPrimitive(text)
        JsonObject(mutable)
    }

    private fun leaderboardRows(c: Connection): List<JsonObject> = c.query(
        """select p.user_id, p.species, p.name, p.level, p.battles_won, p.battles_losses, p.alive,
                  coalesce(pr.display_name, pr.username) as owner
           from user_pets p join profiles pr on pr.id = p.user_id
           order by (p.level * 5 + p.battles_won * 10 - p.battles_losses * 3) desc, p.battles_won desc, p.level desc, pr.username
           limit 10""",
    ) { rs ->
        val level = rs.getInt("level"); val wins = rs.getInt("battles_won"); val losses = rs.getInt("battles_losses")
        val sp = speciesOf(rs.getString("species"))
        buildJsonObject {
            put("userId", rs.uuid("user_id").toString())
            put("owner", rs.getString("owner"))
            put("species", rs.getString("species"))
            put("emoji", sp.emoji)
            put("name", rs.getString("name"))
            put("level", level)
            put("wins", wins); put("losses", losses)
            put("alive", rs.getBoolean("alive"))
            put("rating", ratingOf(level, wins, losses))
        }
    }

    fun leaderboardText(c: Connection): String {
        val rows = leaderboardRows(c)
        if (rows.isEmpty()) return "🏆 Рейтинг питомцев\n\nПока ни у кого нет питомцев — заведите первого в настройках «Тамагочи»."
        val medals = listOf("🥇", "🥈", "🥉", "4️⃣", "5️⃣", "6️⃣", "7️⃣", "8️⃣", "9️⃣", "🔟")
        val lines = rows.mapIndexed { i, row ->
            val emoji = row["emoji"]?.jsonPrimitive?.contentOrNull ?: "🐾"
            val name = row["name"]?.jsonPrimitive?.contentOrNull ?: "Питомец"
            val owner = row["owner"]?.jsonPrimitive?.contentOrNull ?: "—"
            val level = row["level"]?.jsonPrimitive?.contentOrNull ?: "1"
            val rating = row["rating"]?.jsonPrimitive?.contentOrNull ?: "0"
            val wins = row["wins"]?.jsonPrimitive?.contentOrNull ?: "0"
            val losses = row["losses"]?.jsonPrimitive?.contentOrNull ?: "0"
            "${medals.getOrElse(i) { "${i + 1}." }} $emoji $name · $owner · ур. $level · рейтинг $rating · бои $wins/$losses"
        }
        return ("🏆 Рейтинг питомцев\n\n" + lines.joinToString("\n\n")).trimEnd()
    }

    fun leaderboard(userId: UUID): JsonObject = db.tx { c ->
        val mine = loadPet(c, userId)
        buildJsonObject {
            put("entries", buildJsonArray { leaderboardRows(c).forEach { add(it) } })
            put("text", JsonPrimitive(leaderboardText(c)))
            put("my", if (mine != null) petJson(mine, null, detailed = false) else buildJsonObject { })
        }
    }

    fun cardText(p: Pet, ownerLabel: String = "", detailed: Boolean = false): String {
        val sp = speciesOf(p.species)
        val lines = ArrayList<String>()
        if (!p.alive) {
            lines += "${sp.emoji} ${p.name} — питомца больше нет"
            lines += "Он был ${sp.title.lowercase()}, ${stageOf(p.level)} · ур. ${p.level}."
            return lines.joinToString("\n")
        }
        lines += "${sp.emoji} ${p.name} · ${sp.title} · ур. ${p.level} (${stageOf(p.level)})"
        if (ownerLabel.isNotBlank()) lines += "Питомец $ownerLabel"
        lines += "Настроение: ${moodOf(p)} · здоровье: ${healthStatus(p)}"
        if (detailed) {
            lines += ""
            lines += "🍖 Сытость: ${bar(p.food)} ${p.food.roundToInt()}"
            lines += "🎾 Настроение: ${bar(p.joy)} ${p.joy.roundToInt()}"
            lines += "🧼 Чистота: ${bar(p.clean)} ${p.clean.roundToInt()}"
            lines += "⚡ Силы: ${bar(p.energy)} ${p.energy.roundToInt()}"
            lines += "❤️ Здоровье: ${bar(p.health)} ${p.health.roundToInt()}"
            lines += ""
            lines += "⭐ Опыт: ${p.xp}/${nextLevelXp(p.level)} · ⚔️ бои: ${p.wins}/${p.losses} · рейтинг: ${ratingOf(p.level, p.wins, p.losses)}"
            val vac = p.vacationUntil?.let { Duration.between(Instant.now(), it).seconds }?.coerceAtLeast(0) ?: 0
            if (vac > 0) lines += "🏖 На передержке ещё ${humanLeft(vac)} — статы не убывают."
            if (p.dailyStreak > 1) lines += "🔥 Серия заходов: ${p.dailyStreak} дн."
        } else {
            lines += "❤️ ${p.health.roundToInt()} · 🍖 ${p.food.roundToInt()} · 🍀 рейтинг ${ratingOf(p.level, p.wins, p.losses)} · ⚔️ ${p.wins}/${p.losses}"
        }
        if (!p.sickKind.isNullOrBlank()) lines += "🤒 Болеет: ${SICKNESS[p.sickKind] ?: "болезнь"}. Нужно «💊 Лечить»."
        if (p.health < 30) lines += "⚠️ Здоровье на низком уровне — питомец может уйти."
        return lines.joinToString("\n")
    }

    data class PetChatMessage(val text: String, val replyText: String?)

    fun petChatMessage(userId: UUID, detailed: Boolean = false): PetChatMessage = db.tx { c ->
        val pet = loadPet(c, userId) ?: return@tx PetChatMessage("🐾 У вас пока нет питомца. Заведите его в «Настройки → Тамагочи».", null)
        val username = c.queryOne("select username from profiles where id = ?", userId) { it.getString("username") }.orEmpty()
        PetChatMessage(cardText(pet, if (username.isNotBlank()) "@$username" else "", detailed), null)
    }

    fun petLeaderboardChat(): String = db.tx { c -> leaderboardText(c) }
}
