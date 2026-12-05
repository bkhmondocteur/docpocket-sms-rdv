package com.docpocket.smsrdv.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.docpocket.smsrdv.data.local.AppDatabase
import com.docpocket.smsrdv.data.local.AppointmentEntity
import com.docpocket.smsrdv.sms.SmsSender
import com.docpocket.smsrdv.worker.ReminderScheduler
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class AppointmentViewModel(application: Application) : AndroidViewModel(application) {

    private val appointmentDao = AppDatabase.getDatabase(application).appointmentDao()
    private val smsSender = SmsSender(application)
    private val prefs = application.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)

    private val _appointments = MutableStateFlow<List<AppointmentEntity>>(emptyList())
    val appointments: StateFlow<List<AppointmentEntity>> = _appointments.asStateFlow()

    private val _globalSmsTemplate = MutableStateFlow(
        prefs.getString("global_sms_template", "Bonjour [Nom], nous vous rappelons votre RDV le [Date] à [Heure]. En cas d'empêchement, veuillez nous contacter.") ?: ""
    )
    val globalSmsTemplate: StateFlow<String> = _globalSmsTemplate.asStateFlow()

    init {
        viewModelScope.launch {
            appointmentDao.getAllAppointments().collect { list ->
                _appointments.value = list
            }
        }
    }

    fun saveGlobalSmsTemplate(template: String) {
        prefs.edit().putString("global_sms_template", template).apply()
        _globalSmsTemplate.value = template
    }

    fun generateSmsText(nomPatient: String, dateRdv: String, heureRdv: String, language: String = "fr"): String {
        val templateKey = when (language) {
            "ar" -> "template_ar"
            "en" -> "template_en"
            else -> "template_fr"
        }
        
        val defaultTemplate = when(language) {
            "ar" -> "مرحباً {Nom du Patient}، تذكير بموعدك يوم {Date} الساعة {Heure} في عيادة الدكتور {Nom Du Médecin}."
            "en" -> "Hello {Nom du Patient}, Reminder of your appointment on {Date} at {Heure} at Doctor {Nom Du Médecin}'s clinic."
            else -> "Bonjour {Nom du Patient}, Rappel de votre RDV le {Date} à {Heure} au cabinet du Docteur {Nom Du Médecin}."
        }
        
        val template = prefs.getString(templateKey, "")?.takeIf { it.isNotBlank() } ?: defaultTemplate
        val doctorName = prefs.getString("doctor_name", "") ?: ""

        return template
            .replace("{Nom du Patient}", nomPatient, ignoreCase = true)
            .replace("[Nom]", nomPatient, ignoreCase = true)
            .replace("{Date}", dateRdv, ignoreCase = true)
            .replace("[Date]", dateRdv, ignoreCase = true)
            .replace("{Heure}", heureRdv, ignoreCase = true)
            .replace("[Heure]", heureRdv, ignoreCase = true)
            .replace("{Nom Du Médecin}", doctorName, ignoreCase = true)
    }

    fun addAppointment(nomPatient: String, telephone: String, email: String, dateRdv: String, heureRdv: String, texteSms: String, language: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var firebaseKey: String? = null
            
            val newAppointmentData = AppointmentEntity(
                nomPatient = nomPatient,
                telephone = telephone,
                email = email.takeIf { it.isNotBlank() },
                language = language,
                dateRdv = dateRdv,
                heureRdv = heureRdv,
                texteSms = texteSms,
                smsEnvoye = false
            )

            try {
                val api = com.docpocket.smsrdv.network.RetrofitClient.getApi(getApplication())
                if (api != null) {
                    val response = api.createAppointment(newAppointmentData)
                    if (response.isSuccessful) {
                        firebaseKey = response.body()?.id
                    }
                }
            } catch (e: Exception) {
                // Keep null if network fails
            }

            val finalAppt = newAppointmentData.copy(firebaseKey = firebaseKey, synced = firebaseKey != null)
            val newId = appointmentDao.insertAppointment(finalAppt).toInt()
            scheduleExactReminders(newId, dateRdv, heureRdv)
            com.docpocket.smsrdv.backup.BackupManager.performAutoBackup(getApplication())
        }
    }
    
    fun updateAppointment(id: Int, nomPatient: String, telephone: String, email: String, dateRdv: String, heureRdv: String, texteSms: String, language: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val existingAppointment = appointmentDao.getAppointmentById(id)
            val firebaseKey = existingAppointment?.firebaseKey

            // Protection anti-doublon : on ne réinitialise le statut d'envoi QUE si la date ou l'heure a réellement changé vers le futur
            val isDateOrTimeChanged = existingAppointment != null &&
                    (existingAppointment.dateRdv != dateRdv || existingAppointment.heureRdv != heureRdv)
            val parsedNewDate = parseAppointmentDateTime(dateRdv, heureRdv)
            val isFuture = parsedNewDate != null && parsedNewDate.time > System.currentTimeMillis()
            val newSmsStatus = if (isDateOrTimeChanged && isFuture) false else (existingAppointment?.smsEnvoye ?: false)

            val updatedAppointment = AppointmentEntity(
                id = id,
                nomPatient = nomPatient,
                telephone = telephone,
                email = email.takeIf { it.isNotBlank() },
                language = language,
                dateRdv = dateRdv,
                heureRdv = heureRdv,
                texteSms = texteSms,
                smsEnvoye = newSmsStatus,
                firebaseKey = firebaseKey
            )
            
            var synced = false
            if (firebaseKey != null) {
                try {
                    val api = com.docpocket.smsrdv.network.RetrofitClient.getApi(getApplication())
                    if (api != null) {
                        val response = api.updateAppointment(firebaseKey, updatedAppointment)
                        if (response.isSuccessful) synced = true
                    }
                } catch (e: Exception) {
                    // Ignore network error
                }
            }

            appointmentDao.updateAppointment(updatedAppointment.copy(synced = synced))
            if (!newSmsStatus) {
                scheduleExactReminders(id, dateRdv, heureRdv)
            } else {
                ReminderScheduler.cancelAppointmentReminders(getApplication(), id)
            }
            com.docpocket.smsrdv.backup.BackupManager.performAutoBackup(getApplication())
        }
    }

    fun deleteAppointment(id: Int) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val existingAppointment = appointmentDao.getAppointmentById(id)
            if (existingAppointment?.firebaseKey != null) {
                try {
                    val api = com.docpocket.smsrdv.network.RetrofitClient.getApi(getApplication())
                    api?.deleteAppointment(existingAppointment.firebaseKey)
                } catch(e: Exception) {}
            }

            appointmentDao.deleteAppointment(id)
            ReminderScheduler.cancelAppointmentReminders(getApplication(), id)

            com.docpocket.smsrdv.backup.BackupManager.performAutoBackup(getApplication())
        }
    }

    private fun parseAppointmentDateTime(dateStr: String, timeStr: String): java.util.Date? =
        ReminderScheduler.parseAppointmentDateTime(dateStr, timeStr)

    private fun scheduleExactReminders(id: Int, dateRdv: String, heureRdv: String) {
        val context = getApplication<Application>()
        try {
            val targetAlarmTime = ReminderScheduler.scheduleAppointmentReminder(
                context = context,
                id = id,
                dateRdv = dateRdv,
                heureRdv = heureRdv,
                showToast = true
            ) ?: return

            // Synchronisation Cloud Firebase pour réveil FCM distant autonome (clé déterministe unique)
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    if ((prefs.getString("fcm_token", "") ?: "").isBlank()) {
                        try {
                            val freshToken = com.google.android.gms.tasks.Tasks.await(
                                com.google.firebase.messaging.FirebaseMessaging.getInstance().token,
                                5,
                                java.util.concurrent.TimeUnit.SECONDS
                            )
                            if (!freshToken.isNullOrBlank()) {
                                prefs.edit().putString("fcm_token", freshToken).apply()
                                com.docpocket.smsrdv.firebase.FirebaseSyncManager.saveDeviceToken(context, freshToken)
                            }
                        } catch (_: Exception) {}
                    }
                    val savedAppt = appointmentDao.getAppointmentById(id)
                    if (savedAppt != null) {
                        val doctorId = com.docpocket.smsrdv.firebase.FirebaseSyncManager.getDoctorId(context)
                        val deterministicKey = savedAppt.firebaseKey?.takeIf { it.isNotBlank() }
                            ?: "appt_${doctorId}_${savedAppt.id}"
                        if (savedAppt.firebaseKey != deterministicKey) {
                            appointmentDao.updateFirebaseKey(id, deterministicKey)
                        }
                        val updatedAppt = savedAppt.copy(firebaseKey = deterministicKey)
                        com.docpocket.smsrdv.firebase.FirebaseSyncManager.syncAppointmentToCloud(context, updatedAppt, targetAlarmTime)
                    }
                } catch (e: Exception) {
                    android.util.Log.w("AppointmentViewModel", "Erreur sync Cloud: ${e.message}")
                }
            }

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun forceSendRemindersForNext48h() {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val reminderHours = prefs.getInt("reminder_hours", 48).toLong()
            val windowEnd = now + (reminderHours * 60 * 60 * 1000L)

            try {
                val unsent = appointmentDao.getUnsentAppointments()
                val appointmentsToSend = unsent.filter { appt ->
                    val dt = parseAppointmentDateTime(appt.dateRdv, appt.heureRdv)
                    dt != null && dt.time in (now - 600_000L)..windowEnd
                }

                val toSendClaimed = mutableListOf<AppointmentEntity>()
                for (appt in appointmentsToSend) {
                    val claimed = appointmentDao.claimAppointmentForSending(appt.id)
                    if (claimed > 0) {
                        toSendClaimed.add(appt)
                    }
                }

                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (toSendClaimed.isNotEmpty()) {
                        android.widget.Toast.makeText(getApplication(), "Préparation de l'envoi de ${toSendClaimed.size} SMS...", android.widget.Toast.LENGTH_SHORT).show()
                        smsSender.sendReminders(toSendClaimed) { id ->
                            appointmentDao.markSmsAsSent(id)
                        }
                    } else {
                        android.widget.Toast.makeText(getApplication(), "Aucun RDV en attente dans les prochaines ${reminderHours}h.", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch(e: Exception) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Erreur: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun sendSmsNow(appointment: AppointmentEntity) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Envoi immédiat du SMS à ${appointment.nomPatient}...", android.widget.Toast.LENGTH_SHORT).show()
                }
                val toSend = appointment.copy(smsEnvoye = false)
                smsSender.sendReminders(listOf(toSend)) { id ->
                    viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        appointmentDao.markSmsAsSent(id)
                        val docKey = appointment.firebaseKey?.takeIf { it.isNotBlank() }
                            ?: "appt_${com.docpocket.smsrdv.firebase.FirebaseSyncManager.getDoctorId(getApplication())}_${id}"
                        com.docpocket.smsrdv.firebase.FirebaseSyncManager.markSmsSentInCloud(docKey)
                    }
                }
            } catch (e: Exception) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    android.widget.Toast.makeText(getApplication(), "Erreur envoi SMS: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun forceSync() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val api = com.docpocket.smsrdv.network.RetrofitClient.getApi(getApplication())
                if (api != null) {
                    val response = api.getAppointments()
                    if (response.isSuccessful && response.body() != null) {
                        for ((key, remoteAppt) in response.body()!!) {
                            val existing = appointmentDao.getAppointmentByFirebaseKey(key)

                            if (existing != null) {
                                val updatedAppointment = remoteAppt.copy(
                                    id = existing.id,
                                    firebaseKey = key,
                                    synced = true
                                )
                                appointmentDao.updateAppointment(updatedAppointment)
                                if (!updatedAppointment.smsEnvoye) {
                                    scheduleExactReminders(updatedAppointment.id, remoteAppt.dateRdv, remoteAppt.heureRdv)
                                }
                            } else {
                                val newAppointment = remoteAppt.copy(
                                    id = 0,
                                    firebaseKey = key,
                                    synced = true
                                )
                                
                                val id = appointmentDao.insertAppointment(newAppointment).toInt()
                                if (!newAppointment.smsEnvoye) {
                                    scheduleExactReminders(id, remoteAppt.dateRdv, remoteAppt.heureRdv)
                                }
                            }
                        }
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            android.widget.Toast.makeText(getApplication(), "Synchronisation Wi-Fi terminée", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                        android.widget.Toast.makeText(getApplication(), "IP non configurée", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch(e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun performManualBackup(onResult: (Result<String>) -> Unit) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = com.docpocket.smsrdv.backup.BackupManager.performManualBackup(getApplication())
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                onResult(res)
            }
        }
    }

    fun restoreBackup(item: com.docpocket.smsrdv.backup.BackupItem, mode: com.docpocket.smsrdv.backup.RestoreMode, onResult: (com.docpocket.smsrdv.backup.RestoreResult) -> Unit) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val content = com.docpocket.smsrdv.backup.BackupManager.readBackupContent(getApplication(), item)
            val res = if (!content.isNullOrBlank()) {
                com.docpocket.smsrdv.backup.BackupManager.restoreFromJson(getApplication(), content, mode)
            } else {
                com.docpocket.smsrdv.backup.RestoreResult(false, 0, "Impossible de lire le fichier de sauvegarde.")
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                onResult(res)
            }
        }
    }

    fun restoreFromCloud(mode: com.docpocket.smsrdv.backup.RestoreMode, onResult: (com.docpocket.smsrdv.backup.RestoreResult) -> Unit) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = com.docpocket.smsrdv.backup.BackupManager.restoreFromCloud(getApplication(), mode)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                onResult(res)
            }
        }
    }

    fun restoreFromJsonContent(content: String, mode: com.docpocket.smsrdv.backup.RestoreMode, onResult: (com.docpocket.smsrdv.backup.RestoreResult) -> Unit) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val res = com.docpocket.smsrdv.backup.BackupManager.restoreFromJson(getApplication(), content, mode)
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                onResult(res)
            }
        }
    }
}
