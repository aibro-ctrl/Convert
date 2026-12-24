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

    fun progress(userId: UUID, achievementId: String, increment: Int): chat.convert.backend.api.AchievementDto {
        validateId(achievementId)
        val inc = increment.coerceIn(1, 1000)
        return db.tx { c ->
            val row = c.queryOne(
                """insert into user_achievements (user_id, achievement_id, progress) values (?, ?, ?)
                   on conflict (user_id, achievement_id) do update set progress = user_achievements.progress + excluded.progress
                   returning achievement_id, progress, unlocked_at""",
                userId, achievementId, inc,
            ) { Triple(it.getString("achievement_id"), it.getInt("progress"), it.instantOrNull("unlocked_at")) }!!
            chat.convert.backend.api.AchievementDto(row.first, row.second.coerceAtMost(1_000_000), row.third != null, row.third?.toString())
        }
    }

    fun unlock(userId: UUID, achievementId: String): chat.convert.backend.api.AchievementDto {
        validateId(achievementId)
        return db.tx { c ->
            val row = c.queryOne(
                """insert into user_achievements (user_id, achievement_id, progress, unlocked_at) values (?, ?, 1, now())
                   on conflict (user_id, achievement_id) do update set unlocked_at = coalesce(user_achievements.unlocked_at, now())
                   returning achievement_id, progress, unlocked_at""",
                userId, achievementId,
            ) { Triple(it.getString("achievement_id"), it.getInt("progress"), it.instantOrNull("unlocked_at")) }!!
            chat.convert.backend.api.AchievementDto(row.first, row.second, true, row.third?.toString())
        }
    }

    fun stats(userId: UUID): chat.convert.backend.api.AchievementStatsDto = db.readOnly { c ->
        c.queryOne(
            """select
                 count(*) filter (where m.deleted_at is null) as total,
                 count(*) filter (where m.type = 'voice' and m.deleted_at is null) as voice,
                 count(*) filter (where m.type = 'video' and m.deleted_at is null) as video,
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
        val VALID_IDS: Set<String> = setOf(
            "first_message", "voice_master", "reaction_brain", "soul_of_party", "magnet", "popular_person",
            "rescuer", "silent_listener", "initiator", "chatterbox", "night_owl", "speed_shooter",
            "quote_king", "history_keeper", "photographer", "reactor", "documentalist", "collector",
            "self_director", "oops_all", "paradox", "chips_pretzel", "ninja", "nostalgia", "beacon",
            "perfect_taste", "striker", "new_year_miracle",
        )
    }
}
