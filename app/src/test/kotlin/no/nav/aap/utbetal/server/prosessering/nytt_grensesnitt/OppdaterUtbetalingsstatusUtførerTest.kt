package no.nav.aap.utbetal.server.prosessering.nytt_grensesnitt

import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.dbtest.TestDataSource
import no.nav.aap.komponenter.json.DefaultJsonMapper
import no.nav.aap.komponenter.type.Periode
import no.nav.aap.komponenter.verdityper.Beløp
import no.nav.aap.komponenter.verdityper.GUnit
import no.nav.aap.komponenter.verdityper.Prosent
import no.nav.aap.motor.JobbInput
import no.nav.aap.utbetal.felles.YtelseDetaljer
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingDetaljer
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusHendelse
import no.nav.aap.utbetal.kodeverk.Status
import no.nav.aap.utbetal.kodeverk.UtbetalingsmeldingType
import no.nav.aap.utbetal.server.prosessering.OppdaterUtbetalingsstatusUtfører
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelse
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelsePeriode
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelseRepository
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingStatusRepository
import no.nav.aap.utbetal.utbetaling.Utbetalingsmelding
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.*

class OppdaterUtbetalingsstatusUtførerTest {

    @Test
    fun `Oppdater utbetalingsstatus`() {

        val referanse = UUID.randomUUID()

        dataSource.transaction { connection ->
            // Opprett sak, tilkjent ytelse og utbetalingsmelding for test
            val sakUtbetalingId = SakUtbetalingRepository(connection).lagre(Saksnummer("SAK1"), true)
            val periode = Periode(
                fom = LocalDate.parse("2026-03-02"),
                tom = LocalDate.parse("2026-03-15"),
            )
            val tilkjentYtelseId = TilkjentYtelseRepository(connection).lagreTilkjentYtelse(lagTilkjentYtelse(referanse, periode))
            UtbetalingsmeldingRepository(connection).lagre(lagUtbetalingsmelding(sakUtbetalingId, tilkjentYtelseId, referanse))

            // Opprett hendelse som setter til OK
            val hendelse = UtbetalingStatusHendelse(
                status = Status.OK,
                detaljer = UtbetalingDetaljer(
                    ytelse = "AAP",
                    linjer = emptyList(),
                ),
                error = null,
            )

            // Utfør jobb med hendelse
            val jobb = JobbInput(OppdaterUtbetalingsstatusUtfører)
                .forSak(sakUtbetalingId)
                .medParameter("referanse", referanse.toString())
                .medParameter("hendelse", DefaultJsonMapper.toJson(hendelse))
            OppdaterUtbetalingsstatusUtfører(connection).utfør(jobb)
        }


        val utbetalingStatus = dataSource.transaction { connection ->
            UtbetalingStatusRepository(connection).hent(referanse)
        }

        assertThat(utbetalingStatus).isNotNull()
        assertThat(utbetalingStatus?.status).isEqualTo(Status.OK)
    }

    private fun lagUtbetalingsmelding(sakUtbetalingId: Long, tilkjentYtelseId: Long, referanse: UUID) =
        Utbetalingsmelding(
            sakUtbetalingId = sakUtbetalingId,
            tilkjentYtelseId = tilkjentYtelseId,
            referanse = referanse,
            utbetalingsmeldingType = UtbetalingsmeldingType.UTBETALING,
            melding = "{}",
            opprettet = LocalDateTime.now(),
        )

    private fun lagTilkjentYtelse(behandlingRef: UUID, periode: Periode) =
        TilkjentYtelse(
            id = 123L,
            saksnummer = Saksnummer("sak123"),
            behandlingsreferanse = behandlingRef,
            forrigeBehandlingsreferanse = UUID.randomUUID(),
            personIdent = "01017012345",
            vedtakstidspunkt = LocalDateTime.now(),
            beslutterId = "saksbehandler2",
            saksbehandlerId = "saksbehandler1",
            perioder = listOf(
                TilkjentYtelsePeriode(
                    periode = periode,
                    detaljer = YtelseDetaljer(
                        redusertDagsats = Beløp(1000),
                        gradering = Prosent(100),
                        dagsats = Beløp(1000),
                        grunnlagsfaktor = GUnit(6),
                        grunnbeløp = Beløp(1000),
                        antallBarn = 0,
                        barnetilleggsats = Beløp(0),
                        barnetillegg = Beløp(0),
                        utbetalingsdato = LocalDate.now(),
                        meldeperiode = periode,
                        barnepensjonDagsats = Beløp(0)
                    )
                )
            ),
            nyMeldeperiode = periode,
        )
    companion object {

        private lateinit var dataSource: TestDataSource

        @BeforeAll
        @JvmStatic
        internal fun beforeAll() {
            dataSource = TestDataSource()
        }

        @AfterAll
        @JvmStatic
        internal fun afterAll() {
            dataSource.close()
        }
    }
}