const {
    getServiceAccount,
    getAccessToken,
    rtdbRequest,
    sendFcmPush,
    parseAppointmentTimestamp,
    normalizeDoctorId
} = require('./_firebase');

function setCors(res) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, PATCH, DELETE, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type, Authorization');
}

function parseBody(req) {
    if (!req.body) return {};
    if (typeof req.body === 'string') {
        try { return JSON.parse(req.body); } catch (_) { return {}; }
    }
    return req.body;
}

module.exports = async function handler(req, res) {
    setCors(res);
    if (req.method === 'OPTIONS') {
        return res.status(200).end();
    }

    try {
        const key = getServiceAccount();
        const token = await getAccessToken(key);

        if (req.method === 'GET') {
            const filterDoctorId = normalizeDoctorId(req.query?.doctorId || '');
            const queueRes = await rtdbRequest(token, 'GET', '/sms_queue.json');
            const queueObj = queueRes.data || {};

            const appointments = Object.entries(queueObj)
                .filter(([, item]) => item && typeof item === 'object')
                .map(([docId, item]) => ({
                    id: docId,
                    docPath: `sms_queue/${docId}`,
                    localId: Number(item.localId || 0),
                    nomPatient: item.nomPatient || 'Patient',
                    telephone: item.telephone || '',
                    dateRdv: item.dateRdv || '',
                    heureRdv: item.heureRdv || '',
                    texteSms: item.texteSms || '',
                    smsEnvoye: item.smsEnvoye === true,
                    sentAt: item.sentAt ? Number(item.sentAt) : null,
                    reminderTimestamp: Number(item.scheduledReminderTimestamp || item.reminderTimestamp || 0),
                    language: item.language || 'fr',
                    doctorId: item.doctorId || '',
                    doctorName: item.doctorName || '',
                    source: item.source || 'docpocket_sms_rdv',
                    updatedAt: Number(item.updatedAt || 0)
                }))
                .filter(a => !filterDoctorId || normalizeDoctorId(a.doctorId) === filterDoctorId)
                .sort((a, b) => (b.updatedAt || b.reminderTimestamp || 0) - (a.updatedAt || a.reminderTimestamp || 0));

            return res.status(200).json({
                success: true,
                storage: 'rtdb',
                count: appointments.length,
                appointments
            });
        }

        if (req.method === 'POST') {
            const body = parseBody(req);
            const now = Date.now();
            const normDoctorId = normalizeDoctorId(body.doctorId || body.doctorName || 'hamed_ben_khalifa') || 'hamed_ben_khalifa';

            // Résolution profil appareil + contrôle licence dans RTDB
            const devRes = await rtdbRequest(token, 'GET', `/devices/${encodeURIComponent(normDoctorId)}.json`);
            const device = devRes.data;
            if (device && (device.isLicensed === false || device.licenseActive === false)) {
                return res.status(403).json({
                    success: false,
                    revoked: true,
                    error: 'Licence révoquée : envoi bloqué.'
                });
            }

            const docId = String(body.docKey || body.id || `${body.source === 'docpocket_cab' ? 'cab' : 'appt'}_${normDoctorId}_${now}_${body.localId || Math.floor(Math.random() * 10000)}`).replace(/[^a-zA-Z0-9_-]/g, '_');
            const smsEnvoye = body.smsEnvoye === true;
            const reminderTimestamp = smsEnvoye ? 0 : Number(body.reminderTimestamp || 0);
            const targetFcmToken = (device && device.fcmToken) || body.targetFcmToken || '';

            const entry = {
                id: docId,
                localId: Number(body.localId || 0),
                nomPatient: String(body.nomPatient || 'Patient'),
                telephone: String(body.telephone || ''),
                dateRdv: String(body.dateRdv || ''),
                heureRdv: String(body.heureRdv || ''),
                texteSms: String(body.texteSms || ''),
                language: String(body.language || 'fr'),
                smsEnvoye,
                sentAt: smsEnvoye ? Number(body.sentAt || now) : 0,
                reminderTimestamp,
                scheduledReminderTimestamp: Number(body.reminderTimestamp || 0),
                doctorId: (device && device.doctorId) || normDoctorId,
                doctorName: (device && device.doctorName) || String(body.doctorName || 'Hamed BEN KHALIFA'),
                targetFcmToken,
                source: String(body.source || 'docpocket_cab'),
                updatedAt: now
            };

            await rtdbRequest(token, 'PUT', `/sms_queue/${encodeURIComponent(docId)}.json`, entry);

            // Si envoi immédiat ou rappel dû dans les 2 min -> déclencher FCM tout de suite sans attendre cron !
            let pushSent = false;
            let fcmId = null;
            let pushError = null;

            const isDueNow = !smsEnvoye && (body.immediate === true || (reminderTimestamp > 0 && reminderTimestamp <= (now + 120_000)));
            const apptTs = parseAppointmentTimestamp(entry.dateRdv, entry.heureRdv);
            const isNotExpired = !apptTs || apptTs >= (now - 2 * 3600 * 1000);

            if (isDueNow && isNotExpired && targetFcmToken) {
                try {
                    const fcmRes = await sendFcmPush(token, entry, docId, targetFcmToken);
                    fcmId = fcmRes.name || null;
                    pushSent = true;
                    await rtdbRequest(token, 'PATCH', `/sms_queue/${encodeURIComponent(docId)}.json`, {
                        smsEnvoye: true,
                        sentAt: now,
                        reminderTimestamp: 0
                    });
                } catch (e) {
                    pushError = e.message;
                }
            }

            return res.status(200).json({
                success: true,
                storage: 'rtdb',
                id: docId,
                pushSent,
                fcmId,
                pushError
            });
        }

        if (req.method === 'PATCH') {
            const body = parseBody(req);
            const docId = String(body.docKey || body.id || '').trim();
            if (!docId || !/^[a-zA-Z0-9_-]+$/.test(docId)) {
                return res.status(400).json({ success: false, error: 'id invalide.' });
            }
            const patchData = {
                smsEnvoye: body.smsEnvoye !== false,
                sentAt: Number(body.sentAt || Date.now()),
                reminderTimestamp: 0
            };
            await rtdbRequest(token, 'PATCH', `/sms_queue/${encodeURIComponent(docId)}.json`, patchData);
            return res.status(200).json({ success: true, id: docId });
        }

        if (req.method === 'DELETE') {
            const purgeSent = req.query?.purgeSent === 'true';
            if (purgeSent) {
                const queryPath = `/sms_queue.json?orderBy=${encodeURIComponent('"smsEnvoye"')}&equalTo=true`;
                const queueRes = await rtdbRequest(token, 'GET', queryPath);
                const queueObj = queueRes.data || {};
                let purged = 0;
                for (const [docId, item] of Object.entries(queueObj)) {
                    if (item && item.smsEnvoye === true) {
                        await rtdbRequest(token, 'DELETE', `/sms_queue/${encodeURIComponent(docId)}.json`);
                        purged++;
                    }
                }
                return res.status(200).json({ success: true, purged });
            }

            const docId = String(req.query?.id || parseBody(req).id || '').trim();
            if (!docId || !/^[a-zA-Z0-9_-]+$/.test(docId)) {
                return res.status(400).json({ success: false, error: 'id invalide.' });
            }
            await rtdbRequest(token, 'DELETE', `/sms_queue/${encodeURIComponent(docId)}.json`);
            return res.status(200).json({ success: true, deleted: docId });
        }

        return res.status(405).json({ success: false, error: 'Méthode non autorisée.' });
    } catch (error) {
        return res.status(500).json({ success: false, error: error.message });
    }
};
