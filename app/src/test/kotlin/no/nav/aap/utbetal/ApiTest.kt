package no.nav.aap.utbetal

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.httpklient.httpclient.ClientConfig
import no.nav.aap.komponenter.httpklient.httpclient.RestClient
import no.nav.aap.komponenter.httpklient.httpclient.error.ConflictHttpResponseException
import no.nav.aap.komponenter.httpklient.httpclient.post
import no.nav.aap.komponenter.httpklient.httpclient.request.GetRequest
import no.nav.aap.komponenter.httpklient.httpclient.request.PostRequest
import no.nav.aap.komponenter.httpklient.httpclient.tokenprovider.azurecc.AzureM2MTokenProvider
import no.nav.aap.motor.testutil.TestUtil
import no.nav.aap.tilgang.NoAuthConfig
import no.nav.aap.utbetal.kodeverk.AvventÅrsak
import no.nav.aap.utbetal.server.DbConfig
import no.nav.aap.utbetal.server.initDatasource
import no.nav.aap.utbetal.server.prosessering.ProsesseringsJobber
import no.nav.aap.utbetal.server.server
import no.nav.aap.utbetal.simulering.UtbetalingOgSimuleringDto
import no.nav.aap.utbetal.test.Fakes
import no.nav.aap.utbetal.tilkjentytelse.MeldeperiodeDto
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelseAvventDto
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelseDetaljerDto
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelseDto
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelsePeriodeDto
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelseTrekkDto
import no.nav.aap.utbetal.trekk.TrekkRepository
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingRepository
import no.nav.aap.utbetaling.UtbetalingStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.testcontainers.containers.wait.strategy.HostPortWaitStrategy
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.BufferedWriter
import java.io.FileWriter
import java.math.BigDecimal
import java.net.URI
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.*
import javax.sql.DataSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.fail

class ApiTest {

    val dataSource = initDatasource(dbConfig)

    @AfterTest
    fun cleanup() {
        fakes.utbetalinger.clear()
        fakes.kall.clear()
    }

    @Test
    fun `Tilkjent ytelse etter førstegangsbehandling`() {
        val tilkjentYtelse = opprettTilkjentYtelse(3, BigDecimal(500L), LocalDate.of(2024, 12, 1))
        postTilkjentYtelse(tilkjentYtelse)

        val uid = ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)


        val helvedUtbetaling = fakes.utbetalinger[uid]
        assertThat(helvedUtbetaling).isNotNull()
        assertThat(helvedUtbetaling!!.perioder.first().fastsattDagsats).isEqualTo(500.toUInt())
        assertThat(helvedUtbetaling.perioder.first().beløp).isEqualTo(500.toUInt())
        assertThat(helvedUtbetaling.avvent).isNull()

    }

    @Test
    fun `Tilkjent ytelse etter førstegangsbehandling med avvent refusjonskrav`() {
        val tilkjentYtelse = opprettTilkjentYtelse(3, BigDecimal(500L), LocalDate.of(2024, 12, 1))
        val avventDto = TilkjentYtelseAvventDto(
            fom = LocalDate.of(2024, 12, 1),
            tom = LocalDate.of(2024, 12, 31),
            overføres = LocalDate.of(2025, 1, 21),
            årsak = AvventÅrsak.AVVENT_REFUSJONSKRAV
        )
        val tilkjentYtelseMedAvvent = tilkjentYtelse.copy(avvent = avventDto)
        postTilkjentYtelse(tilkjentYtelseMedAvvent)

        val uid = ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)

        val helvedUtbetaling = fakes.utbetalinger[uid]
        assertThat(helvedUtbetaling).isNotNull()
        assertThat(helvedUtbetaling!!.avvent).isNotNull()
        assertThat(helvedUtbetaling.avvent!!.fom).isEqualTo(avventDto.fom)
        assertThat(helvedUtbetaling.avvent.tom).isEqualTo(avventDto.tom)
        assertThat(helvedUtbetaling.avvent.årsak).isEqualTo(avventDto.årsak)
        assertThat(helvedUtbetaling.avvent.overføres).isEqualTo(avventDto.overføres)
        assertThat(helvedUtbetaling.avvent.feilregistrering).isEqualTo(avventDto.feilregistrering)
    }

    @Test
    fun `Dobbel innsending av samme tilkjent ytelse skal gå bra`() {
        val tilkjentYtelse = opprettTilkjentYtelse(3, BigDecimal(500L), LocalDate.of(2024, 12, 1))
        postTilkjentYtelse(tilkjentYtelse)

        ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)

        postTilkjentYtelse(tilkjentYtelse)

        val uid = ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)

        assertThat(fakes.utbetalinger).hasSize(1)
        val helvedUtbetaling = fakes.utbetalinger[uid]
        assertThat(helvedUtbetaling).isNotNull()
        assertThat(helvedUtbetaling!!.perioder.first().fastsattDagsats).isEqualTo(500.toUInt())
        assertThat(helvedUtbetaling.perioder.first().beløp).isEqualTo(500.toUInt())
        assertThat(helvedUtbetaling.avvent).isNull()
    }

    @Test
    fun `Dobbel innsending av nesten samme tilkjent ytelse skal kaste exception`() {
        val tilkjentYtelse = opprettTilkjentYtelse(3, BigDecimal(500L), LocalDate.of(2024, 12, 1))
        postTilkjentYtelse(tilkjentYtelse)
        ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)
        assertFailsWith<ConflictHttpResponseException> {
            postTilkjentYtelse(tilkjentYtelse.copy(vedtakstidspunkt = tilkjentYtelse.vedtakstidspunkt.plusDays(1)))
        }

        val uid = ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)

        assertThat(fakes.utbetalinger).hasSize(1)
        val helvedUtbetaling = fakes.utbetalinger[uid]
        assertThat(helvedUtbetaling).isNotNull()
        assertThat(helvedUtbetaling!!.perioder.first().fastsattDagsats).isEqualTo(500.toUInt())
        assertThat(helvedUtbetaling.perioder.first().beløp).isEqualTo(500.toUInt())
        assertThat(helvedUtbetaling.avvent).isNull()
    }

    @Test
    fun `Simulering i en førstegangsbehandling`() {
        val tilkjentYtelse = opprettTilkjentYtelse(3, BigDecimal(500L), LocalDate.of(2024, 12, 1))
        val simuleringer = postTilSimulering(tilkjentYtelse)

        assertThat(simuleringer).hasSize(1)
    }

    @Test
    fun `Trekk i utbetaling med endring på meldekort som gjør at posteringer må flyttes`() {
        val saksnummer = randomSaksnummer()

        val tilkjentYtelse = opprettTilkjentYtelse(
            saksnummer,
            LocalDate.parse("2025-10-06"),
            BigDecimal(500L), BigDecimal(600L)
        ).copy(
            nyMeldeperiode = MeldeperiodeDto(LocalDate.parse("2025-10-20"), LocalDate.parse("2025-11-02")),
            trekk = listOf(
                TilkjentYtelseTrekkDto(
                    dato = LocalDate.parse("2025-10-06"),
                    beløp = 1000
                )
            )
        )

        postTilkjentYtelse(tilkjentYtelse)
        val uid = ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)
        settUtbetalingTilBekreftet(uid)
        val trekkListe = hentTrekk(Saksnummer(tilkjentYtelse.saksnummer))

        assertThat(trekkListe).hasSize(1)
        assertThat(trekkListe.first().posteringer.size).isEqualTo(2)
        val posteringer = trekkListe.first().posteringer.sortedBy { it.dato }
        assertThat(posteringer[0].beløp).isEqualTo(600)
        assertThat(posteringer[0].dato).isEqualTo(LocalDate.parse("2025-10-20"))
        assertThat(posteringer[1].beløp).isEqualTo(400)
        assertThat(posteringer[1].dato).isEqualTo(LocalDate.parse("2025-10-21"))



        val tilkjentYtelse2 = opprettTilkjentYtelse(
            saksnummer,
            LocalDate.parse("2025-10-06"),
            BigDecimal(500L), BigDecimal(0L), BigDecimal(600L)
        ).copy(
            forrigeBehandlingsreferanse = tilkjentYtelse.behandlingsreferanse,
            nyMeldeperiode = MeldeperiodeDto(LocalDate.parse("2025-11-03"), LocalDate.parse("2025-11-15")),
            trekk = listOf(
                TilkjentYtelseTrekkDto(
                    dato = LocalDate.parse("2025-10-06"),
                    beløp = 1000
                )
            )
        )

        postTilkjentYtelse(tilkjentYtelse2)
        ventPåMotor(dataSource, tilkjentYtelse.saksnummer, tilkjentYtelse.behandlingsreferanse)

        val trekkListe2 = hentTrekk(Saksnummer(tilkjentYtelse.saksnummer))

        assertThat(trekkListe2).hasSize(1)
        assertThat(trekkListe2.first().posteringer.size).isEqualTo(2)
        val posteringer2 = trekkListe2.first().posteringer.sortedBy { it.dato }
        assertThat(posteringer2[0].beløp).isEqualTo(600)
        assertThat(posteringer2[0].dato).isEqualTo(LocalDate.parse("2025-11-03"))
        assertThat(posteringer2[1].beløp).isEqualTo(400)
        assertThat(posteringer2[1].dato).isEqualTo(LocalDate.parse("2025-11-04"))

    }


    @Test
    fun `Endring av avvent-periode skal feilregistrere gammel periode før ny periode sendes`() {
        // Opprett første behandling med avvent
        val saksnummer = randomSaksnummer()
        val startDato = LocalDate.of(2024, 12, 1)

        val gammelAvvent = TilkjentYtelseAvventDto(
            fom = LocalDate.of(2024, 12, 1),
            tom = LocalDate.of(2024, 12, 31),
            overføres = LocalDate.of(2025, 1, 21),
            årsak = AvventÅrsak.AVVENT_REFUSJONSKRAV,
        )
        val ty1 = opprettTilkjentYtelse(saksnummer, startDato, BigDecimal(500L)).copy(avvent = gammelAvvent)

        // Send første tilkjent ytelse og vent på motor
        postTilkjentYtelse(ty1)
        val uid1 = ventPåMotor(dataSource, ty1.saksnummer, ty1.behandlingsreferanse)
        settUtbetalingTilBekreftet(uid1)

        // Opprett andre tilkjent ytelse med endring i avvent periode
        val nyAvvent = gammelAvvent.copy(
            fom = LocalDate.of(2024, 11, 15)
        )
        val ty2 = opprettTilkjentYtelse(saksnummer, startDato, BigDecimal(600L)).copy(
            forrigeBehandlingsreferanse = ty1.behandlingsreferanse,
            avvent = nyAvvent,
        )

        // Send andre tilkjent ytelse og vent på motor
        postTilkjentYtelse(ty2)
        ventPåMotor(dataSource, ty2.saksnummer, ty1.behandlingsreferanse)
        ventPåMotor(dataSource, ty2.saksnummer, ty2.behandlingsreferanse)

        // Sjekk feilregistreringskall
        val feilregistrerte = fakes.kall.filter { it.slettAvvent?.avvent?.feilregistrering == true }
        assertThat(feilregistrerte).hasSize(1)
        val feilregKall = feilregistrerte.single()
        assertThat(feilregKall.metode).isEqualTo("POST")
        assertThat(feilregKall.utbetalingRef).isNotEqualTo(uid1)
        assertThat(feilregKall.slettAvvent!!.avvent.fom).isEqualTo(gammelAvvent.fom)
        assertThat(feilregKall.slettAvvent.avvent.tom).isEqualTo(gammelAvvent.tom)
        assertThat(feilregKall.slettAvvent.avvent.årsak).isEqualTo(gammelAvvent.årsak)
        assertThat(feilregKall.slettAvvent.avvent.overføres).isEqualTo(gammelAvvent.overføres)
        assertThat(feilregKall.slettAvvent.avvent.feilregistrering).isTrue()

        // Sjekk om det kommer et kall med ny avvent etter feilregistreringskallet
        val feilregIndex = fakes.kall.indexOf(feilregKall)
        val nyAvventKallIndex = fakes.kall.indexOfFirst {
            it.utbetaling?.avvent?.feilregistrering == false
                && it.utbetaling.avvent.fom == nyAvvent.fom
                && it.utbetaling.avvent.tom == nyAvvent.tom
        }
        assertThat(nyAvventKallIndex).isGreaterThan(feilregIndex)
    }

    @Test
    fun `Uendret avvent-periode skal ikke føre til feilregistrering`() {
        val saksnummer = randomSaksnummer()
        val startDato = LocalDate.of(2024, 12, 1)

        val avvent = TilkjentYtelseAvventDto(
            fom = LocalDate.of(2024, 12, 1),
            tom = LocalDate.of(2024, 12, 31),
            overføres = LocalDate.of(2025, 1, 21),
            årsak = AvventÅrsak.AVVENT_REFUSJONSKRAV,
        )
        val ty1 = opprettTilkjentYtelse(saksnummer, startDato, BigDecimal(500L)).copy(avvent = avvent)
        postTilkjentYtelse(ty1)
        val uid1 = ventPåMotor(dataSource, ty1.saksnummer, ty1.behandlingsreferanse)
        settUtbetalingTilBekreftet(uid1)

        val ty2 = opprettTilkjentYtelse(saksnummer, startDato, BigDecimal(600L)).copy(
            forrigeBehandlingsreferanse = ty1.behandlingsreferanse,
            avvent = avvent,
        )
        postTilkjentYtelse(ty2)
        ventPåMotor(dataSource, ty2.saksnummer, ty2.behandlingsreferanse)

        assertThat(fakes.kall.filter { it.utbetaling?.avvent?.feilregistrering == true }).isEmpty()
        assertThat(fakes.kall.filter { it.slettAvvent?.avvent?.feilregistrering == true }).isEmpty()
    }

    @Test
    fun `Første gang avvent settes skal ikke føre til feilregistrering`() {
        val saksnummer = randomSaksnummer()
        val startDato = LocalDate.of(2024, 12, 1)

        val ty1 = opprettTilkjentYtelse(saksnummer, startDato, BigDecimal(500L))
        postTilkjentYtelse(ty1)
        val uid1 = ventPåMotor(dataSource, ty1.saksnummer, ty1.behandlingsreferanse)
        settUtbetalingTilBekreftet(uid1)

        val nyAvvent = TilkjentYtelseAvventDto(
            fom = LocalDate.of(2024, 12, 15),
            tom = LocalDate.of(2025, 1, 15),
            overføres = LocalDate.of(2025, 2, 1),
            årsak = AvventÅrsak.AVVENT_REFUSJONSKRAV,
        )
        val ty2 = opprettTilkjentYtelse(saksnummer, startDato, BigDecimal(600L)).copy(
            forrigeBehandlingsreferanse = ty1.behandlingsreferanse,
            avvent = nyAvvent,
        )
        postTilkjentYtelse(ty2)
        ventPåMotor(dataSource, ty2.saksnummer, ty2.behandlingsreferanse)

        assertThat(fakes.kall.filter { it.utbetaling?.avvent?.feilregistrering == true }).isEmpty()
        assertThat(fakes.kall.filter { it.slettAvvent?.avvent?.feilregistrering == true }).isEmpty()
    }


    private fun settUtbetalingTilBekreftet(uid: UUID) {
        dataSource.transaction { connection ->
            connection.execute("update utbetaling set utbetaling_status = 'BEKREFTET' where utbetaling_ref = ?") {
                setParams {
                    setUUID(1, uid)
                }
            }
        }
    }

    private fun hentTrekk(saksnummer: Saksnummer) =
        dataSource.transaction(readOnly = true) {
            TrekkRepository(it).hentTrekk(saksnummer)
        }

        @Test
    fun `Ekporter openapi typer til json`() {
        val openApiDoc =
            requireNotNull(
                client.get(
                    URI.create("http://localhost:8080/openapi.json"),
                    GetRequest()
                ) { body, _ ->
                    String(body.readAllBytes(), StandardCharsets.UTF_8)
                }
            )

        try {
            val writer = BufferedWriter(FileWriter("../openapi.json"))
            writer.write(openApiDoc)

            writer.close()
        } catch (_: Exception) {
            fail()
        }

    }
    private fun opprettTilkjentYtelse(saksnummer: String, startDato: LocalDate, vararg beløpListe: BigDecimal): TilkjentYtelseDto {
        val perioder = beløpListe.mapIndexed { index, beløp ->
            TilkjentYtelsePeriodeDto(
                fom = startDato.plusWeeks(index * 2L),
                tom = startDato.plusWeeks(index * 2L).plusDays(13),
                TilkjentYtelseDetaljerDto(
                    gradering = 100,
                    dagsats = beløp,
                    grunnlag = beløp,
                    grunnbeløp = BigDecimal.valueOf(100000L) ,
                    antallBarn = 0,
                    barnetillegg = BigDecimal.valueOf(0L),
                    grunnlagsfaktor = BigDecimal.valueOf(0.008),
                    barnepensjonDagsats = BigDecimal.valueOf(0.00),
                    barnetilleggsats = BigDecimal.valueOf(36L),
                    redusertDagsats = beløp,
                    utbetalingsdato = startDato.plusWeeks(index * 2L).plusDays(14)
                )
            )
        }

        return TilkjentYtelseDto(
            saksnummer = saksnummer,
            behandlingsreferanse = UUID.randomUUID(),
            personIdent = "12345612345",
            vedtakstidspunkt = LocalDateTime.now(),
            beslutterId = "testbruker1",
            saksbehandlerId = "testbruker2",
            perioder = perioder)
    }

    private fun opprettTilkjentYtelse(antallPerioder: Int, beløp: BigDecimal, startDato: LocalDate): TilkjentYtelseDto {
        val perioder = (0 until antallPerioder).map {
            TilkjentYtelsePeriodeDto(
                fom = startDato.plusWeeks(it * 2L),
                tom = startDato.plusWeeks(it * 2L).plusDays(13),
                TilkjentYtelseDetaljerDto(
                    gradering = 100,
                    dagsats = beløp,
                    grunnlag = beløp,
                    grunnbeløp = BigDecimal.valueOf(100000L) ,
                    antallBarn = 0,
                    barnepensjonDagsats = BigDecimal.valueOf(0.00),
                    barnetillegg = BigDecimal.valueOf(0L),
                    grunnlagsfaktor = BigDecimal.valueOf(0.008),
                    barnetilleggsats = BigDecimal.valueOf(36L),
                    redusertDagsats = beløp,
                    utbetalingsdato = startDato.plusWeeks(it * 2L).plusDays(14)
                )
            )
        }
        val saksnummer = randomSaksnummer()
        return TilkjentYtelseDto(
            saksnummer = saksnummer,
            behandlingsreferanse = UUID.randomUUID(),
            personIdent = "12345612345",
            vedtakstidspunkt = LocalDateTime.now(),
            beslutterId = "testbruker1",
            saksbehandlerId = "testbruker2",
            perioder = perioder)
    }

    private fun postTilkjentYtelse(tilkjentYtelse: TilkjentYtelseDto): Unit? {
        return client.post(
            URI.create("http://localhost:8080/tilkjentytelse"),
            PostRequest(body = tilkjentYtelse)
        )
    }

    private fun postTilSimulering(tilkjentYtelse: TilkjentYtelseDto): List<UtbetalingOgSimuleringDto> {
        return client.post(
            URI.create("http://localhost:8080/simulering"),
            PostRequest(body = tilkjentYtelse)
        )!!
    }

    companion object {
        private val postgres = postgreSQLContainer()
        private val fakes = Fakes()

        private val dbConfig = DbConfig(
            jdbcUrl = postgres.jdbcUrl,
            database = postgres.databaseName,
            username = postgres.username,
            password = postgres.password
        )

        private val client = RestClient.withDefaultResponseHandler(
            config = ClientConfig(scope = "utbetal"),
            tokenProvider = AzureM2MTokenProvider
        )

        // Starter server
        private val server = embeddedServer(Netty, port = 8080) {
            server(dbConfig = dbConfig, NoAuthConfig, false)
            module(fakes)
        }.start()


        @JvmStatic
        @BeforeAll
        fun beforeall() {
            // Settes til prod-gcp for at SjekkMigreringService skal returnere false.
            System.setProperty("NAIS_CLUSTER_NAME", "prod-gcp")
        }

        @AfterTest
        fun resetDatabase() {
            @Suppress("SqlWithoutWhere")
            initDatasource(dbConfig).transaction {
                it.execute("DELETE FROM TILKJENT_PERIODE")
                it.execute("DELETE FROM TILKJENT_YTELSE")
                it.execute("DELETE FROM UTBETALING_AVVENT")
                it.execute("DELETE FROM UTBETALINGSPERIODE")
                it.execute("DELETE FROM UTBETALING")
                it.execute("DELETE FROM SAK_UTBETALING")
            }
        }

        @JvmStatic
        @AfterAll
        fun afterAll() {
            server.stop()
            postgres.close()
        }
    }

    private fun ventPåMotor(dataSource: DataSource, saksnummer: String, behandlingRef:  UUID): UUID {
        val util = TestUtil(dataSource, ProsesseringsJobber.alle().filter { it.cron != null }.map { it.type })
        val sakUtbetalingId = dataSource.transaction { connection ->
            SakUtbetalingRepository(connection).hent(Saksnummer(saksnummer))!!.id!!

        }
        util.ventPåSvar(sakUtbetalingId)

        return dataSource.transaction { connection ->
            val utbetalinger = UtbetalingRepository(connection).hent(behandlingRef)
            assertThat(utbetalinger.first().utbetalingStatus).isIn(UtbetalingStatus.SENDT, UtbetalingStatus.BEKREFTET)

            utbetalinger.first().utbetalingRef
        }
    }

}

private fun postgreSQLContainer(): PostgreSQLContainer {
    val postgres = PostgreSQLContainer("postgres:16")
    postgres.waitingFor(HostPortWaitStrategy().withStartupTimeout(Duration.of(60L, ChronoUnit.SECONDS)))
    postgres.start()
    return postgres
}

private fun Application.module(fakes: Fakes) {
    // Setter opp virtuell sandkasse lokalt
    monitor.subscribe(ApplicationStopped) { application ->
        application.environment.log.info("Server har stoppet")
        fakes.close()
        // Release resources and unsubscribe from events
        application.monitor.unsubscribe(ApplicationStopped) {}
    }
}

private fun randomSaksnummer() = "APITEST_${Random().nextInt(999999999)}"
