const {
    getServiceAccount,
    getAccessToken,
    rtdbRequest,
    sendFcmPush,
    parseAppointmentTimestamp,
    normalizeDoctorId
} = require('./_firebase');

function buildDevicesLookup(devicesObj) {
    const map = new Map();
    if (!devicesObj || typeof devicesObj !== 'object') return map;

    for (const [docKey, d] of Object.entries(devicesObj)) {
        if (!d || typeof d !== 'object') continue;
        const doctorId = d.doctorId || docKey;
        const isLicensed = d.isLicensed !== false && d.licenseActive !== false;
        const fcmToken = d.fcmToken || '';
        const entry = { doctorId, isLicensed, fcmToken };
        map.set(docKey, entry);
        map.set(doctorId, entry);
        const normKey = normalizeDoctorId(doctorId);
        if (normKey) map.set(normKey, entry);
    }
    return map;
}

async function markDoneInRtdb(token, docId, now, reminderTimestamp) {
    try {
        const patchBody = {
            smsEnvoye: true,
            sentAt: now,
            reminderTimestamp: 0
        };
        if (reminderTimestamp > 0) {
            patchBody.scheduledReminderTimestamp = reminderTimestamp;
        }
        await rtdbRequest(token, 'PATCH', `/sms_queue/${encodeURIComponent(docId)}.json`, patchBody);
        return true;
    } catch (err) {
        console.error(`Erreur PATCH RTDB ${docId}: ${err.message}`);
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

        // Requête indexée RTDB : ne télécharge QUE les rappels arrivés à échéance (0 octet quasi-constant, 0 lecture Firestore !)
        const dueQueryPath = `/sms_queue.json?orderBy=${encodeURIComponent('"reminderTimestamp"')}&startAt=1&endAt=${now + 60000}`;
        const queueRes = await rtdbRequest(token, 'GET', dueQueryPath);
        const queueObj = queueRes.data || {};
        const entries = Object.entries(queueObj);

        const dueEntries = [];
        for (const [docId, appt] of entries) {
            if (!appt || typeof appt !== 'object') continue;
            if (appt.smsEnvoye === true) continue;
            const remTs = Number(appt.reminderTimestamp || 0);
            if (remTs > 0 && remTs <= (now + 60000)) {
                dueEntries.push([docId, appt]);
            }
        }

        if (dueEntries.length === 0) {
            return res.status(200).json({
                success: true,
                storage: 'rtdb-indexed',
                timestamp: new Date().toISOString(),
                checkedDocs: entries.length,
                triggeredCount: 0,
                expiredCleanedCount: 0,
                revokedSkippedCount: 0,
                details: []
            });
        }

        // Ne lire que les fiches /devices/{doctorId} des médecins ayant réellement un SMS à traiter
        const devicesByDoctorId = new Map();
        const uniqueDoctorKeys = new Map();
        for (const [, appt] of dueEntries) {
            const rawDocId = appt.doctorId || '';
            const normDocId = normalizeDoctorId(rawDocId);
            const primaryKey = normDocId || rawDocId;
            if (primaryKey && !uniqueDoctorKeys.has(primaryKey)) {
                uniqueDoctorKeys.set(primaryKey, rawDocId);
            }
        }
        for (const [targetDocId, rawDocId] of uniqueDoctorKeys.entries()) {
            let devRes = await rtdbRequest(token, 'GET', `/devices/${encodeURIComponent(targetDocId)}.json`);
            if ((!devRes.data || typeof devRes.data !== 'object') && rawDocId && rawDocId !== targetDocId) {
                devRes = await rtdbRequest(token, 'GET', `/devices/${encodeURIComponent(rawDocId)}.json`);
            }
            if (devRes.data && typeof devRes.data === 'object') {
                const subMap = buildDevicesLookup({ [targetDocId]: devRes.data, ...(rawDocId ? { [rawDocId]: devRes.data } : {}) });
                for (const [k, v] of subMap.entries()) {
                    devicesByDoctorId.set(k, v);
                }
            }
        }

        const triggered = [];
        const expiredSkipped = [];
        const revokedSkipped = [];

        for (const [docId, appt] of dueEntries) {
            const reminderTimestamp = Number(appt.reminderTimestamp || 0);
            const dateRdv = appt.dateRdv || '';
            const heureRdv = appt.heureRdv || '';
            const apptTimestamp = parseAppointmentTimestamp(dateRdv, heureRdv);
            const doctorId = appt.doctorId || '';
            const normDoctorId = normalizeDoctorId(doctorId);

            // Sécurité anti-envoi tardif (> 2h après l'heure du RDV)
            if (apptTimestamp && apptTimestamp < (now - 2 * 3600 * 1000)) {
                await markDoneInRtdb(token, docId, now, reminderTimestamp);
                expiredSkipped.push({ patient: appt.nomPatient || '', dateRdv });
                continue;
            }

            // Sécurité anti-envoi prématuré (ex: RDV dans plusieurs semaines/mois avec reminderTimestamp corrompu)
            const MAX_ADVANCE_MS = 14 * 24 * 3600 * 1000;
            if (apptTimestamp && (apptTimestamp - now) > MAX_ADVANCE_MS) {
                continue;
            }

            const device = doctorId ? (devicesByDoctorId.get(doctorId) || devicesByDoctorId.get(normDoctorId)) : null;
            if (device && !device.isLicensed) {
                revokedSkipped.push({ patient: appt.nomPatient || '', doctorId });
                continue;
            }

            const isNotExpired = !apptTimestamp || apptTimestamp >= (now - 2 * 3600 * 1000);
            const targetFcmToken = (device && device.fcmToken) || appt.targetFcmToken || '';

            if (isNotExpired && targetFcmToken) {
                const payloadAppt = {
                    localId: appt.localId || 0,
                    telephone: appt.telephone || '',
                    nomPatient: appt.nomPatient || '',
                    texteSms: appt.texteSms || '',
                    dateRdv,
                    heureRdv,
                    language: appt.language || 'fr',
                    doctorId: (device && device.doctorId) || normDoctorId || doctorId,
                    doctorName: appt.doctorName || ''
                };

                try {
                    const fcmResult = await sendFcmPush(token, payloadAppt, docId, targetFcmToken);
                    await markDoneInRtdb(token, docId, now, reminderTimestamp);
                    triggered.push({ patient: payloadAppt.nomPatient, phone: payloadAppt.telephone, fcmId: fcmResult.name });
                } catch (sendErr) {
                    triggered.push({ patient: payloadAppt.nomPatient, error: sendErr.message });
                }
            }
        }

        return res.status(200).json({
            success: true,
            storage: 'rtdb',
            timestamp: new Date().toISOString(),
            checkedDocs: entries.length,
            triggeredCount: triggered.length,
            expiredCleanedCount: expiredSkipped.length,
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
