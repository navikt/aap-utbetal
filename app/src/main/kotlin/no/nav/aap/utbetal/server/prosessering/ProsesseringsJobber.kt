package no.nav.aap.utbetal.server.prosessering

import no.nav.aap.motor.JobbSpesifikasjon

object ProsesseringsJobber {

    fun alle(): List<JobbSpesifikasjon> {
        return listOf(
            OpprettUtbetalingsmeldingUtfører,
            SendUtbetalingsmeldingUtfører,
            SendSlettAvventPeriodeUtfører,
            OppdaterUtbetalingsstatusUtfører,
        )
    }
}