package no.nav.aap.utbetal.utbetaling

import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.DBConnection
import no.nav.aap.komponenter.type.Periode
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingLinje
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusHendelse
import no.nav.aap.utbetal.kodeverk.Status
import java.time.LocalDateTime
import java.util.*

class UtbetalingStatusRepository(private val connection: DBConnection) {


    fun oppdaterUtbetalingsstatus(
        tilkjentYtelseId: Long,
        referanse: UUID,
        utbetalingStatusHendelse: UtbetalingStatusHendelse,
        statusEndringTidspunkt: LocalDateTime = LocalDateTime.now(),
        migrertFraGammeltApi: Boolean = false
    ) {
        val utbetalingsmelding = UtbetalingsmeldingRepository(connection).hent(referanse)
            ?: throw IllegalArgumentException("Finner ikke utbetalingsmelding for referanse: $referanse")
        require(utbetalingsmelding.tilkjentYtelseId == tilkjentYtelseId) {
            "Utbetalingsmelding $referanse tilhører ikke tilkjent ytelse $tilkjentYtelseId"
        }
        låsTilkjentYtelse(tilkjentYtelseId)
        deaktiverTidligereUtbetalingsstatus(tilkjentYtelseId, statusEndringTidspunkt)
        lagreUtbetalingsstatus(tilkjentYtelseId, utbetalingsmelding.id!!, utbetalingStatusHendelse, statusEndringTidspunkt, migrertFraGammeltApi)
    }

    private fun låsTilkjentYtelse(tilkjentYtelseId: Long) {
        // Lås i en egen spørring, slik at UPDATE ser forrige transaksjons nye status etter venting.
        connection.queryFirst("SELECT ID FROM TILKJENT_YTELSE WHERE ID = ? FOR NO KEY UPDATE") {
            setParams { setLong(1, tilkjentYtelseId) }
            setRowMapper { it.getLong("ID") }
        }
    }

    private fun deaktiverTidligereUtbetalingsstatus(tilkjentYtelseId: Long, endretTidspunkt: LocalDateTime) {
        // NB: Må deaktivere på TILKJENT_YTELSE_ID (ikke UTBETALINGSMELDING_ID), siden den unike
        // partial-indeksen IDX_UTBETALING_STATUS_TILKJENT_YTELSE_ID kun tillater én aktiv rad per
        // TILKJENT_YTELSE_ID - uavhengig av hvilken utbetalingsmelding (f.eks. vanlig utbetaling
        // eller slett-avvent-periode) statusen gjelder for.
        val sql = """
            UPDATE UTBETALING_STATUS
            SET AKTIV = FALSE, ENDRET_TID = ?
            WHERE TILKJENT_YTELSE_ID = ? AND AKTIV = TRUE
        """.trimIndent()
        connection.execute(sql) {
            setParams {
                setLocalDateTime(1, endretTidspunkt)
                setLong(2, tilkjentYtelseId)
            }
        }
    }

    private fun lagreUtbetalingsstatus(tilkjentYtelseId: Long, utbetalingsmeldingId: Long, utbetalingStatusHendelse: UtbetalingStatusHendelse, opprettetTidspunkt: LocalDateTime, migrertFraGammeltApi: Boolean) {
        val sql = """
            INSERT INTO UTBETALING_STATUS (TILKJENT_YTELSE_ID, UTBETALINGSMELDING_ID, STATUS, HTTP_STATUS_KODE, FEILMELDING, DOKUMENTASJON_REFERANSE, OPPRETTET_TID, MIGRERT_FRA_GAMMELT_API)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
        val utbetalingStatusId = connection.executeReturnKey(sql) {
            setParams {
                setLong(1, tilkjentYtelseId)
                setLong(2, utbetalingsmeldingId)
                setEnumName(3, utbetalingStatusHendelse.status)
                setInt(4, utbetalingStatusHendelse.error?.statusKode)
                setString(5, utbetalingStatusHendelse.error?.msg)
                setString(6, utbetalingStatusHendelse.error?.doc)
                setLocalDateTime(7, opprettetTidspunkt)
                setLocalDateTime(8, if (migrertFraGammeltApi) LocalDateTime.now() else null)
            }
        }
        if (utbetalingStatusHendelse.detaljer != null) {
            lagreUtbetalingLinjer(utbetalingStatusId, utbetalingStatusHendelse.detaljer.linjer)
        }
    }

    fun hent(behandlingRef: UUID): UtbetalingStatus? {
        val utbetalingStatus = hentUtbetalingStatus(behandlingRef) ?: return null
        return utbetalingStatus.copy(linjer = hentUtbetalingStatusLinjer(utbetalingStatus.id))
    }

    fun hentSisteStatus(behandlingRef: UUID): Status? {
        val utbetalingStatus = hentUtbetalingStatus(behandlingRef) ?: return null
        return utbetalingStatus.status
    }

    fun erAlleUtbetalingerBekreftet(saksnummer: Saksnummer): Boolean {
        val hentUtbetalingStatusSql = """
            SELECT 
                US.ID,                                                                        
                US.STATUS,
                TY.ID AS TILKJENT_YTELSE_ID
            FROM UTBETALING_STATUS US
            JOIN TILKJENT_YTELSE TY ON TY.ID = US.TILKJENT_YTELSE_ID
            WHERE 
                TY.SAKSNUMMER = ? AND
                US.AKTIV = TRUE
            ORDER BY US.ID DESC
            LIMIT 1
        """.trimIndent()


        val utbetalinger = connection.queryList(hentUtbetalingStatusSql) {
            setParams {
                setString(1, saksnummer.toString())
            }
            setRowMapper { row ->
                UtbetalingStatusLight(
                    id = row.getLong("ID"),
                    status = row.getEnum("STATUS"),
                    tilkjentYtelseId = row.getLong("TILKJENT_YTELSE_ID"),
                )
            }
        }
        return utbetalinger.all {it.status == Status.OK}
    }

    fun antallUtbetalingerPerStatus(): Map<Status, Int> {
        val sql = """
            SELECT COUNT(1) AS ANTALL, US.STATUS
            FROM UTBETALING_STATUS US, UTBETALINGSMELDING UM, SAK_UTBETALING SU
            WHERE US.AKTIV = TRUE AND SU.AKTIV = TRUE AND US.UTBETALINGSMELDING_ID = UM.ID AND UM.SAK_UTBETALING_ID = SU.ID
            GROUP BY US.STATUS
        """.trimMargin()

        return connection.queryList(sql) {
            setRowMapper { row ->
                row.getEnum<Status>("STATUS") to row.getInt("ANTALL")
            }
        }.toMap()
    }

    private fun hentUtbetalingStatus(behandlingRef: UUID): UtbetalingStatus? {
        val hentUtbetalingStatusSql = """
            SELECT 
                US.ID,                                                                        
                US.STATUS, 
                US.HTTP_STATUS_KODE, 
                US.FEILMELDING, 
                US.DOKUMENTASJON_REFERANSE
            FROM UTBETALING_STATUS US
            JOIN TILKJENT_YTELSE TY ON TY.ID = US.TILKJENT_YTELSE_ID
            WHERE 
                TY.BEHANDLING_REF = ? AND
                US.AKTIV = TRUE
            ORDER BY US.ID DESC
            LIMIT 1
        """.trimIndent()


        return connection.queryFirstOrNull<UtbetalingStatus>(hentUtbetalingStatusSql) {
            setParams {
                setUUID(1, behandlingRef)
            }
            setRowMapper { row ->
                UtbetalingStatus(
                    id = row.getLong("ID"),
                    status = row.getEnum("STATUS"),
                    httpStatusKode = row.getIntOrNull("HTTP_STATUS_KODE"),
                    feilMelding = row.getStringOrNull("FEILMELDING"),
                    dokumentasjonReferanse = row.getStringOrNull("DOKUMENTASJON_REFERANSE"),
                    linjer = listOf() //Legger til linjene senere, da det krever en egen spørring for å hente ut linjene til en utbetaling status
                )
            }
        }
    }

    private fun hentUtbetalingStatusLinjer(utbetalingStatusId: Long): List<UtbetalingStatusLinje> {
        val hentUtbetalingStatusLinjerSql = """
            SELECT 
                PERIODE, 
                VEDTAKSSATS, 
                BELOP, 
                KLASSEKODE
            FROM UTBETALING_STATUS_LINJE
            WHERE 
                UTBETALING_STATUS_ID = ?
            ORDER BY PERIODE
        """.trimIndent()

        return connection.queryList(hentUtbetalingStatusLinjerSql) {
            setParams {
                setLong(1, utbetalingStatusId)
            }
            setRowMapper { row ->
                UtbetalingStatusLinje(
                    periode = row.getPeriode("PERIODE"),
                    vedtakssats = row.getIntOrNull("VEDTAKSSATS"),
                    beløp = row.getInt("BELOP"),
                    klassekode = row.getString("KLASSEKODE"),
                )
            }
        }
    }

    private fun lagreUtbetalingLinjer(utbetalingStatusId: Long, utbetalingLinjer: List<UtbetalingLinje>) {
        val sql = """
            INSERT INTO UTBETALING_STATUS_LINJE (UTBETALING_STATUS_ID, PERIODE, VEDTAKSSATS, BELOP, KLASSEKODE)
            VALUES (?, ?::daterange, ?, ?, ?)
        """.trimIndent()

        connection.executeBatch(sql, utbetalingLinjer) {
            setParams {
                setLong(1, utbetalingStatusId)
                setPeriode(2, Periode(it.fom, it.tom))
                setInt(3, it.vedtakssats?.toInt())
                setInt(4, it.beløp.toInt())
                setString(5, it.klassekode)
            }
        }
    }

}

data class UtbetalingStatusLight(
    val id: Long,
    val status: Status,
    val tilkjentYtelseId: Long,
)

data class UtbetalingStatus(
    val id: Long,
    val status: Status,
    val httpStatusKode: Int?,
    val feilMelding: String?,
    val dokumentasjonReferanse: String?,
    val linjer: List<UtbetalingStatusLinje>,
)

data class UtbetalingStatusLinje(
    val periode: Periode,
    val vedtakssats: Int?,
    val beløp: Int,
    val klassekode: String,
)
