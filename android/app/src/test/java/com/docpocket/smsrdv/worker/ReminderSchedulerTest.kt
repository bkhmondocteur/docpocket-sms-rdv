package com.docpocket.smsrdv.worker

import com.docpocket.smsrdv.data.local.AppointmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class ReminderSchedulerTest {

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        return Calendar.getInstance().apply {
            isLenient = false
            clear()
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun sampleAppt(
        id: Int = 9,
        name: String = "Fatouma REJEB",
        dateRdv: String = "04/02/2027",
        heureRdv: String = "10:00",
        firebaseKey: String? = "appt_hamed_ben_khalifa_9"
    ) = AppointmentEntity(
        id = id,
        nomPatient = name,
        telephone = "20000000",
        dateRdv = dateRdv,
        heureRdv = heureRdv,
        texteSms = "Rappel RDV",
        smsEnvoye = false,
        firebaseKey = firebaseKey
    )

    @Test
    fun parseAppointmentDateTime_rejectsLenientOverflowAndTwoDigitYears() {
        assertNull(ReminderScheduler.parseAppointmentDateTime("31/02/2027", "10:00"))
        assertNull(ReminderScheduler.parseAppointmentDateTime("05/14/2026", "10:00"))
        assertNull(ReminderScheduler.parseAppointmentDateTime("04/02/27", "10:00"))
        assertNotNull(ReminderScheduler.parseAppointmentDateTime("04/02/2027", "10:00"))
        assertNotNull(ReminderScheduler.parseAppointmentDateTime("2027-02-04", "10:00"))
    }

    @Test
    fun evaluateSendEligibility_blocksFebruary2027OnDec5_2026() {
        val nowDec5 = epoch(2026, 12, 5, 10, 0)
        val febAppt = sampleAppt(dateRdv = "04/02/2027", heureRdv = "10:00")

        val result = ReminderScheduler.evaluateSendEligibility(febAppt, 48L, nowDec5)
        assertTrue(result is SendEligibility.Rejected)
        assertTrue((result as SendEligibility.Rejected).isTooEarly)
    }

    @Test
    fun evaluateSendEligibility_allowsDec7_2026At48hWithTolerance() {
        val nowDec5 = epoch(2026, 12, 5, 9, 59)
        val dec7Appt = sampleAppt(dateRdv = "07/12/2026", heureRdv = "10:00")

        val result = ReminderScheduler.evaluateSendEligibility(dec7Appt, 48L, nowDec5)
        assertTrue(result is SendEligibility.Eligible)
    }

    @Test
    fun evaluateSendEligibility_blocksStaleAlarmOrFcmIdCollision() {
        val nowDec5 = epoch(2026, 12, 5, 10, 0)
        val dec7Appt = sampleAppt(id = 9, dateRdv = "07/12/2026", heureRdv = "10:00")

        // Alarme / push prévu pour un autre RDV sur le même ID local
        val dateMismatch = ReminderScheduler.evaluateSendEligibility(
            appointment = dec7Appt,
            reminderHours = 48L,
            nowMs = nowDec5,
            expectedDateRdv = "05/12/2026",
            expectedHeureRdv = "10:00"
        )
        assertTrue(dateMismatch is SendEligibility.Rejected)
        assertFalse((dateMismatch as SendEligibility.Rejected).isTooEarly)

        val keyMismatch = ReminderScheduler.evaluateSendEligibility(
            appointment = dec7Appt,
            reminderHours = 48L,
            nowMs = nowDec5,
            expectedFirebaseKey = "appt_other_key"
        )
        assertTrue(keyMismatch is SendEligibility.Rejected)
    }

    @Test
    fun evaluateSendEligibility_blocksExpiredAppointment() {
        val nowDec5 = epoch(2026, 12, 5, 13, 0)
        val expiredAppt = sampleAppt(dateRdv = "05/12/2026", heureRdv = "10:00")

        val result = ReminderScheduler.evaluateSendEligibility(expiredAppt, 48L, nowDec5)
        assertTrue(result is SendEligibility.Rejected)
        assertEquals(false, (result as SendEligibility.Rejected).isTooEarly)
    }
}
