package chat.convert.backend.repo

import chat.convert.backend.api.DeviceRequest
import chat.convert.backend.api.NotificationDto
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
import kotlinx.serialization.json.JsonObject
import java.util.UUID

class NotificationsRepository(private val db: Db) {

    fun list(userId: UUID): List<NotificationDto> = db.readOnly { c ->
        c.query(
            """select n.id, n.type, n.actor_id, n.conversation_id, n.message_id, n.content, n.action_data, n.read_at, n.created_at,
                      p.username as actor_username, p.display_name as actor_display_name,
                      conv.name as conversation_name
               from notifications n
               left join profiles p on p.id = n.actor_id
               left join conversations conv on conv.id = n.conversation_id
               where n.user_id = ? and n.deleted_at is null
               order by n.created_at desc limit 100""",
            userId,
        ) { rs ->
            NotificationDto(
                id = rs.uuid("id").toString(),
                type = rs.getString("type"),
                actorId = rs.uuidOrNull("actor_id")?.toString(),
                actorUsername = rs.strOrNull("actor_username"),
                actorDisplayName = rs.strOrNull("actor_display_name"),
                conversationId = rs.uuidOrNull("conversation_id")?.toString(),
                conversationName = rs.strOrNull("conversation_name"),
                messageId = rs.uuidOrNull("message_id")?.toString(),
                content = rs.strOrNull("content"),
                actionData = rs.strOrNull("action_data")?.let { runCatching { appJson.parseToJsonElement(it) as? JsonObject }.getOrNull() },
                read = rs.instantOrNull("read_at") != null,
                createdAt = rs.instant("created_at").toString(),
            )
        }
    }

    fun markRead(userId: UUID, notificationId: UUID): Boolean = db.tx { c ->
        val updated = c.exec("update notifications set read_at = coalesce(read_at, now()) where id = ? and user_id = ? and deleted_at is null", notificationId, userId)
        if (updated == 0) throw ServiceException(404, "Уведомление не найдено")
        true
    }

    fun markAllRead(userId: UUID): Int = db.tx { c ->
        c.exec("update notifications set read_at = now() where user_id = ? and read_at is null and deleted_at is null", userId)
    }

    fun delete(userId: UUID, notificationId: UUID): Boolean = db.tx { c ->
        c.exec("update notifications set deleted_at = now() where id = ? and user_id = ?", notificationId, userId)
        true
    }

    fun unreadCount(userId: UUID): Int = db.readOnly { c ->
        c.queryOne("select count(*) as c from notifications where user_id = ? and read_at is null and deleted_at is null", userId) { it.getInt("c") } ?: 0
    }

    fun registerDevice(userId: UUID, request: DeviceRequest) {
        if (request.platform !in setOf("android", "windows", "web", "unknown")) throw ServiceException(400, "Недопустимая платформа")
        val deviceName = request.deviceName?.take(120)
        val pushToken = request.pushToken?.trim()?.takeIf { it.isNotEmpty() }?.take(512)
        db.tx { c ->
            // Older clients registered without a push token on every login, producing duplicate rows
            // for the same physical device. Keep only the freshest tokenless row for this device.
            c.exec(
                """delete from user_devices
                   where user_id = ? and platform = ? and coalesce(device_name, '') = coalesce(?, '')
                     and (push_token is null or push_token = '')
                     and id <> (
                         select id from user_devices d
                         where d.user_id = ? and d.platform = ? and coalesce(d.device_name, '') = coalesce(?, '')
                           and (d.push_token is null or d.push_token = '')
                         order by d.last_seen_at desc, d.created_at desc limit 1
                     )""",
                userId, request.platform, deviceName, userId, request.platform, deviceName,
            )
            if (pushToken == null) {
                val updated = c.exec(
                    """update user_devices set last_seen_at = now()
                       where user_id = ? and platform = ? and coalesce(device_name, '') = coalesce(?, '')
                         and (push_token is null or push_token = '')""",
                    userId, request.platform, deviceName,
                )
                if (updated == 0) {
                    c.exec("insert into user_devices (user_id, platform, device_name) values (?, ?, ?)", userId, request.platform, deviceName)
                }
            } else {
                val tokenExists = c.queryOne(
                    "select id from user_devices where user_id = ? and push_token = ?",
                    userId, pushToken,
                ) { true } == true
                if (tokenExists) {
                    c.exec(
                        """delete from user_devices
                           where user_id = ? and platform = ? and coalesce(device_name, '') = coalesce(?, '')
                             and (push_token is null or push_token = '')""",
                        userId, request.platform, deviceName,
                    )
                    c.exec(
                        "update user_devices set platform = ?, device_name = ?, last_seen_at = now() where user_id = ? and push_token = ?",
                        request.platform, deviceName, userId, pushToken,
                    )
                } else {
                    val updated = c.exec(
                        """update user_devices set push_token = ?, platform = ?, device_name = ?, last_seen_at = now()
                           where id = (
                               select id from user_devices
                               where user_id = ? and platform = ? and coalesce(device_name, '') = coalesce(?, '')
                                 and (push_token is null or push_token = '')
                               order by last_seen_at desc, created_at desc limit 1
                           )""",
                        pushToken, request.platform, deviceName, userId, request.platform, deviceName,
                    )
                    if (updated == 0) {
                        c.exec(
                            "insert into user_devices (user_id, platform, device_name, push_token, last_seen_at) values (?, ?, ?, ?, now())",
                            userId, request.platform, deviceName, pushToken,
                        )
                    }
                }
            }
        }
    }

    /** Push tokens for a user (platform + token). Empty when no device registered a token. */
    fun pushTargets(userId: UUID): List<Pair<String, String>> = db.readOnly { c ->
        c.query("select platform, push_token from user_devices where user_id = ? and push_token is not null and push_token <> '' order by last_seen_at desc limit 20", userId) {
            it.getString("platform") to it.getString("push_token")
        }
    }

    fun listDevices(userId: UUID): List<chat.convert.backend.api.DeviceDto> = db.readOnly { c ->
        c.query(
            "select id, platform, device_name, push_token is not null as has_push, last_seen_at, created_at from user_devices where user_id = ? order by last_seen_at desc limit 50",
            userId,
        ) { rs ->
            chat.convert.backend.api.DeviceDto(
                id = rs.getObject("id").toString(),
                platform = rs.getString("platform"),
                deviceName = rs.getString("device_name"),
                hasPushToken = rs.getBoolean("has_push"),
                lastSeenAt = rs.getTimestamp("last_seen_at").toInstant().toString(),
                createdAt = rs.getTimestamp("created_at").toInstant().toString(),
            )
        }
    }

    /** Removes one of the caller's own devices (and therefore its push token). Other users' devices are never touched. */
    fun deleteDevice(userId: UUID, deviceId: UUID): Boolean = db.tx { c ->
        c.exec("delete from user_devices where id = ? and user_id = ?", deviceId, userId)
        true
    }
}

class AchievementsRepository(private val db: Db) {
    fun get(userId: UUID): Map<String, chat.convert.backend.api.AchievementDto> = db.readOnly { c ->
        c.query("select achievement_id, progress, unlocked_at from user_achievements where user_id = ?", userId) { rs ->
            chat.convert.backend.api.AchievementDto(
                achievementId = rs.getString("achievement_id"),
                progress = rs.getInt("progress"),
                isUnlocked = rs.instantOrNull("unlocked_at") != null,
                unlockedAt = rs.instantOrNull("unlocked_at")?.toString(),
            )
        }.associateBy { it.achievementId }
    }

    /**
     * Recomputes data-driven achievements from the database (messages, reactions, favorites, pins, groups,
     * friends, reads, streak, etc.) and persists max progress / unlock timestamps. Text-only or client-detected
     * achievements (beacon, perfect_taste, paradox, new_year_miracle) are left to /unlock and /progress.
     */
    fun sync(userId: UUID, touchActivity: Boolean = true): Map<String, chat.convert.backend.api.AchievementDto> {
        val streak = if (touchActivity) runCatching { activity(userId).currentStreak }.getOrDefault(0) else 0
        val metrics = db.readOnly { c ->
            val m = mutableMapOf<String, Int>()

            val msg = c.queryOne(
                """select
                     count(*) as total_all,
                     count(*) filter (where deleted_at is null) as total,
                     count(*) filter (where deleted_at is null and type = 'voice') as voice,
                     count(*) filter (where deleted_at is null and type = 'image') as images,
                     count(*) filter (where deleted_at is null and type = 'file') as files,
                     count(distinct reply_to_id) filter (where deleted_at is null and reply_to_id is not null) as replies,
                     count(*) filter (where deleted_at is not null and deleted_at <= created_at + interval '2 seconds') as quick_deleted,
                     count(*) filter (where deleted_at is null and extract(hour from created_at) >= 2 and extract(hour from created_at) < 5) as night,
                     count(distinct conversation_id) filter (where deleted_at is null) as convs
                   from messages where sender_id = ?""",
                userId,
            ) {
                listOf(
                    it.getInt("total_all") to "total_all",
                    it.getInt("total") to "total",
                    it.getInt("voice") to "voice",
                    it.getInt("images") to "images",
                    it.getInt("files") to "files",
                    it.getInt("replies") to "replies",
                    it.getInt("quick_deleted") to "quick_deleted",
                    it.getInt("night") to "night",
                    it.getInt("convs") to "convs",
                )
            }.orEmpty().forEach { (v, k) -> m[k] = v }

            val ninja = c.queryOne(
                """select count(*) as cnt from messages m
                   where m.sender_id = ? and m.deleted_at is not null
                     and not exists (select 1 from message_reads r where r.message_id = m.id and r.user_id is distinct from ?)
                     and not exists (select 1 from message_reactions rr where rr.message_id = m.id)""",
                userId, userId,
            ) { it.getInt("cnt") } ?: 0
            if (ninja > 0) m["ninja"] = 1

            val old = c.queryOne(
                """select count(*) as cnt from messages m
                   join conversation_members cm on cm.conversation_id = m.conversation_id and cm.user_id = ? and cm.left_at is null
                   where m.created_at < now() - interval '1 year' and m.deleted_at is null""",
                userId,
            ) { it.getInt("cnt") } ?: 0
            if (old > 0) m["nostalgia"] = 1

            val speed = c.queryOne(
                """select coalesce(max(cnt), 0) as cnt from (
                     select count(*) over (order by created_at range between interval '15 seconds' preceding and current row) as cnt
                     from (select created_at from messages where sender_id = ? and deleted_at is null order by created_at desc limit 200) recent
                   ) t""",
                userId,
            ) { it.getInt("cnt") } ?: 0
            m["speed"] = speed

            val readGroup = c.queryOne(
                """select count(*) as cnt from message_reads r
                   join messages m on m.id = r.message_id
                   join conversations c on c.id = m.conversation_id
                   where r.user_id = ? and m.sender_id is distinct from ? and m.deleted_at is null and c.type = 'group'""",
                userId, userId,
            ) { it.getInt("cnt") } ?: 0
            m["read_group"] = readGroup

            val conv = c.queryOne(
                """select
                     (select count(*) from conversations where created_by = ? and type = 'group' and deleted_at is null) as groups_created,
                     (select count(distinct cm.user_id) from conversation_members cm join conversations c on c.id = cm.conversation_id
                        where c.created_by = ? and c.type = 'group' and c.deleted_at is null and cm.user_id <> ? and cm.left_at is null) as invited,
                     (select count(*) from pinned_messages where pinned_by = ?) as pins,
                     (select count(*) from notifications where actor_id = ? and type = 'room_invite') as rescues""",
                userId, userId, userId, userId, userId,
            ) {
                listOf(
                    it.getInt("groups_created") to "groups_created",
                    it.getInt("invited") to "invited",
                    it.getInt("pins") to "pins",
                    it.getInt("rescues") to "rescues",
                )
            }.orEmpty().forEach { (v, k) -> m[k] = v }

            val favorites = c.queryOne(
                """select count(*) as cnt from messages m
                   join conversation_members cm on cm.conversation_id = m.conversation_id and cm.user_id = ? and cm.is_favorites
                   where m.sender_id = ? and m.deleted_at is null""",
                userId, userId,
            ) { it.getInt("cnt") } ?: 0
            m["favorites"] = favorites

            val react = c.queryOne(
                """select
                     (select count(distinct emoji) from message_reactions where user_id = ?) as distinct_emojis,
                     (select coalesce(max(cnt), 0) from (
                        select count(*) cnt from message_reactions mr join messages m on m.id = mr.message_id
                        where m.sender_id = ? and m.deleted_at is null group by mr.message_id
                     ) t) as max_received,
                     (select coalesce(max(cnt), 0) from (
                        select count(*) cnt from message_reactions mr join messages m on m.id = mr.message_id
                        where mr.user_id = ? group by m.conversation_id
                     ) t) as max_given_room""",
                userId, userId, userId,
            ) {
                listOf(
                    it.getInt("distinct_emojis") to "distinct_emojis",
                    it.getInt("max_received") to "max_received",
                    it.getInt("max_given_room") to "max_given_room",
                )
            }.orEmpty().forEach { (v, k) -> m[k] = v }

            val videos = c.queryOne(
                """select coalesce(max(cnt), 0) as cnt from (
                     select count(*) cnt from messages
                     where sender_id = ? and deleted_at is null and type in ('video', 'video_note')
                     group by conversation_id
                   ) t""",
                userId,
            ) { it.getInt("cnt") } ?: 0
            m["max_video_circle"] = videos

            val friends = c.queryOne(
                """select
                     (select count(*) from (
                        select addressee_id as fid from friendships where requester_id = ? and status = 'accepted'
                        union
                        select requester_id as fid from friendships where addressee_id = ? and status = 'accepted'
                     ) local_friends) as local_count,
                     (select count(*) from federated_friendships where owner_user_id = ? and status = 'accepted') as remote_count""",
                userId, userId, userId,
            ) { it.getInt("local_count") to it.getInt("remote_count") } ?: (0 to 0)
            m["friends"] = friends.first + friends.second

            val games = c.queryOne(
                """select
                     coalesce(sum(points), 0) as total,
                     coalesce(sum(points) filter (where kind = 'anagram'), 0) as anagram,
                     coalesce(sum(points) filter (where kind = 'quiz'), 0) as quiz,
                     coalesce(sum(points) filter (where kind = 'crocodile'), 0) as crocodile
                   from room_game_scores where user_id = ?""",
                userId,
            ) {
                listOf(
                    it.getInt("total") to "game_total",
                    it.getInt("anagram") to "game_anagram",
                    it.getInt("quiz") to "game_quiz",
                    it.getInt("crocodile") to "game_crocodile",
                )
            }.orEmpty().forEach { (v, k) -> m[k] = v }

            val pet = c.queryOne(
                """select level, battles_won, battles_losses, daily_streak, care_count
                   from user_pets where user_id = ?""",
                userId,
            ) {
                listOf(
                    it.getInt("level") to "pet_level",
                    it.getInt("battles_won") to "pet_wins",
                    it.getInt("battles_losses") to "pet_losses",
                    it.getInt("daily_streak") to "pet_streak",
                    it.getInt("care_count") to "pet_care",
                )
            }
            if (pet != null) {
                pet.forEach { (v, k) -> m[k] = v }
                m["pet_owner"] = 1
                val level = pet.first { it.second == "pet_level" }.first
                val wins = pet.first { it.second == "pet_wins" }.first
                val losses = pet.first { it.second == "pet_losses" }.first
                m["pet_rating"] = (level * 5 + wins * 10 - losses * 3).coerceAtLeast(0)
            }
            if (touchActivity) m["streak"] = streak
            m
        }

        val computed = mapOf(
            "first_message" to ((if ((metrics["total_all"] ?: 0) > 0) 1 else 0)),
            "voice_master" to (metrics["voice"] ?: 0),
            "reaction_brain" to (metrics["distinct_emojis"] ?: 0),
            "soul_of_party" to (metrics["groups_created"] ?: 0),
            "magnet" to (metrics["invited"] ?: 0),
            "popular_person" to (metrics["max_received"] ?: 0),
            "rescuer" to (metrics["rescues"] ?: 0),
            "silent_listener" to (metrics["read_group"] ?: 0),
            "initiator" to (metrics["convs"] ?: 0),
            "chatterbox" to (metrics["total"] ?: 0),
            "night_owl" to (if ((metrics["night"] ?: 0) > 0) 1 else 0),
            "speed_shooter" to (metrics["speed"] ?: 0),
            "quote_king" to (metrics["replies"] ?: 0),
            "history_keeper" to (metrics["pins"] ?: 0),
            "photographer" to (metrics["images"] ?: 0),
            "reactor" to (metrics["max_given_room"] ?: 0),
            "documentalist" to (metrics["files"] ?: 0),
            "collector" to (metrics["favorites"] ?: 0),
            "self_director" to (metrics["max_video_circle"] ?: 0),
            "oops_all" to (if ((metrics["quick_deleted"] ?: 0) > 0) 1 else 0),
            "chips_pretzel" to (metrics["friends"] ?: 0),
            "ninja" to (metrics["ninja"] ?: 0),
            "nostalgia" to (metrics["nostalgia"] ?: 0),
            "striker" to (metrics["streak"] ?: 0),
            "first_game_point" to (if ((metrics["game_total"] ?: 0) > 0) 1 else 0),
            "word_wizard" to (metrics["game_anagram"] ?: 0),
            "quiz_erudite" to (metrics["game_quiz"] ?: 0),
            "crocodile_actor" to (metrics["game_crocodile"] ?: 0),
            "game_champion" to (metrics["game_total"] ?: 0),
            "pet_owner" to (metrics["pet_owner"] ?: 0),
            "pet_caretaker" to (metrics["pet_care"] ?: 0),
            "pet_growth" to (metrics["pet_level"] ?: 0),
            "pet_fighter" to (metrics["pet_wins"] ?: 0),
            "pet_arena_legend" to (metrics["pet_rating"] ?: 0),
            "pet_streak" to (metrics["pet_streak"] ?: 0),
        )

        db.tx { c ->
            computed.forEach { (id, raw) ->
                val max = MAX_PROGRESS[id] ?: return@forEach
                val value = raw.coerceIn(0, max)
                val row = c.queryOne(
                    """insert into user_achievements (user_id, achievement_id, progress, unlocked_at)
                       values (?, ?, ?, case when ? >= ? then now() else null end)
                       on conflict (user_id, achievement_id) do update set
                         progress = greatest(user_achievements.progress, excluded.progress),
                         unlocked_at = case
                           when user_achievements.unlocked_at is not null then user_achievements.unlocked_at
                           when greatest(user_achievements.progress, excluded.progress) >= ? then now()
                           else null
                         end
                       returning achievement_id, progress, unlocked_at""",
                    userId, id, value, value, max, max,
                ) { Triple(it.getString("achievement_id"), it.getInt("progress"), it.instantOrNull("unlocked_at")) }
                row
            }
        }
        return get(userId)
    }

    fun progress(userId: UUID, achievementId: String, increment: Int): chat.convert.backend.api.AchievementDto {
        validateId(achievementId)
        val max = MAX_PROGRESS[achievementId] ?: 1
        val inc = increment.coerceIn(1, 1000)
        return db.tx { c ->
            val row = c.queryOne(
                """insert into user_achievements (user_id, achievement_id, progress, unlocked_at) values (?, ?, least(?, ?), case when ? >= ? then now() else null end)
                   on conflict (user_id, achievement_id) do update set
                     progress = least(?, greatest(user_achievements.progress, 0) + excluded.progress),
                     unlocked_at = coalesce(user_achievements.unlocked_at, case when least(?, greatest(user_achievements.progress, 0) + excluded.progress) >= ? then now() else null end)
                   returning achievement_id, progress, unlocked_at""",
                userId, achievementId, inc, max, inc, max, max, max, max,
            ) { Triple(it.getString("achievement_id"), it.getInt("progress"), it.instantOrNull("unlocked_at")) }!!
            chat.convert.backend.api.AchievementDto(row.first, row.second, row.third != null, row.third?.toString())
        }
    }

    fun unlock(userId: UUID, achievementId: String): chat.convert.backend.api.AchievementDto {
        validateId(achievementId)
        val max = MAX_PROGRESS[achievementId] ?: 1
        return db.tx { c ->
            val row = c.queryOne(
                """insert into user_achievements (user_id, achievement_id, progress, unlocked_at) values (?, ?, ?, now())
                   on conflict (user_id, achievement_id) do update set
                     progress = greatest(user_achievements.progress, excluded.progress),
                     unlocked_at = coalesce(user_achievements.unlocked_at, now())
                   returning achievement_id, progress, unlocked_at""",
                userId, achievementId, max,
            ) { Triple(it.getString("achievement_id"), it.getInt("progress"), it.instantOrNull("unlocked_at")) }!!
            chat.convert.backend.api.AchievementDto(row.first, row.second, true, row.third?.toString())
        }
    }

    fun stats(userId: UUID): chat.convert.backend.api.AchievementStatsDto = db.readOnly { c ->
        c.queryOne(
            """select
                 count(*) filter (where m.deleted_at is null) as total,
                 count(*) filter (where m.type = 'voice' and m.deleted_at is null) as voice,
                 count(*) filter (where m.type in ('video', 'video_note') and m.deleted_at is null) as video,
                 count(*) filter (where m.type = 'image' and m.deleted_at is null) as images,
                 count(*) filter (where m.type = 'file' and m.deleted_at is null) as files,
                 count(*) filter (where m.reply_to_id is not null and m.deleted_at is null) as replies
               from messages m where m.sender_id = ?""",
            userId,
        ) {
            chat.convert.backend.api.AchievementStatsDto(
                totalMessages = it.getInt("total"),
                voiceMessages = it.getInt("voice"),
                videoMessages = it.getInt("video"),
                images = it.getInt("images"),
                files = it.getInt("files"),
                replies = it.getInt("replies"),
            )
        } ?: chat.convert.backend.api.AchievementStatsDto()
    }

    fun activity(userId: UUID): chat.convert.backend.api.StreakDto = db.tx { c ->
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
        val previous = c.queryOne("select current_streak, longest_streak, last_activity_date from user_activity_streaks where user_id = ? for update", userId) {
            Triple(it.getInt("current_streak"), it.getInt("longest_streak"), it.getDate("last_activity_date")?.toLocalDate())
        }
        val current = when {
            previous == null -> 1
            previous.third == today -> previous.first
            previous.third == today.minusDays(1) -> previous.first + 1
            else -> 1
        }
        val longest = maxOf(previous?.second ?: 0, current)
        c.exec(
            """insert into user_activity_streaks (user_id, current_streak, longest_streak, last_activity_date) values (?, ?, ?, ?)
               on conflict (user_id) do update set current_streak = excluded.current_streak, longest_streak = excluded.longest_streak, last_activity_date = excluded.last_activity_date""",
            userId, current, longest, java.sql.Date.valueOf(today),
        )
        chat.convert.backend.api.StreakDto(current, longest, today.toString())
    }

    private fun validateId(id: String) {
        if (id !in VALID_IDS) throw ServiceException(400, "Неизвестное достижение")
    }

    companion object {
        val MAX_PROGRESS: Map<String, Int> = linkedMapOf(
            "first_message" to 1,
            "voice_master" to 250,
            "reaction_brain" to 10,
            "soul_of_party" to 1,
            "magnet" to 10,
            "popular_person" to 20,
            "rescuer" to 1,
            "silent_listener" to 1000,
            "initiator" to 10,
            "chatterbox" to 10000,
            "night_owl" to 1,
            "speed_shooter" to 10,
            "quote_king" to 300,
            "history_keeper" to 20,
            "photographer" to 500,
            "reactor" to 500,
            "documentalist" to 200,
            "collector" to 100,
            "self_director" to 50,
            "oops_all" to 1,
            "paradox" to 1,
            "chips_pretzel" to 50,
            "ninja" to 1,
            "nostalgia" to 1,
            "beacon" to 1,
            "perfect_taste" to 1,
            "striker" to 30,
            "new_year_miracle" to 1,
            "first_game_point" to 1,
            "word_wizard" to 10,
            "quiz_erudite" to 25,
            "crocodile_actor" to 10,
            "game_champion" to 50,
            "pet_owner" to 1,
            "pet_caretaker" to 10,
            "pet_growth" to 5,
            "pet_fighter" to 5,
            "pet_arena_legend" to 100,
            "pet_streak" to 7,
        )
        val VALID_IDS: Set<String> = MAX_PROGRESS.keys
    }
}
