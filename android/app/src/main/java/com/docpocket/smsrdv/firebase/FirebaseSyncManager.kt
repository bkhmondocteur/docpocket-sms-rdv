package com.docpocket.smsrdv.firebase

import android.content.Context
import android.os.Build
import android.util.Log
import com.docpocket.smsrdv.data.local.AppointmentEntity
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object FirebaseSyncManager {

    private const val TAG = "FirebaseSyncManager"
    private const val COLLECTION_DEVICES = "devices"
    private const val COLLECTION_APPOINTMENTS = "rendezvous"
    private const val API_LICENSES_URL = "https://docpocket-sms-rdv.vercel.app/api/licenses"
    private const val API_APPOINTMENTS_URL = "https://docpocket-sms-rdv.vercel.app/api/appointments"

    private fun sendJsonToApi(urlStr: String, method: String, jsonBody: JSONObject) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 6000
                readTimeout = 6000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            conn.outputStream.use { os ->
                os.write(jsonBody.toString().toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            Log.d(TAG, "$method $urlStr -> HTTP $code")
        } catch (e: Exception) {
            Log.w(TAG, "Erreur API RTDB $method $urlStr: ${e.message}")
        } finally {
            conn?.disconnect()
        }
    }

    fun cleanDoctorId(doctorName: String): String {
        val withoutPrefix = doctorName.trim()
            .replace(Regex("^(?i)(docteur|dr\\.?)\\s+"), "")
            .trim()
        val clean = withoutPrefix.lowercase()
            .replace(Regex("[^a-z0-9_]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
        return if (clean.isNotBlank()) clean else "doctor_default"
    }

    fun getDoctorId(context: Context): String {
        val prefs = context.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
        val name = prefs.getString("doctor_name", "") ?: ""
        val computed = if (name.isNotBlank()) cleanDoctorId(name) else ""
        val saved = prefs.getString("doctor_id", "") ?: ""
        if (computed.isNotBlank() && computed != saved) {
            prefs.edit().putString("doctor_id", computed).apply()
            return computed
        }
        if (saved.isNotBlank()) return saved
        return computed.ifBlank { "doctor_default" }
    }

    /**
     * Enregistre le Token FCM du smartphone dans Firestore sous la clé unique du médecin (devices/{doctorId}).
     * Ne crée jamais de profil par défaut si le médecin n'est pas activé, et n'écrase jamais une révocation Cloud.
     */
    fun saveDeviceToken(
        context: Context,
        token: String,
        isLicensed: Boolean = false,
        licenseKey: String = "",
        isNewActivation: Boolean = false
    ) {
        try {
            val prefs = context.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
            val rawDoctorName = (prefs.getString("doctor_name", "") ?: "").trim()
            val actualLicensed = isLicensed || prefs.getBoolean("is_licensed", false)

            // Ne jamais polluer Firestore avec un profil vide "doctor_default" avant activation
            if (!isNewActivation && (!actualLicensed || rawDoctorName.isBlank())) {
                return
            }

            val cleanDisplayName = rawDoctorName
                .replace(Regex("^(?i)(docteur|dr\\.?)\\s+"), "")
                .trim()
                .ifBlank { rawDoctorName }
            val doctorId = getDoctorId(context)
            val actualKey = if (licenseKey.isNotBlank()) licenseKey else (prefs.getString("license_key", "") ?: "")
            val nowMs = System.currentTimeMillis()

            // Économie quota gratuit : ne pas réécrire Firestore/RTDB à chaque ouverture si rien n'a changé depuis < 24h
            val lastToken = prefs.getString("last_synced_fcm_token", "") ?: ""
            val lastDocId = prefs.getString("last_synced_doctor_id", "") ?: ""
            val lastSyncAt = prefs.getLong("last_synced_device_at", 0L)
            val effectiveToken = token.ifBlank { lastToken }
            if (!isNewActivation &&
                doctorId == lastDocId &&
                effectiveToken == lastToken &&
                (nowMs - lastSyncAt) < 24 * 3600_000L
            ) {
                return
            }

            val deviceData = hashMapOf<String, Any>(
                "doctorId" to doctorId,
                "doctorName" to cleanDisplayName,
                "deviceModel" to "${Build.MANUFACTURER} ${Build.MODEL}",
                "androidVersion" to Build.VERSION.RELEASE,
                "lastUpdated" to System.currentTimeMillis()
            )
            if (token.isNotBlank()) {
                deviceData["fcmToken"] = token
            }
            if (actualKey.isNotBlank()) {
                deviceData["licenseKey"] = actualKey
            }
            // Seule une nouvelle activation explicite fixe le statut de licence ; un simple refresh token préserve une révocation distante.
            if (isNewActivation) {
                deviceData["isLicensed"] = true
                deviceData["licenseActive"] = true
                deviceData["revokedAt"] = 0L
                deviceData["licenseActivatedAt"] = System.currentTimeMillis()
            }

            val db = FirebaseFirestore.getInstance()
            db.collection(COLLECTION_DEVICES).document(doctorId)
                .set(deviceData, SetOptions.merge())
                .addOnSuccessListener {
                    prefs.edit()
                        .putString("last_synced_fcm_token", effectiveToken)
                        .putString("last_synced_doctor_id", doctorId)
                        .putLong("last_synced_device_at", nowMs)
                        .apply()
                    Log.i(TAG, "Profil FCM Dr $cleanDisplayName ($doctorId) synchronisé avec Firestore !")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "Échec synchronisation profil FCM: ${e.message}")
                }

            // Synchronisation vers RTDB via API Vercel (0 lecture Firestore côté cron & DocPocket Cab)
            CoroutineScope(Dispatchers.IO).launch {
                val payload = JSONObject().apply {
                    put("action", "sync_device")
                    put("docId", doctorId)
                    put("doctorId", doctorId)
                    put("doctorName", cleanDisplayName)
                    put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
                    put("androidVersion", Build.VERSION.RELEASE)
                    if (token.isNotBlank()) put("fcmToken", token)
                    if (actualKey.isNotBlank()) put("licenseKey", actualKey)
                    if (isNewActivation) put("isNewActivation", true)
                }
                sendJsonToApi(API_LICENSES_URL, "POST", payload)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erreur saveDeviceToken: ${e.message}", e)
        }
    }

    /**
     * Écoute en temps réel le statut de licence dans Firestore pour bloquer immédiatement une licence révoquée.
     */
    fun listenToLicenseStatus(context: Context, onRevoked: () -> Unit): ListenerRegistration? {
        return try {
            val prefs = context.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("is_licensed", false)) return null
            val doctorId = getDoctorId(context)
            if (doctorId.isBlank() || doctorId == "doctor_default") return null

            FirebaseFirestore.getInstance()
                .collection(COLLECTION_DEVICES)
                .document(doctorId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null || !snapshot.exists()) return@addSnapshotListener
                    val isLicensedField = snapshot.getBoolean("isLicensed")
                    val licenseActiveField = snapshot.getBoolean("licenseActive")
                    if (isLicensedField == false || licenseActiveField == false) {
                        Log.w(TAG, "Licence révoquée détectée sur Firestore pour $doctorId !")
                        prefs.edit().putBoolean("is_licensed", false).apply()
                        onRevoked()
                    }
                }
        } catch (e: Exception) {
            Log.w(TAG, "Erreur listenToLicenseStatus: ${e.message}")
            null
        }
    }

    /**
     * Synchronise un rendez-vous vers Firebase Realtime Database (via API Vercel, 0 lecture Firestore).
     */
    suspend fun syncAppointmentToCloud(context: Context, appointment: AppointmentEntity, reminderEpochMs: Long) {
        try {
            val prefs = context.getSharedPreferences("docpocket_prefs", Context.MODE_PRIVATE)
            val token = prefs.getString("fcm_token", "") ?: ""
            val doctorName = (prefs.getString("doctor_name", "Hamed BEN KHALIFA") ?: "Hamed BEN KHALIFA")
                .trim().replace(Regex("^(?i)(docteur|dr\\.?)\\s+"), "").trim()
            val doctorId = getDoctorId(context)
            val docKey = appointment.firebaseKey?.takeIf { it.isNotBlank() } ?: "appt_${doctorId}_${appointment.id}"

            val payload = JSONObject().apply {
                put("docKey", docKey)
                put("doctorId", doctorId)
                put("doctorName", doctorName)
                put("localId", appointment.id)
                put("nomPatient", appointment.nomPatient)
                put("telephone", appointment.telephone)
                put("dateRdv", appointment.dateRdv)
                put("heureRdv", appointment.heureRdv)
                put("texteSms", appointment.texteSms)
                put("language", appointment.language)
                put("smsEnvoye", appointment.smsEnvoye)
                put("reminderTimestamp", reminderEpochMs)
                put("targetFcmToken", token)
                put("source", "android")
                put("immediate", !appointment.smsEnvoye && reminderEpochMs <= (System.currentTimeMillis() + 120_000L))
            }
            sendJsonToApi(API_APPOINTMENTS_URL, "POST", payload)
            Log.i(TAG, "Rendez-vous #${appointment.id} (Dr: $doctorId) synchronisé vers RTDB ($docKey)")
        } catch (e: Exception) {
            Log.w(TAG, "Erreur syncAppointmentToCloud: ${e.message}")
        }
    }

    /**
     * Met à jour le statut du SMS dans RTDB uniquement (0 écriture Firestore consommée).
     */
    fun markSmsSentInCloud(docKey: String) {
        try {
            if (docKey.isBlank()) return
            CoroutineScope(Dispatchers.IO).launch {
                val payload = JSONObject().apply {
                    put("docKey", docKey)
                    put("smsEnvoye", true)
                    put("sentAt", System.currentTimeMillis())
                }
                sendJsonToApi(API_APPOINTMENTS_URL, "PATCH", payload)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Erreur markSmsSentInCloud: ${e.message}")
        }
    }
}
