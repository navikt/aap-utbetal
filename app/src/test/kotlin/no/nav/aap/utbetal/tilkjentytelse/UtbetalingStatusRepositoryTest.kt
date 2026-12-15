package no.nav.aap.utbetal.tilkjentytelse

import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.DBConnection
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.dbtest.TestDataSource
import no.nav.aap.komponenter.verdityper.Beløp
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingDetaljer
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingError
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingLinje
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusHendelse
import no.nav.aap.utbetal.kodeverk.Status
import no.nav.aap.utbetal.utbetaling.UtbetalingStatusRepository
import no.nav.aap.utbetal.utbetaling.Utbetalingsmelding
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import no.nav.aap.utbetal.kodeverk.UtbetalingsmeldingType
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test

class UtbetalingStatusRepositoryTest {
    private lateinit var dataSource: TestDataSource

    @BeforeEach
    fun setup() {
        dataSource = TestDataSource()
    }

    @AfterEach
    fun tearDown() = dataSource.close()


    @Test
    fun `lagre og henter utbetalingstatus`() {
        val behandlingRef = UUID.randomUUID()
        val tilkjentYtelse = opprettTilkjentYtelse(behandlingRef)
        opprettUtbetalingsmelding(tilkjentYtelse.id!!, behandlingRef)

        dataSource.transaction { connection ->
            val tilkjentYtelse = TilkjentYtelseRepository(connection).hent(behandlingRef)
                ?: throw IllegalStateException("Finner ikke tilkjent ytelse for behandling: $behandlingRef")

            UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                tilkjentYtelseId = tilkjentYtelse.id!!,
                referanse = behandlingRef,
                utbetalingStatusHendelse = lagUtbetalingStatusHendelse(Status.HOS_OPPDRAG)
            )

            val utbetalingStatus = UtbetalingStatusRepository(connection).hent(tilkjentYtelse.behandlingsreferanse)
            assertThat(utbetalingStatus).isNotNull()
            assertThat(utbetalingStatus!!.status).isEqualTo(Status.HOS_OPPDRAG)
        }
    }


    @Test
    fun `oppdatere utbetalingstatus`() {
        val behandlingRef = UUID.randomUUID()
        val tilkjentYtelse = opprettTilkjentYtelse(behandlingRef)
        opprettUtbetalingsmelding(tilkjentYtelse.id!!, behandlingRef)

        dataSource.transaction { connection ->
            val tilkjentYtelse = TilkjentYtelseRepository(connection).hent(behandlingRef)
                ?: throw IllegalStateException("Finner ikke tilkjent ytelse for behandling: $behandlingRef")

            UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                tilkjentYtelseId = tilkjentYtelse.id!!,
                referanse = behandlingRef,
                utbetalingStatusHendelse = lagUtbetalingStatusHendelse(Status.HOS_OPPDRAG)
            )

            val utbetalingStatus = UtbetalingStatusRepository(connection).hent(tilkjentYtelse.behandlingsreferanse)
            assertThat(utbetalingStatus).isNotNull()
            assertThat(utbetalingStatus!!.status).isEqualTo(Status.HOS_OPPDRAG)

            UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                tilkjentYtelseId = tilkjentYtelse.id,
                referanse = behandlingRef,
                utbetalingStatusHendelse = lagUtbetalingStatusHendelse(Status.OK)
            )

            val oppdatertUtbetalingStatus = UtbetalingStatusRepository(connection).hent(tilkjentYtelse.behandlingsreferanse)
            assertThat(oppdatertUtbetalingStatus).isNotNull()
            assertThat(utbetalingStatus.id).isNotEqualTo(oppdatertUtbetalingStatus!!.id)
            assertThat(oppdatertUtbetalingStatus.status).isEqualTo(Status.OK)
        }
    }

    @Test
    fun `samtidige oppdateringer uten tidligere status bevarer begge statusene`() {
        verifiserSamtidigeStatusoppdateringer(harTidligereStatus = false)
    }

    @Test
    fun `samtidige oppdateringer på ulike meldinger erstatter aktiv status for samme ytelse`() {
        verifiserSamtidigeStatusoppdateringer(harTidligereStatus = true)
    }

    private fun verifiserSamtidigeStatusoppdateringer(harTidligereStatus: Boolean) {
        val referanse = UUID.randomUUID()
        val tilkjentYtelseId = opprettTilkjentYtelse(referanse).id!!
        opprettUtbetalingsmelding(tilkjentYtelseId, referanse)
        val andreReferanse = if (harTidligereStatus) {
            UUID.randomUUID().also {
                opprettUtbetalingsmelding(tilkjentYtelseId, it, UtbetalingsmeldingType.SLETT_AVVENT_PERIODE)
            }
        } else {
            referanse
        }

        fun oppdater(connection: DBConnection, meldingsreferanse: UUID, status: Status) =
            UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                tilkjentYtelseId, meldingsreferanse, lagUtbetalingStatusHendelse(status)
            )

        if (harTidligereStatus) {
            dataSource.transaction { oppdater(it, referanse, Status.IKKE_SENDT) }
        }

        val executor = Executors.newSingleThreadExecutor()
        val andreBackendPid = CompletableFuture<Int>()
        try {
            val andreOppdatering = dataSource.transaction { connection ->
                oppdater(connection, referanse, Status.HOS_OPPDRAG)
                val oppdatering = executor.submit {
                    dataSource.transaction { andreConnection ->
                        andreBackendPid.complete(andreConnection.queryFirst("SELECT pg_backend_pid() AS PID") {
                            setRowMapper { it.getInt("PID") }
                        })
                        oppdater(andreConnection, andreReferanse, Status.OK)
                    }
                }
                val pid = andreBackendPid.get(5, TimeUnit.SECONDS)
                val frist = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!blokkerer(connection, pid)) {
                    check(!oppdatering.isDone && System.nanoTime() < frist) {
                        "Den andre statusoppdateringen ventet ikke på den første transaksjonen"
                    }
                    Thread.sleep(10)
                }
                oppdatering
            }
            andreOppdatering.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }

        val statuser = dataSource.transaction { connection ->
            connection.queryList("""
                SELECT US.STATUS, US.AKTIV, L.BELOP
                FROM UTBETALING_STATUS US
                LEFT JOIN UTBETALING_STATUS_LINJE L ON L.UTBETALING_STATUS_ID = US.ID
                WHERE US.TILKJENT_YTELSE_ID = ?
                ORDER BY US.ID
            """.trimIndent()) {
                setParams { setLong(1, tilkjentYtelseId) }
                setRowMapper { Triple(it.getEnum<Status>("STATUS"), it.getBoolean("AKTIV"), it.getIntOrNull("BELOP")) }
            }
        }
        val forventet = buildList {
            if (harTidligereStatus) add(Triple(Status.IKKE_SENDT, false, 1000))
            add(Triple(Status.HOS_OPPDRAG, false, 1000))
            add(Triple(Status.OK, true, 1000))
        }
        assertThat(statuser).containsExactlyElementsOf(forventet)
    }

    private fun blokkerer(connection: DBConnection, pid: Int): Boolean =
        connection.queryFirst("SELECT pg_backend_pid() = ANY(pg_blocking_pids(?)) AS BLOKKERT") {
            setParams { setInt(1, pid) }
            setRowMapper { it.getBoolean("BLOKKERT") }
        }

    @Test
    fun `utbetalingstatus med feilet status`() {
        val behandlingRef = UUID.randomUUID()
        val tilkjentYtelse = opprettTilkjentYtelse(behandlingRef)
        opprettUtbetalingsmelding(tilkjentYtelse.id!!, behandlingRef)

        dataSource.transaction { connection ->
            val tilkjentYtelse = TilkjentYtelseRepository(connection).hent(behandlingRef)
                ?: throw IllegalStateException("Finner ikke tilkjent ytelse for behandling: $behandlingRef")

            UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                tilkjentYtelseId = tilkjentYtelse.id!!,
                referanse = behandlingRef,
                utbetalingStatusHendelse = lagUtbetalingStatusHendelse(Status.FEILET)
            )

            val utbetalingStatus = UtbetalingStatusRepository(connection).hent(tilkjentYtelse.behandlingsreferanse)
            assertThat(utbetalingStatus).isNotNull()
            assertThat(utbetalingStatus!!.status).isEqualTo(Status.FEILET)
            assertThat(utbetalingStatus.httpStatusKode).isEqualTo(404)
            assertThat(utbetalingStatus.feilMelding).isEqualTo("Bug")
            assertThat(utbetalingStatus.dokumentasjonReferanse).isEqualTo("RTFM")
        }
    }

    @Test
    fun `finn antall utbetalinger per status`() {
        val ty1 = opprettTilkjentYtelse(UUID.randomUUID())
        val ty2 = opprettTilkjentYtelse(UUID.randomUUID())
        val ty3 = opprettTilkjentYtelse(UUID.randomUUID())
        val ty4 = opprettTilkjentYtelse(UUID.randomUUID())
        val ty5 = opprettTilkjentYtelse(UUID.randomUUID())
        opprettUtbetalingsmelding(ty1.id!!, ty1.behandlingsreferanse,)
        opprettUtbetalingsmelding(ty2.id!!, ty2.behandlingsreferanse,)
        opprettUtbetalingsmelding(ty3.id!!, ty3.behandlingsreferanse,)
        opprettUtbetalingsmelding(ty4.id!!, ty4.behandlingsreferanse,)
        opprettUtbetalingsmelding(ty5.id!!, ty5.behandlingsreferanse,)

        val oppdaterStatus = fun (tilkjentYtelse: TilkjentYtelse, status: Status) {
            dataSource.transaction { connection ->
                UtbetalingStatusRepository(connection).oppdaterUtbetalingsstatus(
                    tilkjentYtelseId = tilkjentYtelse.id!!,
                    referanse = tilkjentYtelse.behandlingsreferanse,
                    utbetalingStatusHendelse = lagUtbetalingStatusHendelse(status)
                )
            }
        }

        oppdaterStatus(ty1, Status.MOTTATT)

        oppdaterStatus(ty2, Status.MOTTATT)
        oppdaterStatus(ty2, Status.OK)

        oppdaterStatus(ty3, Status.FEILET)
        oppdaterStatus(ty4, Status.FEILET)
        oppdaterStatus(ty5, Status.FEILET)

        val antallPerStatus = dataSource.transaction { connection ->
            UtbetalingStatusRepository(connection).antallUtbetalingerPerStatus()
        }

        assertThat(antallPerStatus.keys).hasSize(3)
        assertThat(antallPerStatus[Status.MOTTATT]).isEqualTo(1)
        assertThat(antallPerStatus[Status.OK]).isEqualTo(1)
        assertThat(antallPerStatus[Status.FEILET]).isEqualTo(3)
    }


    private fun lagUtbetalingStatusHendelse(status: Status): UtbetalingStatusHendelse {
        return UtbetalingStatusHendelse(
            status = status,
            detaljer = UtbetalingDetaljer(
                ytelse = "AAP",
                linjer = listOf(
                    UtbetalingLinje(
                        behandlingId = UUID.randomUUID().toString(),
                        fom = LocalDate.now(),
                        tom = LocalDate.now().plusMonths(1),
                        vedtakssats = 1000u,
                        beløp = 1000u,
                        klassekode = "AAP"
                    )
                )
            ),
            error = if (status == Status.FEILET) UtbetalingError(404, "Bug", "RTFM") else null
        )
    }

    private fun opprettTilkjentYtelse(behandlingRef: UUID): TilkjentYtelse {
        val saksnummer = Saksnummer("123")
        return dataSource.transaction { connection ->
            val tilkjentYtelse = TilkjentYtelseTestUtil.opprettTilkjentYtelse(
                saksnummer = saksnummer,
                behandlingRef = behandlingRef,
                forrigeBehandlingRef = null,
                antallPerioder = 3,
                beløp = Beløp(1000L),
                startDato = LocalDate.now()
            )
            val tilkjentYtelseId = TilkjentYtelseRepository(connection).lagreTilkjentYtelse(tilkjentYtelse)
            tilkjentYtelse.copy(id = tilkjentYtelseId)
        }
    }

    private var sakIdTeller = 1;

    private fun opprettUtbetalingsmelding(
        tilkjentYtelseId: Long,
        referanse: UUID,
        type: UtbetalingsmeldingType = UtbetalingsmeldingType.UTBETALING,
    ) {
        return dataSource.transaction { connection ->

            val sakUtbetalingId = SakUtbetalingRepository(connection).lagre(Saksnummer("sak$sakIdTeller"), true)
            sakIdTeller++

            UtbetalingsmeldingRepository(connection).lagre(
                Utbetalingsmelding(
                    sakUtbetalingId = sakUtbetalingId,
                    tilkjentYtelseId = tilkjentYtelseId,
                    referanse = referanse,
                    utbetalingsmeldingType = type,
                    melding = "{}",
                    opprettet = LocalDateTime.now(),
                )
            )
        }
    }

}