package no.nav.aap.utbetal.server.prosessering.nytt_grensesnitt

import no.nav.aap.komponenter.dbconnect.DBConnection
import no.nav.aap.komponenter.json.DefaultJsonMapper
import no.nav.aap.motor.Jobb
import no.nav.aap.motor.JobbInput
import no.nav.aap.motor.JobbUtfører
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusHendelse
import no.nav.aap.utbetal.kodeverk.Status
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingStatusRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import no.nav.aap.utbetaling.helved.base64ToUUID
import org.slf4j.LoggerFactory
import java.util.*

class OppdaterUtbetalingsstatusUtfører(
    private val connection: DBConnection,
): JobbUtfører {

    private val log = LoggerFactory.getLogger(javaClass)

    override fun utfør(input: JobbInput) {
        val referanse = UUID.fromString(input.parameter("referanse"))
        val hendelse = DefaultJsonMapper.fromJson<UtbetalingStatusHendelse>(input.parameter("hendelse"))
        oppdaterStatus(referanse, hendelse)
    }

    private fun oppdaterStatus(referanse: UUID, utbetalingStatusHendelse: UtbetalingStatusHendelse) {
        val utbetalingsmelding = UtbetalingsmeldingRepository(connection).hent(referanse)

        if (utbetalingsmelding != null) {
            val sisteStatus = UtbetalingStatusRepository(connection).hentSisteStatus(referanse)
            if (sisteStatus != Status.OK) { //Hopper over status oppdatering dersom utbetalingen allerede har fått OK status.
                verifisertUtbetalingslinjer(referanse, utbetalingStatusHendelse)
                val sakUtbetaling = SakUtbetalingRepository(connection).hent(utbetalingsmelding.sakUtbetalingId)
                val utbetalingsmelding = UtbetalingsmeldingRepository(connection).hent(referanse) ?: throw IllegalStateException("Fant ikke utbetalingsmelding for referanse $referanse")
                if (sakUtbetaling.migrertTilKafka != null) {
                    UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                        utbetalingsmelding.tilkjentYtelseId,
                        referanse,
                        utbetalingStatusHendelse
                    )
                } else {
                    // Dette skal ikke skje i prod siden alle saker der er migrert. Kan skje dersom det kommer
                    // statusoppdatering på sak som er laget før datalast i september 2026. Logger som error
                    // inntil videre.
                    log.error("Kunne ikke oppdatere utbetalingsmelding for behandlingRef $referanse")
                }
            } else {
                log.warn("Hopper over status oppdatering fordi vi allerede har fått OK status for behandlingRef $referanse")
            }
        } else {
            log.info("Fant ikke behandling for $referanse. Tolker derfor denne til å være utbetaling_id og tilhører gammel utbetalingsløsning.")
        }
    }

    private fun verifisertUtbetalingslinjer(behandlingRef: UUID, utbetalingStatusHendelse: UtbetalingStatusHendelse) {
        if (utbetalingStatusHendelse.detaljer?.linjer?.isEmpty() ?: true) {
            return
        }
        val unikeBehandlingRefs = utbetalingStatusHendelse.detaljer.linjer.map { it.behandlingId.base64ToUUID() }.toSet()
        if (unikeBehandlingRefs.size > 1) {
            throw IllegalStateException("Utbetaling status hendelse for behandling $behandlingRef har linjer med flere ulike behandling referanser: $unikeBehandlingRefs")
        }
        if (unikeBehandlingRefs.first() != behandlingRef) {
            throw IllegalStateException("Utbetaling status hendelse for behandling $behandlingRef har linjer med behandling referanse ${unikeBehandlingRefs.first()} som ikke samsvarer med behandling referansen i hendelsen")
        }
    }

    companion object: Jobb {
        override fun konstruer(connection: DBConnection): JobbUtfører {
            return OppdaterUtbetalingsstatusUtfører(connection)
        }

        override fun type(): String {
            return "batch.oppdaterUtbetalingsstatus"
        }

        override fun navn(): String {
            return "Oppdater utbetalingsstatus"
        }

        override fun beskrivelse(): String {
            return "Oppdater utbetalingsstatus"
        }
    }
}

