const https = require('https');
const {
    PROJECT_ID,
    getServiceAccount,
    getAccessToken,
    firestoreRequest,
    listAllDocs,
    queryDueAppointments
} = require('./_firebase');

let cachedDevices = { map: null, expiresAt: 0 };

function sendFcmPush(token, appt, docId, targetFcmToken) {
    return new Promise((resolve, reject) => {
        const payload = {
            message: {
                token: targetFcmToken,
                android: {
                    priority: 'HIGH',
                    ttl: '3600s'
                },
                data: {
                    action: 'SEND_SMS',
                    appointmentId: String(appt.localId || 0),
                    telephone: String(appt.telephone || ''),
                    nomPatient: String(appt.nomPatient || ''),
                    texteSms: String(appt.texteSms || ''),
                    dateRdv: String(appt.dateRdv || ''),
                    heureRdv: String(appt.heureRdv || ''),
                    language: String(appt.language || 'fr'),
                    doctorId: String(appt.doctorId || ''),
                    doctorName: String(appt.doctorName || ''),
                    firebaseKey: docId
                }
            }
        };

        const postData = JSON.stringify(payload);
        const req = https.request({
            hostname: 'fcm.googleapis.com',
            path: `/v1/projects/${PROJECT_ID}/messages:send`,
            method: 'POST',
            timeout: 8000,
            headers: {
                'Authorization': `Bearer ${token}`,
                'Content-Type': 'application/json',
                'Content-Length': Buffer.byteLength(postData)
            }
        }, res => {
            let body = '';
            res.on('data', d => body += d);
            res.on('end', () => {
                if (res.statusCode === 200) resolve(JSON.parse(body));
                else reject(new Error(`FCM ${res.statusCode}: ${body}`));
            });
        });
        req.on('timeout', () => req.destroy(new Error('Timeout FCM push')));
        req.on('error', reject);
        req.write(postData);
        req.end();
    });
}

function parseAppointmentTimestamp(dateStr, timeStr) {
    if (!dateStr) return null;
    const cleanDate = dateStr.trim();
    const cleanTime = (timeStr || '09:00').trim();
    const [hours, minutes] = cleanTime.split(':').map(n => parseInt(n, 10) || 0);
    const localOffsetMs = 60 * 60 * 1000; // UTC+1 (Africa/Tunis)

    let m = cleanDate.match(/^(\d{1,2})[\/\-](\d{1,2})[\/\-](\d{4})$/);
    if (m) {
        return Date.UTC(parseInt(m[3], 10), parseInt(m[2], 10) - 1, parseInt(m[1], 10), hours, minutes, 0) - localOffsetMs;
    }

    m = cleanDate.match(/^(\d{4})[\/\-](\d{1,2})[\/\-](\d{1,2})$/);
    if (m) {
        return Date.UTC(parseInt(m[1], 10), parseInt(m[2], 10) - 1, parseInt(m[3], 10), hours, minutes, 0) - localOffsetMs;
    }

    return null;
}

const normalizeDoctorId = (id) => String(id || '').trim().toLowerCase().replace(/^(docteur_|dr_)/, '');

async function getDevicesMap(token, forceRefresh = false) {
    const now = Date.now();
    if (!forceRefresh && cachedDevices.map && now < cachedDevices.expiresAt) {
        return cachedDevices.map;
    }

    const deviceDocs = await listAllDocs(token, 'devices');
    const map = new Map();
    for (const d of deviceDocs) {
        const docKey = d.name.split('/').pop();
        const f = d.fields || {};
        const doctorId = f.doctorId?.stringValue || docKey;
        const isLicensed = f.isLicensed?.booleanValue !== false && f.licenseActive?.booleanValue !== false;
        const fcmToken = f.fcmToken?.stringValue || '';
        const entry = { doctorId, isLicensed, fcmToken };
        map.set(docKey, entry);
        map.set(doctorId, entry);
        const normKey = normalizeDoctorId(doctorId);
        if (normKey) map.set(normKey, entry);
    }

    cachedDevices = { map, expiresAt: now + 120_000 }; // Cache 2 minutes en mémoire
    return map;
}

/**
 * Marque le RDV comme envoyé et remet reminderTimestamp = 0 pour qu'il sorte immédiatement
 * de la requête runQuery (économie maximale du quota Firestore gratuit).
 */
async function markDoneInFirestore(token, docName, now, reminderTimestamp, alreadySent = false) {
    try {
        const fields = {
            smsEnvoye: { booleanValue: true },
            reminderTimestamp: { integerValue: '0' }
        };
        const masks = ['smsEnvoye', 'reminderTimestamp'];

        if (!alreadySent) {
            fields.sentAt = { integerValue: String(now) };
            masks.push('sentAt');
        }
        if (reminderTimestamp > 0) {
            fields.scheduledReminderTimestamp = { integerValue: String(reminderTimestamp) };
            masks.push('scheduledReminderTimestamp');
        }

        const maskQs = masks.map(m => `updateMask.fieldPaths=${m}`).join('&');
        const res = await firestoreRequest(
            token,
            'PATCH',
            `/v1/${docName}?${maskQs}`,
            { fields }
        );
        return res.statusCode >= 200 && res.statusCode < 300;
    } catch (err) {
        console.error(`Erreur PATCH Firestore: ${err.message}`);
        return false;
    }
}

module.exports = async function handler(req, res) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, HEAD, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');

    if (req.method === 'OPTIONS' || req.method === 'HEAD') {
        return res.status(200).end();
    }

    try {
        const key = getServiceAccount();
        const token = await getAccessToken(key);
        const now = Date.now();

        // 1. Ne lire QUE les RDV dont 0 < reminderTimestamp <= now + 60s (1 seule lecture si vide !)
        const dueDocs = await queryDueAppointments(token, now + 60000);

        if (dueDocs.length === 0) {
            return res.status(200).json({
                success: true,
                timestamp: new Date().toISOString(),
                checkedDocs: 0,
                triggeredCount: 0,
                expiredCleanedCount: 0,
                revokedSkippedCount: 0,
                details: []
            });
        }

        const triggered = [];
        const expiredSkipped = [];
        const revokedSkipped = [];
        let cleanedSentCount = 0;
        let devicesByDoctorId = null;

        for (const doc of dueDocs) {
            const fields = doc.fields || {};
            const smsEnvoye = fields.smsEnvoye?.booleanValue === true;
            const reminderTimestamp = Number(fields.reminderTimestamp?.integerValue || 0);
            const dateRdv = fields.dateRdv?.stringValue || '';
            const heureRdv = fields.heureRdv?.stringValue || '';
            const apptTimestamp = parseAppointmentTimestamp(dateRdv, heureRdv);
            const docName = doc.name;
            const doctorId = fields.doctorId?.stringValue || '';
            const normDoctorId = normalizeDoctorId(doctorId);

            // Ancien document déjà envoyé mais qui avait encore reminderTimestamp > 0 : le sortir de l'index
            if (smsEnvoye) {
                await markDoneInFirestore(token, docName, now, reminderTimestamp, true);
                cleanedSentCount++;
                continue;
            }

            // SÉCURITÉ ANTI-ENVOI TARDIF : RDV déjà passé de plus de 2h -> ne jamais envoyer
            if (apptTimestamp && apptTimestamp < (now - 2 * 3600 * 1000)) {
                await markDoneInFirestore(token, docName, now, reminderTimestamp, false);
                expiredSkipped.push({ patient: fields.nomPatient?.stringValue || '', dateRdv });
                continue;
            }

            // Lecture paresseuse des appareils uniquement quand au moins 1 SMS doit vraiment partir
            if (!devicesByDoctorId) {
                devicesByDoctorId = await getDevicesMap(token);
            }

            const device = (doctorId ? (devicesByDoctorId.get(doctorId) || devicesByDoctorId.get(normDoctorId)) : null);
            if (device && !device.isLicensed) {
                revokedSkipped.push({ patient: fields.nomPatient?.stringValue || '', doctorId });
                continue;
            }

            const isNotExpired = !apptTimestamp || apptTimestamp >= (now - 2 * 3600 * 1000);
            const targetFcmToken = (device && device.fcmToken) || fields.targetFcmToken?.stringValue || '';

            if (isNotExpired && targetFcmToken) {
                const appt = {
                    localId: fields.localId?.integerValue,
                    telephone: fields.telephone?.stringValue,
                    nomPatient: fields.nomPatient?.stringValue,
                    texteSms: fields.texteSms?.stringValue,
                    dateRdv,
                    heureRdv,
                    language: fields.language?.stringValue || 'fr',
                    doctorId: (device && device.doctorId) || normDoctorId || doctorId,
                    doctorName: fields.doctorName?.stringValue || ''
                };

                const docId = docName.split('/').pop();

                try {
                    const fcmResult = await sendFcmPush(token, appt, docId, targetFcmToken);
                    await markDoneInFirestore(token, docName, now, reminderTimestamp, false);
                    triggered.push({ patient: appt.nomPatient, phone: appt.telephone, fcmId: fcmResult.name });
                } catch (sendErr) {
                    triggered.push({ patient: appt.nomPatient, error: sendErr.message });
                }
            }
        }

        return res.status(200).json({
            success: true,
            timestamp: new Date().toISOString(),
            checkedDocs: dueDocs.length,
            triggeredCount: triggered.length,
            expiredCleanedCount: expiredSkipped.length,
            cleanedSentCount,
            revokedSkippedCount: revokedSkipped.length,
            details: triggered
        });
    } catch (error) {
        console.error('Cron execution error:', error);
        return res.status(200).json({
            success: false,
            error: error.message,
            timestamp: new Date().toISOString()
        });
    }
};
