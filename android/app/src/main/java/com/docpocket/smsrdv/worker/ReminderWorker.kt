package com.docpocket.smsrdv.worker

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.docpocket.smsrdv.data.local.AppDatabase
import com.docpocket.smsrdv.sms.SmsSender

class ReminderWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        private const val TAG = "ReminderWorker"
    }

    override suspend fun doWork(): Result {
        Log.i(TAG, "Exécution du ReminderWorker de secours d'arrière-plan")

        return try {
            val database = AppDatabase.getDatabase(applicationContext)
            val dao = database.appointmentDao()
            val specificId = inputData.getInt("appointment_id", -1)

            val smsSender = SmsSender(applicationContext)

            val prefs = applicationContext.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
            val reminderHours = prefs.getInt("reminder_hours", 48).toLong()
            val expectedDateRdv = inputData.getString("expected_date_rdv")
            val expectedHeureRdv = inputData.getString("expected_heure_rdv")

            if (specificId != -1) {
                // Vérification stricte de la date/heure AVANT tout verrou ou envoi
                val appointment = dao.getAppointmentById(specificId)
                if (appointment == null) {
                    Log.w(TAG, "ReminderWorker ignoré : RDV #$specificId introuvable (probablement supprimé).")
                    ReminderScheduler.cancelAppointmentReminders(applicationContext, specificId)
                    return Result.success()
                }
                if (appointment.smsEnvoye) {
                    Log.d(TAG, "RDV #$specificId déjà envoyé. Ignoré par ReminderWorker.")
                    return Result.success()
                }

                val eligibility = ReminderScheduler.evaluateSendEligibility(
                    appointment = appointment,
                    reminderHours = reminderHours,
                    expectedDateRdv = expectedDateRdv,
                    expectedHeureRdv = expectedHeureRdv
                )
                if (eligibility is SendEligibility.Rejected) {
                    Log.w(TAG, "ReminderWorker BLOQUÉ pour RDV #$specificId (${appointment.nomPatient}) : ${eligibility.reason}")
                    if (eligibility.isTooEarly) {
                        ReminderScheduler.scheduleAppointmentReminder(
                            applicationContext,
                            appointment.id,
                            appointment.dateRdv,
                            appointment.heureRdv,
                            showToast = false
                        )
                    }
                    return Result.success()
                }

                // Envoi d'un RDV spécifique avec verrou atomique
                val claimed = dao.claimAppointmentForSending(specificId)
                if (claimed > 0) {
                    smsSender.sendReminders(listOf(appointment)) { id ->
                        dao.markSmsAsSent(id)
                        appointment.firebaseKey?.let { key ->
                            com.docpocket.smsrdv.firebase.FirebaseSyncManager.markSmsSentInCloud(key)
                        }
                    }
                    Log.i(TAG, "SMS spécifique envoyé pour RDV #$specificId (${appointment.dateRdv} ${appointment.heureRdv})")
                } else {
                    Log.d(TAG, "RDV #$specificId déjà envoyé ou en cours. Ignoré par ReminderWorker.")
                }
            } else {
                // Scan global de secours pour tous les RDV arrivés à échéance (ex: 48h)
                val now = System.currentTimeMillis()
                val unsent = dao.getUnsentAppointments()

                val dueAppointments = unsent.filter { appt ->
                    ReminderScheduler.evaluateSendEligibility(appt, reminderHours, now) is SendEligibility.Eligible
                }

                if (dueAppointments.isNotEmpty()) {
                    Log.i(TAG, "ReminderWorker: ${dueAppointments.size} RDV trouvés à vérifier")
                    for (appt in dueAppointments) {
                        val claimed = dao.claimAppointmentForSending(appt.id)
                        if (claimed > 0) {
                            smsSender.sendReminders(listOf(appt)) { id ->
                                dao.markSmsAsSent(id)
                                appt.firebaseKey?.let { key ->
                                    com.docpocket.smsrdv.firebase.FirebaseSyncManager.markSmsSentInCloud(key)
                                }
                                Log.i(TAG, "RDV #$id validé envoyé par ReminderWorker")
                            }
                        }
                    }
                } else {
                    Log.d(TAG, "ReminderWorker: Aucun RDV en attente à cette heure.")
                }
            }

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Erreur lors de l'exécution de ReminderWorker: ${e.message}", e)
            Result.retry()
        }
    }
}
