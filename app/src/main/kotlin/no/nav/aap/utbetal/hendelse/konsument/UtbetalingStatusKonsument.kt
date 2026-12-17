package no.nav.aap.utbetal.hendelse.konsument

import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.json.DefaultJsonMapper
import no.nav.aap.komponenter.log.SECURE_LOGGER
import no.nav.aap.utbetal.hendelse.kafka.KafkaKonsument
import no.nav.aap.utbetal.hendelse.kafka.KafkaKonsumentKonfig
import no.nav.aap.utbetal.utbetaling.UtbetalingJobbService
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.ConsumerRecords
import org.slf4j.LoggerFactory
import java.util.*
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

const val UTBETALING_STATUS_TOPIC = "helved.status.v1"

const val FAGSYSTEM_KEY = "fagsystem"
const val FAGSYSTEM_AAP_VALUE = "AAP"

class UtbetalingStatusKonsument(
    config: KafkaKonsumentKonfig<String, String>,
    pollTimeout: Duration = 10.seconds,
    closeTimeout: Duration = 30.seconds,
    topic: String = UTBETALING_STATUS_TOPIC,
    private val dataSource: DataSource,
) : KafkaKonsument<String, String>(
    topic = topic,
    config = config,
    pollTimeout = pollTimeout,
    closeTimeout = closeTimeout,
    consumerName = "AapUtbetalUtbetalingStatusHendelse",
) {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun håndter(meldinger: ConsumerRecords<String, String>) {
        meldinger.forEach { håndterEnMelding(it) }
    }

    private fun håndterEnMelding(melding: ConsumerRecord<String, String>) {
            log.info(
            "Behandler utbetaling-status-record med id: {}, partition {}, offset: {}",
            melding.key(),
            melding.partition(),
            melding.offset(),
        )
        val fagsystem = melding.headers().lastHeader(FAGSYSTEM_KEY)
        if (fagsystem == null) {
            log.info("Fagsystem header ikke funnet. Hopper over melding: ${melding.value()}")
            return
        } else if  (fagsystem.value().toString(Charsets.UTF_8) != FAGSYSTEM_AAP_VALUE) {
            log.info("Melding fra utbetaling-status med id: {} er for et annet fagsystem, hopper over", melding.key())
            return
        }
        try {
            // Validerer at input kan parses
            DefaultJsonMapper.fromJson<UtbetalingStatusHendelse>(melding.value())
            val referanse = UUID.fromString(melding.key())

            // Opprett jobb for å oppdatere ubetalingsstatus
            dataSource.transaction { connection ->
                val utbetalingsmelding = UtbetalingsmeldingRepository(connection).hent(referanse)
                    ?: throw IllegalStateException("Finner ikke utbetalingsmelding med referanse: $referanse")
                UtbetalingJobbService(connection).oppdaterUtbetalingsstatus(
                    sakUtbetalingId = utbetalingsmelding.sakUtbetalingId,
                    referanse = referanse,
                    hendelseJson = melding.value()
                )
            }
        } catch (exception: Throwable) {
            log.error("Kunne ikke håndtere melding fra utbetaling-status: ${melding.key()}", exception)
            SECURE_LOGGER.error("Kunne ikke håndtere melding fra utbetaling-status: ${melding.key()} med verdi: ${melding.value()}", exception)
            throw exception
        }
    }

}



