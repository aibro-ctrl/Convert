package chat.convert.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Optional FCM receiver. Active only when google-services.json was supplied by the project owner.
 * Messages sent while the app is killed are delivered through FCM data/notification payloads.
 */
class ConvertMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        getSharedPreferences("convert_push", MODE_PRIVATE).edit().putString("fcm_token", token).apply()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val title = message.notification?.title ?: message.data["title"] ?: "Convert"
        val body = message.notification?.body ?: message.data["body"] ?: "Новое сообщение"
        val callId = message.data["callId"]
        showNotification(title, body, callId != null)
    }

    private fun showNotification(title: String, body: String, isCall: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = if (isCall) "convert_calls_v2" else "convert_messages_v2"
        manager.createNotificationChannel(
            NotificationChannel(channelId, if (isCall) "Звонки Конверт" else "Сообщения Конверт", NotificationManager.IMPORTANCE_HIGH),
        )
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(chat.convert.app.R.drawable.ic_convert_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .apply { if (isCall) setOngoing(true).setCategory(NotificationCompat.CATEGORY_CALL) }
            .build()
        val notificationId = if (isCall) 77012 else System.currentTimeMillis().toInt()
        runCatching { NotificationManagerCompat.from(this).notify(notificationId, notification) }
    }
}
