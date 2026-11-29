const {
    PROJECT_ID,
    getServiceAccount,
    getAccessToken,
    rtdbRequest,
    firestoreRequest,
    computeLicenseKey
} = require('./_firebase');

function setCors(res) {
    res.setHeader('Access-Control-Allow-Origin', '*');
    res.setHeader('Access-Control-Allow-Methods', 'GET, POST, OPTIONS');
    res.setHeader('Access-Control-Allow-Headers', 'Content-Type');
}

function serializeDoctor(docId, d) {
    const doctorId = d.doctorId || docId;
    const doctorName = d.doctorName || doctorId;
    const storedKey = d.licenseKey || '';
    const calculatedKey = computeLicenseKey(doctorName);
    const isLicensed = d.isLicensed !== false && d.licenseActive !== false;

    return {
        docId,
        doctorId,
        doctorName,
        licenseKey: storedKey || calculatedKey,
        calculatedKey,
        isLicensed,
        fcmToken: d.fcmToken || '',
        deviceModel: d.deviceModel || '',
        androidVersion: d.androidVersion || '',
        hasFcmToken: Boolean(d.fcmToken),
        lastUpdated: Number(d.lastUpdated || 0),
        licenseActivatedAt: Number(d.licenseActivatedAt || 0),
        revokedAt: Number(d.revokedAt || 0)
    };
}

module.exports = async function handler(req, res) {
    setCors(res);
    if (req.method === 'OPTIONS') {
        return res.status(200).end();
    }

    try {
        const key = getServiceAccount();
        const token = await getAccessToken(key);
        const fsBasePath = `/v1/projects/${PROJECT_ID}/databases/(default)/documents/devices`;

        if (req.method === 'GET') {
            // Lecture 100% RTDB -> 0 lecture Firestore consommée !
            const rtdbRes = await rtdbRequest(token, 'GET', '/devices.json');
            const devsObj = rtdbRes.data || {};
            const doctors = Object.entries(devsObj)
                .filter(([, v]) => v && typeof v === 'object')
                .map(([docId, v]) => serializeDoctor(docId, v))
                .sort((a, b) => (b.lastUpdated || 0) - (a.lastUpdated || 0));

            return res.status(200).json({
                success: true,
                storage: 'rtdb',
                count: doctors.length,
                doctors
            });
        }

        if (req.method === 'POST') {
            let body = req.body;
            if (typeof body === 'string') {
                try { body = JSON.parse(body); } catch (_) { body = {}; }
            }
            body = body || {};

            const action = String(body.action || '').toLowerCase();
            const docId = String(body.docId || body.doctorId || '').trim();
            if (!docId || !/^[a-zA-Z0-9_-]+$/.test(docId)) {
                return res.status(400).json({ success: false, error: 'doctorId invalide.' });
            }

            if (action === 'sync_device') {
                const now = Date.now();
                const patchObj = {
                    doctorId: docId,
                    lastUpdated: now
                };
                if (body.doctorName) patchObj.doctorName = String(body.doctorName);
                if (body.fcmToken) patchObj.fcmToken = String(body.fcmToken);
                if (body.deviceModel) patchObj.deviceModel = String(body.deviceModel);
                if (body.androidVersion) patchObj.androidVersion = String(body.androidVersion);
                if (body.licenseKey) patchObj.licenseKey = String(body.licenseKey);
                if (body.isNewActivation) {
                    patchObj.isLicensed = true;
                    patchObj.licenseActive = true;
                    patchObj.revokedAt = 0;
                    patchObj.licenseActivatedAt = now;
                }
                await rtdbRequest(token, 'PATCH', `/devices/${encodeURIComponent(docId)}.json`, patchObj);
                return res.status(200).json({ success: true, action: 'sync_device', docId });
            }

            if (action === 'revoke') {
                const now = Date.now();
                await rtdbRequest(token, 'PATCH', `/devices/${encodeURIComponent(docId)}.json`, {
                    isLicensed: false,
                    licenseActive: false,
                    revokedAt: now
                });
                // Réplication vers Firestore pour le listener temps réel Android (non bloquant si quota)
                firestoreRequest(
                    token,
                    'PATCH',
                    `${fsBasePath}/${encodeURIComponent(docId)}?updateMask.fieldPaths=isLicensed&updateMask.fieldPaths=licenseActive&updateMask.fieldPaths=revokedAt`,
                    {
                        fields: {
                            isLicensed: { booleanValue: false },
                            licenseActive: { booleanValue: false },
                            revokedAt: { integerValue: String(now) }
                        }
                    }
                ).catch(() => {});
                return res.status(200).json({ success: true, action: 'revoke', docId, revokedAt: now });
            }

            if (action === 'activate') {
                const now = Date.now();
                const doctorName = String(body.doctorName || '').trim();
                const licenseKey = String(body.licenseKey || computeLicenseKey(doctorName)).trim();
                const rtdbPatch = {
                    doctorId: docId,
                    isLicensed: true,
                    licenseActive: true,
                    revokedAt: 0,
                    lastUpdated: now
                };
                if (doctorName) rtdbPatch.doctorName = doctorName;
                if (licenseKey) rtdbPatch.licenseKey = licenseKey;
                await rtdbRequest(token, 'PATCH', `/devices/${encodeURIComponent(docId)}.json`, rtdbPatch);

                const fsFields = {
                    isLicensed: { booleanValue: true },
                    licenseActive: { booleanValue: true },
                    revokedAt: { integerValue: '0' },
                    lastUpdated: { integerValue: String(now) }
                };
                const masks = ['isLicensed', 'licenseActive', 'revokedAt', 'lastUpdated'];
                if (licenseKey) {
                    fsFields.licenseKey = { stringValue: licenseKey };
                    masks.push('licenseKey');
                }
                firestoreRequest(
                    token,
                    'PATCH',
                    `${fsBasePath}/${encodeURIComponent(docId)}?${masks.map(m => `updateMask.fieldPaths=${m}`).join('&')}`,
                    { fields: fsFields }
                ).catch(() => {});

                return res.status(200).json({ success: true, action: 'activate', docId });
            }

            if (action === 'delete') {
                await rtdbRequest(token, 'DELETE', `/devices/${encodeURIComponent(docId)}.json`);
                firestoreRequest(token, 'DELETE', `${fsBasePath}/${encodeURIComponent(docId)}`).catch(() => {});
                return res.status(200).json({ success: true, action: 'delete', docId });
            }

            return res.status(400).json({ success: false, error: `Action inconnue: ${action}` });
        }

        return res.status(405).json({ success: false, error: 'Méthode non autorisée.' });
    } catch (error) {
        return res.status(500).json({ success: false, error: error.message });
    }
};
