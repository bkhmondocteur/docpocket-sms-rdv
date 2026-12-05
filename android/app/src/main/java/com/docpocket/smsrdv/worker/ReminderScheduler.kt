package com.docpocket.smsrdv.worker

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.docpocket.smsrdv.MainActivity
import com.docpocket.smsrdv.data.local.AppointmentEntity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

sealed class SendEligibility {
    data class Eligible(val appointmentTimeMs: Long, val reminderTimeMs: Long) : SendEligibility()
    data class Rejected(val reason: String, val isTooEarly: Boolean = false) : SendEligibility()
}

/**
 * Helper centralisé et strict pour le parsing de date/heure de RDV,
 * la validation anti-envoi prématuré/périmé, et l'armement/annulation des alarmes.
 */
object ReminderScheduler {

    private const val TAG = "ReminderScheduler"
    const val EARLY_TOLERANCE_MS = 120_000L
    const val EXPIRY_GRACE_MS = 2 * 3600_000L

    private val DATE_DMY_REGEX = Regex("""^(\d{1,2})[/-](\d{1,2})[/-](\d{4})$""")
    private val DATE_YMD_REGEX = Regex("""^(\d{4})[/-](\d{1,2})[/-](\d{1,2})$""")
    private val TIME_REGEX = Regex("""^(\d{1,2})[:hH](\d{2})(?::\d{2})?$""")

    /**
     * Parse strictement une date (jj/mm/aaaa, jj-mm-aaaa ou aaaa-mm-jj) et une heure (HH:mm)
     * sans bascule permissive de calendrier (isLenient = false).
     */
    fun parseAppointmentDateTime(dateStr: String, timeStr: String): Date? {
        val cleanDate = dateStr.trim()
        if (cleanDate.isBlank()) return null

        val day: Int
        val month: Int
        val year: Int

        val dmyMatch = DATE_DMY_REGEX.matchEntire(cleanDate)
        val ymdMatch = if (dmyMatch == null) DATE_YMD_REGEX.matchEntire(cleanDate) else null

        when {
            dmyMatch != null -> {
                day = dmyMatch.groupValues[1].toIntOrNull() ?: return null
                month = dmyMatch.groupValues[2].toIntOrNull() ?: return null
                year = dmyMatch.groupValues[3].toIntOrNull() ?: return null
            }
            ymdMatch != null -> {
                year = ymdMatch.groupValues[1].toIntOrNull() ?: return null
                month = ymdMatch.groupValues[2].toIntOrNull() ?: return null
                day = ymdMatch.groupValues[3].toIntOrNull() ?: return null
            }
            else -> return null
        }

        if (year !in 2020..2100 || month !in 1..12 || day !in 1..31) {
            return null
        }

        val cleanTime = timeStr.trim()
        val hour: Int
        val minute: Int
        if (cleanTime.isEmpty()) {
            hour = 9
            minute = 0
        } else {
            val timeMatch = TIME_REGEX.matchEntire(cleanTime) ?: return null
            hour = timeMatch.groupValues[1].toIntOrNull() ?: return null
            minute = timeMatch.groupValues[2].toIntOrNull() ?: return null
            if (hour !in 0..23 || minute !in 0..59) return null
        }

        return try {
            val cal = Calendar.getInstance().apply {
                isLenient = false
                clear()
                set(year, month - 1, day, hour, minute, 0)
                set(Calendar.MILLISECOND, 0)
            }
            cal.time
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Vérifie strictement si un RDV (et éventuellement les métadonnées d'alarme/push)
     * est légitime à envoyer à l'instant [nowMs].
     */
    fun evaluateSendEligibility(
        appointment: AppointmentEntity,
        reminderHours: Long,
        nowMs: Long = System.currentTimeMillis(),
        expectedDateRdv: String? = null,
        expectedHeureRdv: String? = null,
        expectedFirebaseKey: String? = null
    ): SendEligibility {
        if (!expectedFirebaseKey.isNullOrBlank() &&
            !appointment.firebaseKey.isNullOrBlank() &&
            appointment.firebaseKey != expectedFirebaseKey
        ) {
            return SendEligibility.Rejected(
                "firebaseKey différente (attendu=$expectedFirebaseKey, base=${appointment.firebaseKey})"
            )
        }

        if (!expectedDateRdv.isNullOrBlank() &&
            appointment.dateRdv.trim() != expectedDateRdv.trim()
        ) {
            return SendEligibility.Rejected(
                "dateRdv modifiée/incompatibles (attendu=$expectedDateRdv, base=${appointment.dateRdv})"
            )
        }

        if (!expectedHeureRdv.isNullOrBlank() &&
            appointment.heureRdv.trim() != expectedHeureRdv.trim()
        ) {
            return SendEligibility.Rejected(
                "heureRdv modifiée/incompatibles (attendu=$expectedHeureRdv, base=${appointment.heureRdv})"
            )
        }

        return evaluatePayloadEligibility(
            dateRdv = appointment.dateRdv,
            heureRdv = appointment.heureRdv,
            reminderHours = reminderHours,
            nowMs = nowMs
        )
    }

    fun evaluatePayloadEligibility(
        dateRdv: String,
        heureRdv: String,
        reminderHours: Long,
        nowMs: Long = System.currentTimeMillis()
    ): SendEligibility {
        val dt = parseAppointmentDateTime(dateRdv, heureRdv)
            ?: return SendEligibility.Rejected("Date/heure invalide: '$dateRdv' '$heureRdv'")

        val appointmentTime = dt.time
        val safeHours = reminderHours.coerceAtLeast(1L)
        val reminderTime = appointmentTime - (safeHours * 3600_000L)

        if (nowMs < (reminderTime - EARLY_TOLERANCE_MS)) {
            return SendEligibility.Rejected(
                "Trop tôt pour le rappel (RDV=${Date(appointmentTime)}, rappel=${Date(reminderTime)})",
                isTooEarly = true
            )
        }

        if (appointmentTime < (nowMs - EXPIRY_GRACE_MS)) {
            return SendEligibility.Rejected(
                "RDV expiré depuis plus de 2h (${Date(appointmentTime)})"
            )
        }

        return SendEligibility.Eligible(appointmentTime, reminderTime)
    }

    /**
     * Annule toutes les alarmes AlarmManager (requestCode actuel et historiques)
     * ainsi que le job WorkManager exact pour ce RDV.
     */
    fun cancelAppointmentReminders(context: Context, id: Int) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val flagsNoCreate = PendingIntent.FLAG_NO_CREATE or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)

        val requestCodes = listOf(id, id * 100 + 48, id * 10 + 1, id * 10 + 2)
        for (code in requestCodes) {
            try {
                val intent = Intent(appContext, SmsAlarmReceiver::class.java).apply {
                    putExtra("appointment_id", id)
                }
                val pi = PendingIntent.getBroadcast(appContext, code, intent, flagsNoCreate)
                if (pi != null) {
                    alarmManager?.cancel(pi)
                    pi.cancel()
                }
            } catch (_: Exception) {}
        }

        try {
            WorkManager.getInstance(appContext).cancelUniqueWork("reminder_exact_$id")
        } catch (_: Exception) {}
    }

    /**
     * Programme l'alarme exacte + le secours WorkManager avec l'identité du RDV
     * (date/heure attendues) pour empêcher toute réutilisation d'ID obsolète.
     */
    fun scheduleAppointmentReminder(
        context: Context,
        id: Int,
        dateRdv: String,
        heureRdv: String,
        showToast: Boolean = false
    ): Long? {
        val appContext = context.applicationContext
        cancelAppointmentReminders(appContext, id)

        val appointmentDate = parseAppointmentDateTime(dateRdv, heureRdv) ?: return null
        val currentTime = System.currentTimeMillis()
        val appointmentTime = appointmentDate.time
        if (appointmentTime <= currentTime) {
            return null
        }

        val prefs = appContext.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
        val reminderHours = prefs.getInt("reminder_hours", 48).toLong().coerceAtLeast(1L)
        val timeReminder = appointmentTime - (reminderHours * 3600_000L)
        val targetAlarmTime = if (timeReminder > currentTime) timeReminder else appointmentTime

        val intent = Intent(appContext, SmsAlarmReceiver::class.java).apply {
            putExtra("appointment_id", id)
            putExtra("expected_date_rdv", dateRdv.trim())
            putExtra("expected_heure_rdv", heureRdv.trim())
            putExtra("scheduled_target_ms", targetAlarmTime)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val pendingIntent = PendingIntent.getBroadcast(appContext, id, intent, piFlags)

        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val showIntent = PendingIntent.getActivity(
            appContext,
            0,
            Intent(appContext, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )

        try {
            val alarmClockInfo = AlarmManager.AlarmClockInfo(targetAlarmTime, showIntent)
            alarmManager.setAlarmClock(alarmClockInfo, pendingIntent)
            Log.i(TAG, "setAlarmClock armé pour RDV #$id le ${Date(targetAlarmTime)}")
            if (showToast) {
                val timeFormatted = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(targetAlarmTime))
                Handler(Looper.getMainLooper()).post {
                    try {
                        Toast.makeText(
                            appContext,
                            "⏰ Réveil programmé pour $timeFormatted. Vous pouvez verrouiller l'écran.",
                            Toast.LENGTH_LONG
                        ).show()
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAlarmTime, pendingIntent)
                } else {
                    alarmManager.setExact(AlarmManager.RTC_WAKEUP, targetAlarmTime, pendingIntent)
                }
            } catch (_: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, targetAlarmTime, pendingIntent)
                }
            }
        }

        try {
            val delayMs = (targetAlarmTime - currentTime).coerceAtLeast(1000L)
            val workRequest = OneTimeWorkRequestBuilder<ReminderWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setInputData(
                    workDataOf(
                        "appointment_id" to id,
                        "expected_date_rdv" to dateRdv.trim(),
                        "expected_heure_rdv" to heureRdv.trim()
                    )
                )
                .build()
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                "reminder_exact_$id",
                ExistingWorkPolicy.REPLACE,
                workRequest
            )
        } catch (e: Exception) {
            Log.w(TAG, "Erreur WorkManager ciblé: ${e.message}")
        }

        return targetAlarmTime
    }
}
