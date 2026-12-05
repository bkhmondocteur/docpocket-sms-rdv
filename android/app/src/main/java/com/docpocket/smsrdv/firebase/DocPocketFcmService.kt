package com.docpocket.smsrdv.firebase

import android.content.Context
import android.os.PowerManager
import android.util.Log
import com.docpocket.smsrdv.data.local.AppDatabase
import com.docpocket.smsrdv.data.local.AppointmentEntity
import com.docpocket.smsrdv.sms.SmsSender
import com.docpocket.smsrdv.worker.ReminderScheduler
import com.docpocket.smsrdv.worker.SendEligibility
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class DocPocketFcmService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.i(TAG, "Nouveau Token FCM généré: $token")
        
        val prefs = applicationContext.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("fcm_token", token).apply()

        // Synchronisation automatique vers Firestore
        FirebaseSyncManager.saveDeviceToken(applicationContext, token)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        Log.i(TAG, "Push FCM reçu ! De: ${remoteMessage.from}, ID: ${remoteMessage.messageId}")

        val data = remoteMessage.data
        if (data.isEmpty()) {
            Log.w(TAG, "Message FCM reçu sans données utiles (data payload vide)")
            return
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "DocPocket:FcmWakeLock"
        )
        wakeLock?.acquire(45_000L) // 45 secondes de WakeLock pour réveil complet

        try {
            val action = data["action"] ?: "SEND_SMS"
            val phone = data["telephone"] ?: data["phone"] ?: ""
            val patientName = data["nomPatient"] ?: data["patientName"] ?: "Patient"
            val message = data["message"] ?: data["texteSms"] ?: ""
            val dateRdv = data["dateRdv"] ?: ""
            val heureRdv = data["heureRdv"] ?: ""
            val language = data["language"] ?: "fr"
            val cloudKey = data["firebaseKey"] ?: remoteMessage.messageId ?: ""
            val apptId = (data["appointmentId"] ?: data["id"])?.toIntOrNull() ?: 0
            val targetDoctorId = data["doctorId"] ?: ""

            // Isolation hermétique multi-médecins et vérification licence active :
            val prefs = applicationContext.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
            val isLicensed = prefs.getBoolean("is_licensed", false)
            if (!isLicensed) {
                Log.w(TAG, "Push FCM ignoré : licence inactive ou révoquée sur cet appareil.")
                return
            }

            val myDoctorId = FirebaseSyncManager.getDoctorId(applicationContext)
            val normTargetDoctorId = if (targetDoctorId.isNotBlank()) FirebaseSyncManager.cleanDoctorId(targetDoctorId) else ""

            if (normTargetDoctorId.isNotBlank() && myDoctorId.isNotBlank() && normTargetDoctorId != myDoctorId) {
                Log.w(TAG, "Push ignoré : destiné au Dr '$targetDoctorId' alors que cet appareil est configuré pour le Dr '$myDoctorId'")
                return
            }

            Log.i(TAG, "Ordre FCM reçu: action=$action, patient=$patientName, tel=$phone, id=$apptId, doctorId=$myDoctorId")

            if (phone.isBlank()) {
                Log.w(TAG, "Numéro de téléphone absent dans le payload FCM.")
                return
            }

            // Exécution synchrone bornée pour maintenir le WakeLock actif jusqu'à l'envoi SIM effectif
            runBlocking(Dispatchers.IO) {
                withTimeoutOrNull(35_000L) {
                    try {
                        val db = AppDatabase.getDatabase(applicationContext)
                        val dao = db.appointmentDao()

                        val currentTime = System.currentTimeMillis()
                        val reminderHours = prefs.getInt("reminder_hours", 48).toLong().coerceAtLeast(1L)
                        val apptDateTime = ReminderScheduler.parseAppointmentDateTime(dateRdv, heureRdv)

                        // 1. PROTECTION STRICTE TEMPORELLE : rejeter les RDV expirés (> 2h) ET les rappels trop précoces (avant H-48)
                        if (dateRdv.isNotBlank()) {
                            when (val payloadCheck = ReminderScheduler.evaluatePayloadEligibility(dateRdv, heureRdv, reminderHours, currentTime)) {
                                is SendEligibility.Rejected -> {
                                    Log.w(TAG, "Push FCM rejeté pour '$patientName' ($dateRdv $heureRdv) : ${payloadCheck.reason}")
                                    if (!payloadCheck.isTooEarly && apptDateTime != null && cloudKey.isNotBlank()) {
                                        FirebaseSyncManager.markSmsSentInCloud(cloudKey)
                                    }
                                    return@withTimeoutOrNull
                                }
                                is SendEligibility.Eligible -> {}
                            }
                        }

                        // 2. Recherche anti-doublon multicritère fiable (clé Cloud -> Téléphone+Date -> Nom+Date -> ID local vérifié)
                        var existing: AppointmentEntity? = null
                        if (cloudKey.isNotBlank()) {
                            existing = dao.getAppointmentByFirebaseKey(cloudKey)
                        }
                        if (existing == null && phone.isNotBlank() && dateRdv.isNotBlank()) {
                            existing = dao.getAppointmentByPhoneAndDate(phone, dateRdv)
                        }
                        if (existing == null && patientName.isNotBlank() && dateRdv.isNotBlank()) {
                            existing = dao.getAppointmentByNameAndDate(patientName, dateRdv)
                        }
                        if (existing == null && apptId > 0) {
                            val candidate = dao.getAppointmentById(apptId)
                            if (candidate != null) {
                                val sameDate = dateRdv.isBlank() || candidate.dateRdv.trim() == dateRdv.trim()
                                val cleanCandidatePhone = candidate.telephone.filter { it.isDigit() }
                                val cleanPayloadPhone = phone.filter { it.isDigit() }
                                val samePhone = cleanPayloadPhone.isNotBlank() && cleanCandidatePhone == cleanPayloadPhone
                                val sameName = candidate.nomPatient.trim().equals(patientName.trim(), ignoreCase = true)
                                if (sameDate && (samePhone || sameName)) {
                                    existing = candidate
                                } else {
                                    Log.w(
                                        TAG,
                                        "Collision d'ID local #$apptId ignorée : base=('${candidate.nomPatient}', ${candidate.dateRdv}) != push=('$patientName', $dateRdv)"
                                    )
                                }
                            }
                        }

                        // 3. Vérification du statut déjà envoyé et de l'éligibilité du RDV trouvé
                        if (existing != null) {
                            if (existing.smsEnvoye) {
                                Log.i(TAG, "RDV #${existing.id} ($patientName - $dateRdv) déjà marqué envoyé en base locale. Doublon annulé.")
                                if (cloudKey.isNotBlank()) {
                                    FirebaseSyncManager.markSmsSentInCloud(cloudKey)
                                }
                                return@withTimeoutOrNull
                            }

                            val localCheck = ReminderScheduler.evaluateSendEligibility(
                                appointment = existing,
                                reminderHours = reminderHours,
                                nowMs = currentTime,
                                expectedDateRdv = dateRdv.ifBlank { null },
                                expectedHeureRdv = heureRdv.ifBlank { null }
                            )
                            if (localCheck is SendEligibility.Rejected) {
                                Log.w(TAG, "Push FCM bloqué sur entité locale #${existing.id} : ${localCheck.reason}")
                                return@withTimeoutOrNull
                            }

                            // Verrou atomique SQLite
                            val claimed = dao.claimAppointmentForSending(existing.id)
                            if (claimed == 0) {
                                Log.i(TAG, "RDV #${existing.id} déjà verrouillé par un autre processus.")
                                return@withTimeoutOrNull
                            }
                        } else if (apptDateTime != null && apptDateTime.time < currentTime) {
                            // S'il n'existe pas en base locale et que l'heure du RDV est déjà dépassée, interdire la création
                            Log.w(TAG, "RDV inconnu et déjà passé ($dateRdv $heureRdv). Ignoré sans création.")
                            if (cloudKey.isNotBlank()) {
                                FirebaseSyncManager.markSmsSentInCloud(cloudKey)
                            }
                            return@withTimeoutOrNull
                        }

                        // 4. Préparer l'entité à expédier
                        val apptToSend = existing ?: run {
                            val newEntity = AppointmentEntity(
                                id = 0,
                                nomPatient = patientName,
                                telephone = phone,
                                dateRdv = dateRdv,
                                heureRdv = heureRdv,
                                texteSms = message,
                                smsEnvoye = true, // Marqué envoyé d'emblée pour verrou
                                language = language,
                                firebaseKey = cloudKey,
                                synced = true
                            )
                            val insertedId = dao.insertAppointment(newEntity).toInt()
                            newEntity.copy(id = insertedId)
                        }

                        // 5. Déclenchement de l'envoi physique par la carte SIM
                        val smsSender = SmsSender(applicationContext)
                        smsSender.sendReminders(listOf(apptToSend.copy(smsEnvoye = false))) { sentId ->
                            dao.markSmsAsSent(sentId)
                            if (cloudKey.isNotBlank()) {
                                FirebaseSyncManager.markSmsSentInCloud(cloudKey)
                            }
                        }

                        Log.i(TAG, "Envoi SMS via carte SIM orchestré avec succès pour $patientName ($phone)")
                    } catch (e: Exception) {
                        Log.e(TAG, "Erreur lors du traitement FCM SMS: ${e.message}", e)
                    }
                }
            }
        } finally {
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
            }
        }
    }

    companion object {
        private const val TAG = "DocPocketFcmService"
    }
}
