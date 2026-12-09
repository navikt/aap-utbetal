package no.nav.aap.utbetal.tilkjentytelse

import io.mockk.every
import io.mockk.mockk
import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.DBConnection
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.dbtest.TestDataSource
import no.nav.aap.komponenter.type.Periode
import no.nav.aap.komponenter.verdityper.Beløp
import no.nav.aap.komponenter.verdityper.GUnit
import no.nav.aap.komponenter.verdityper.Prosent
import no.nav.aap.utbetal.felles.YtelseDetaljer
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusHendelse
import no.nav.aap.utbetal.klienter.helved.UtbetalingKlient
import no.nav.aap.utbetal.kodeverk.Status
import no.nav.aap.utbetal.kodeverk.UtbetalingsmeldingType
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingStatusRepository
import no.nav.aap.utbetal.utbetaling.Utbetalingsmelding
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.*
import kotlin.test.Test

class TilkjentYtelseServiceTest {

    private lateinit var dataSource: TestDataSource
    private val utbetalingKlient: UtbetalingKlient = mockk<UtbetalingKlient>()

    @BeforeEach
    fun setup() {
        dataSource = TestDataSource()
    }

    @AfterEach
    fun tearDown() = dataSource.close()

    @Test
    fun `ny tilkjent ytelse uten tidligere utbetalinger gir OK`() {
        dataSource.transaction { connection ->
            val service = TilkjentYtelseService(connection)
            val tilkjentYtelse = lagTilkjentYtelse()

            val resultat = service.håndterNyTilkjentYtelse(tilkjentYtelse)

            assertThat(resultat).isEqualTo(TilkjentYtelseResponse.OK)
        }
    }

    @Test
    fun `tilkjent ytelse med alle utbetalinger med status OK skal føre til OK-repons`() {
        val saksnummer = Saksnummer("SAK002")
        val behandlingRef1 = UUID.randomUUID()

        dataSource.transaction { connection ->
            val sakUtbetalingId = SakUtbetalingRepository(connection).lagre(saksnummer, false)
            val tilkjentYtelse = lagTilkjentYtelse(saksnummer = saksnummer, behandlingsreferanse = behandlingRef1)
            val tilkjentYtelseId = TilkjentYtelseRepository(connection).lagreTilkjentYtelse(tilkjentYtelse)
            lagreUtbetalingsmeldingMedStatus(connection, sakUtbetalingId, tilkjentYtelse.copy(id = tilkjentYtelseId), Status.OK)
        }

        dataSource.transaction { connection ->
            val service = TilkjentYtelseService(connection)
            val nyTilkjentYtelse = lagTilkjentYtelse(
                saksnummer = saksnummer,
                behandlingsreferanse = UUID.randomUUID(),
                forrigeBehandlingsreferanse = behandlingRef1
            )

            val resultat = service.håndterNyTilkjentYtelse(nyTilkjentYtelse)

            assertThat(resultat).isEqualTo(TilkjentYtelseResponse.OK)
        }
    }

    @Test
    fun `tilkjent ytelse lagres ved ny behandling`() {
        val saksnummer = Saksnummer("SAK005")
        val behandlingRef = UUID.randomUUID()

        dataSource.transaction { connection ->
            val service = TilkjentYtelseService(connection)
            val tilkjentYtelse = lagTilkjentYtelse(saksnummer = saksnummer, behandlingsreferanse = behandlingRef)

            service.håndterNyTilkjentYtelse(tilkjentYtelse)

            val lagretTilkjentYtelse = TilkjentYtelseRepository(connection).hent(behandlingRef)
            assertThat(lagretTilkjentYtelse).isNotNull
            assertThat(lagretTilkjentYtelse!!.saksnummer).isEqualTo(saksnummer)
        }
    }

    @Test
    fun `mottak av tilkjent ytelse som ikke har fått OK status på forrige utbetaling skal føre til LOCKED response kode`() {
        every { utbetalingKlient.hentStatus(any())} returns no.nav.aap.utbetal.klienter.helved.UtbetalingStatus.SENDT_TIL_OPPDRAG
        val saksnummer = Saksnummer("SAK007")
        val behandlingRef1 = UUID.randomUUID()

        dataSource.transaction { connection ->
            val sakUtbetalingId = SakUtbetalingRepository(connection).lagre(saksnummer, false)
            val tilkjentYtelse = lagTilkjentYtelse(saksnummer = saksnummer, behandlingsreferanse = behandlingRef1)
            val tilkjentYtelseId = TilkjentYtelseRepository(connection).lagreTilkjentYtelse(tilkjentYtelse)
            lagreUtbetalingsmeldingMedStatus(connection, sakUtbetalingId, tilkjentYtelse.copy(id = tilkjentYtelseId), Status.SENDT)
        }

        dataSource.transaction { connection ->
            val service = TilkjentYtelseService(connection)
            val nyTilkjentYtelse = lagTilkjentYtelse(
                saksnummer = saksnummer,
                behandlingsreferanse = UUID.randomUUID(),
                forrigeBehandlingsreferanse = behandlingRef1
            )

            val resultat = service.håndterNyTilkjentYtelse(nyTilkjentYtelse)

            assertThat(resultat).isEqualTo(TilkjentYtelseResponse.LOCKED)
        }
    }

    private fun lagTilkjentYtelse(
        saksnummer: Saksnummer = Saksnummer("SAK999"),
        behandlingsreferanse: UUID = UUID.randomUUID(),
        forrigeBehandlingsreferanse: UUID? = null,
        perioder: List<TilkjentYtelsePeriode> = listOf(
            lagTilkjentYtelsePeriode(
                fom = LocalDate.now(),
                tom = LocalDate.now().plusDays(13),
                redusertDagsats = Beløp(1000),
                dagsats = Beløp(1000),
            )
        )
    ): TilkjentYtelse {
        return TilkjentYtelse(
            saksnummer = saksnummer,
            behandlingsreferanse = behandlingsreferanse,
            forrigeBehandlingsreferanse = forrigeBehandlingsreferanse,
            personIdent = "12345678901",
            vedtakstidspunkt = LocalDateTime.now(),
            beslutterId = "beslutter1",
            saksbehandlerId = "saksbehandler1",
            perioder = perioder,
            avvent = null,
        )
    }

    private fun lagTilkjentYtelsePeriode(
        fom: LocalDate,
        tom: LocalDate,
        redusertDagsats: Beløp,
        dagsats: Beløp,
    ): TilkjentYtelsePeriode {
        val periode = Periode(fom, tom)
        return TilkjentYtelsePeriode(
            periode = periode,
            detaljer = YtelseDetaljer(
                redusertDagsats = redusertDagsats,
                gradering = Prosent(100),
                dagsats = dagsats,
                grunnlagsfaktor = GUnit(6),
                grunnbeløp = Beløp(100000),
                antallBarn = 0,
                barnetilleggsats = Beløp(0),
                barnetillegg = Beløp(0),
                utbetalingsdato = fom.plusDays(14),
                meldeperiode = periode,
                barnepensjonDagsats = Beløp(0),
            )
        )
    }

    private fun lagreUtbetalingsmeldingMedStatus(connection: DBConnection, sakUtbetalingId: Long, tilkjentYtelse: TilkjentYtelse, status: Status) {
        UtbetalingsmeldingRepository(connection).lagre(
            Utbetalingsmelding(
                sakUtbetalingId = sakUtbetalingId,
                tilkjentYtelseId = tilkjentYtelse.id!!,
                referanse = tilkjentYtelse.behandlingsreferanse,
                utbetalingsmeldingType = UtbetalingsmeldingType.UTBETALING,
                melding = "{}",
                opprettet = LocalDateTime.now(),
            )
        )
        UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
            tilkjentYtelse.id,
            tilkjentYtelse.behandlingsreferanse,
            UtbetalingStatusHendelse(status)
        )

    }

    companion object {
        @JvmStatic
        @BeforeAll
        fun beforeAll() {
            System.setProperty("NAIS_CLUSTER_NAME", "LOCAL")
        }
    }
}