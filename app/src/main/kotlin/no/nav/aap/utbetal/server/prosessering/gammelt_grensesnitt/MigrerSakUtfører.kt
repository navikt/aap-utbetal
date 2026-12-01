package no.nav.aap.utbetal.server.prosessering.gammelt_grensesnitt

import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.DBConnection
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.motor.Jobb
import no.nav.aap.motor.JobbInput
import no.nav.aap.motor.JobbUtfører
import no.nav.aap.utbetal.klienter.helved.UtbetalingRestKlient
import no.nav.aap.utbetal.migrering.UtførMigreringService
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import no.nav.aap.utbetal.utbetaling.Utbetaling
import no.nav.aap.utbetal.utbetaling.UtbetalingJobbService
import no.nav.aap.utbetal.utbetaling.UtbetalingService
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.LocalDateTime
import java.util.*

class MigrerSakUtfører(private val connection: DBConnection): JobbUtfører {

    private val log: Logger = LoggerFactory.getLogger(javaClass)

    override fun utfør(input: JobbInput) {
        val saksnummer = input.parameter("saksnummer")
        try {
            UtførMigreringService(UtbetalingRestKlient).utførMigrering(connection, Saksnummer(saksnummer), false)
        } catch(e: Throwable) {
            log.error("Feil oppsto under migrering av sak: $saksnummer", e)
            throw e
        }
    }

    companion object: Jobb {
        override fun konstruer(connection: DBConnection): JobbUtfører {
            return MigrerSakUtfører(connection)
        }

        override fun type(): String {
            return "batch.migrerSak"
        }

        override fun navn(): String {
            return "Migrer sak"
        }

        override fun beskrivelse(): String {
            return "Migrer sak til nytt utbetalingsgrensesnitt"
        }

    }

}