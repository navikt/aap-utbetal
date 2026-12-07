package no.nav.aap.utbetal.migrering

import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.DBConnection
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.json.DefaultJsonMapper
import no.nav.aap.komponenter.tidslinje.Tidslinje
import no.nav.aap.komponenter.type.Periode
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingDetaljer
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusHendelse
import no.nav.aap.utbetal.klienter.helved.Migrering
import no.nav.aap.utbetal.klienter.helved.MigreringRequest
import no.nav.aap.utbetal.klienter.helved.UtbetalingKlient
import no.nav.aap.utbetal.kodeverk.Status
import no.nav.aap.utbetal.tilkjentytelse.TilkjentYtelseRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingStatusRepository
import no.nav.aap.utbetal.utbetaling.GjeldendeAvventPeriode
import no.nav.aap.utbetal.utbetaling.GjeldendeAvventPeriodeRepository
import no.nav.aap.utbetal.utbetaling.MeldeperiodeUtbetalingMappingRepository
import no.nav.aap.utbetal.utbetaling.SakUtbetaling
import no.nav.aap.utbetal.utbetaling.SakUtbetalingRepository
import no.nav.aap.utbetal.utbetaling.Utbetaling
import no.nav.aap.utbetal.utbetaling.UtbetalingData
import no.nav.aap.utbetal.utbetaling.UtbetalingRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingService
import no.nav.aap.utbetal.utbetaling.Utbetalingsmelding
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import no.nav.aap.utbetal.kodeverk.UtbetalingsmeldingType
import no.nav.aap.utbetal.utbetaling.MeldeperiodeUtbetalingIdMap
import no.nav.aap.utbetal.utbetaling.MeldeperiodeUtbetalingIdMapping
import no.nav.aap.utbetal.utbetaling.UtbetalingJobbService
import no.nav.aap.utbetaling.UtbetalingStatus
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.LocalDateTime
import java.util.*
import javax.sql.DataSource
import kotlin.time.measureTimedValue


data class Migreringsresultat(
    val migrerteSaker: List<Saksnummer>,
    val feiledeMigreringer: List<Saksnummer>
)

class UtførMigreringService(private val utbetalingKlient: UtbetalingKlient) {

    private val log: Logger = LoggerFactory.getLogger(javaClass)

    @Deprecated("Skal ikke brukes lengre. Lar den ligge til migrering er ferdig.")
    fun utførMigrering( dataSource: DataSource, maxAntall: Int, dryRun: Boolean = true): Migreringsresultat {
        val (resultat, duration) = measureTimedValue {
            val sakerTilMigrering = dataSource.transaction(readOnly = true) { connection ->
                SakUtbetalingRepository(connection).hentSakerForMigrering(maxAntall)
            }
            log.info("Fant ${sakerTilMigrering.size} saker til migrering")

            val migrerteSaker = mutableListOf<Saksnummer>()
            val feiledeMigreringer = mutableListOf<Saksnummer>()
            val antallSaker = sakerTilMigrering.size
            sakerTilMigrering.forEachIndexed { index, sakUtbetaling ->
                try {
                    // Utfør hver enkelt migrering som egen transaksjon. Det siste som skjer er at migreringstjenesten
                    // til Utsjekk kalles(REST), og hvis den feiler så rulles mugrering tilbake.
                    dataSource.transaction { connection ->
                        utførMigrering(connection, sakUtbetaling.saksnummer, dryRun)
                    }
                    migrerteSaker.add(sakUtbetaling.saksnummer)
                    log.info("Migrering av sak ${sakUtbetaling.saksnummer} fullført (${index+1} av $antallSaker)")
                } catch (e: Throwable) {
                    feiledeMigreringer.add(sakUtbetaling.saksnummer)
                    log.error("Feil ved migrering av sak ${sakUtbetaling.saksnummer}: ${e.message}", e)
                }
            }
            Migreringsresultat(migrerteSaker,feiledeMigreringer)
        }
        log.info("Migrering av ${resultat.migrerteSaker.size} saker fullført på ${duration.inWholeSeconds} sekunder. Feilede migreringer: ${resultat.feiledeMigreringer.size}")
        return resultat
    }

    fun opprettMigreringsjobber(connection: DBConnection, maxAntall: Int, dryRun: Boolean = true): Migreringsresultat {
        val sakerTilMigrering = SakUtbetalingRepository(connection).hentSakerForMigrering(maxAntall)
        val utbetalingJobbService = UtbetalingJobbService(connection)
        if (!dryRun) {
            sakerTilMigrering.forEach { sakUtbetaling ->
                utbetalingJobbService.migrerSakJobb(sakUtbetalingId = sakUtbetaling.id, saksnummer = sakUtbetaling.saksnummer.toString())
            }
        }
        return Migreringsresultat(sakerTilMigrering.map {it.saksnummer}, emptyList()) // Returnerer tom liste siden vi ikke har feilede migrering nå
    }
/*
    fun utførMigrering(connection: DBConnection, saksnummer: Saksnummer, dryRun: Boolean) {

        val sakUtbetaling = SakUtbetalingRepository(connection).hent(saksnummer)
            ?: throw IllegalArgumentException("Fant ikke rad i sak_utbetaling for saksnummer $saksnummer.")

        // Ikke gjør noe dersom saken allerede er migrert
        if (sakUtbetaling.migrertTilKafka != null) {
            return
        }

        // Opprett UtbetalingStatus for alle tilkjent ytelse. Status hentes fra utbetalinger.
        opprettUtbetalingStatus(connection, saksnummer, dryRun)

        // Opprett gjeldende avvent utbetaling historikk for saken.
        opprettGjeldendeAvventUtbetalingHistorikk(connection, sakUtbetaling, dryRun)

        // Opprett mapping for alle utbetalinger knyttet til denne saken. Hentes ut med utbetaling-tidslinje. Komprimeres for å unngå unødvendige splitter.
        val utbetalingTidslinje = UtbetalingService(connection).lagUtbetalingTidslinje(saksnummer).komprimer()
        val periodeTilUidMap = opprettUtbetalingMapping(connection, sakUtbetaling, utbetalingTidslinje, dryRun)

        val migreringRequest = MigreringRequest(periodeTilUidMap.values.toSet().map { Migrering(it, it) })
        if (!dryRun) {
            // Sett sak_utbetaling til migrert
            SakUtbetalingRepository(connection).settMigrertTilKafka(saksnummer)

            if (migreringRequest.items.isNotEmpty()) {
                // Kall utsjekk sin migreringstjeneste.
                utbetalingKlient.migrering(migreringRequest)
                log.info("Uid mapping for sak $saksnummer utført")
            } else {
                log.info("Ingen uid mapping for sak $saksnummer")
            }
        }
    }
*/
    fun utførMigrering(connection: DBConnection, saksnummer: Saksnummer, dryRun: Boolean) {
        val utbetalinger = UtbetalingRepository(connection).hent(saksnummer)
        val alleUtbetalingsIder = utbetalinger.map { it.utbetalingRef }.toSet()
        val migreringRequest = MigreringRequest(alleUtbetalingsIder.map { Migrering(it, it) })
        if (migreringRequest.items.isNotEmpty()) {
            // Kall utsjekk sin migreringstjeneste.
            if (!dryRun) {
                utbetalingKlient.migrering(migreringRequest)
            }
            log.info("Migrert mot Utsjekk $saksnummer med $migreringRequest")
        } else {
            log.info("Ingen migrering mot utsjekk for sak $saksnummer")
        }
    }


    private fun opprettUtbetalingStatus(connection: DBConnection, saksnummer: Saksnummer, dryRun: Boolean) {
        val tilkjentYtelseListe = TilkjentYtelseRepository(connection).hentAlleTilkjentYtelseForSaksnummer(saksnummer)

        val utbetalingerForSak = UtbetalingRepository(connection).hent(saksnummer)
        val alleUtbetalingerErBekreftet = utbetalingerForSak.all { it.utbetalingStatus == UtbetalingStatus.BEKREFTET }

        val utbetalingerPerTilkjentYtelseId = utbetalingerForSak.groupBy { it.tilkjentYtelseId }

        val utbetalingStatusRepository = UtbetalingStatusRepository(connection)
        val utbetalingsmeldingRepository = UtbetalingsmeldingRepository(connection)
        tilkjentYtelseListe.forEach { tilkjentYtelse ->
            if (alleUtbetalingerErBekreftet) {
                // Finn tidspunkt for bekreftelse av utbetaling. Henter det fra siste utbetaling for saken, og dersom det ikke finnes, sett til nå.
                val utbetalingBekreftetTidspunkt = utbetalingerForSak.map { it.utbetalingEndret ?: it.utbetalingOversendt } .lastOrNull() ?: LocalDateTime.now()

                val utbetalingerForTilkjentYtelse: List<Utbetaling> = utbetalingerPerTilkjentYtelseId[tilkjentYtelse.id] ?: emptyList()

                if (!dryRun) {
                    val sakUtbetaling = SakUtbetalingRepository(connection).hent(tilkjentYtelse.saksnummer)
                        ?: throw IllegalStateException("Fant ikke sak_utbetaling for saksnummer ${tilkjentYtelse.saksnummer}")
                    utbetalingsmeldingRepository.hent(tilkjentYtelse.behandlingsreferanse)
                        ?: utbetalingsmeldingRepository.lagre(
                            Utbetalingsmelding(
                                sakUtbetalingId = sakUtbetaling.id,
                                tilkjentYtelseId = tilkjentYtelse.id!!,
                                referanse = tilkjentYtelse.behandlingsreferanse,
                                utbetalingsmeldingType = UtbetalingsmeldingType.MIGRERT_UTBETALING,
                                melding = DefaultJsonMapper.toJson(utbetalingerForTilkjentYtelse),
                            )
                        )
                    utbetalingStatusRepository.oppdaterUtbetalingsstatus(
                        tilkjentYtelseId = tilkjentYtelse.id!!,
                        referanse = tilkjentYtelse.behandlingsreferanse,
                        utbetalingStatusHendelse = UtbetalingStatusHendelse(
                            status = Status.OK,
                            detaljer = UtbetalingDetaljer(
                                ytelse = "AAP",
                                linjer = listOf(), //Vi har ikke disse linjene. Dette kommer kun i status hendelsen fra Utsjekk.
                            ),
                        ),
                        statusEndringTidspunkt = utbetalingBekreftetTidspunkt,
                        migrertFraGammeltApi = true
                    )
                }
            } else {
                throw IllegalStateException("Ikke alle utbetalinger for sak $saksnummer er bekreftet. Kan ikke opprette utbetaling status for tilkjent ytelse ${tilkjentYtelse.id}")
            }

        }
    }

    private fun opprettGjeldendeAvventUtbetalingHistorikk(connection: DBConnection, sakUtbetaling: SakUtbetaling, dryRun: Boolean) {
        val sakUtbetalingId = sakUtbetaling.id
        val avventHistorikk = UtbetalingRepository(connection).hentUtbetalingAvventHistorikk(sakUtbetaling.saksnummer)
        var gjeldendeAvventPeriode = avventHistorikk.firstOrNull()
        if (gjeldendeAvventPeriode != null) {
            val gjeldendeAvventPeriodeRepo = GjeldendeAvventPeriodeRepository(connection)
            log.info("For sakUtbetalingId $sakUtbetalingId lagres gjelde avvent periode: $gjeldendeAvventPeriode")
            if (!dryRun) {
                gjeldendeAvventPeriodeRepo.lagre(GjeldendeAvventPeriode(sakUtbetalingId, gjeldendeAvventPeriode.avvent), gjeldendeAvventPeriode.vedtakstidspunkt)
            }
            avventHistorikk.drop(1).forEach {avventPeriode ->
                if (avventPeriode.avvent != gjeldendeAvventPeriode) {
                    gjeldendeAvventPeriode = avventPeriode
                    log.info("For sakUtbetalingId $sakUtbetalingId lagres gjelde avvent periode: $gjeldendeAvventPeriode")
                    if (!dryRun) {
                        gjeldendeAvventPeriodeRepo.lagre(GjeldendeAvventPeriode(sakUtbetalingId, gjeldendeAvventPeriode.avvent), gjeldendeAvventPeriode.vedtakstidspunkt)
                    }
                }
            }
        }
    }

    private fun opprettUtbetalingMapping(
        connection: DBConnection,
        sakUtbetaling: SakUtbetaling,
        utbetalingTidslinje: Tidslinje<UtbetalingData>,
        dryRun: Boolean
    ): MeldeperiodeUtbetalingIdMap {

        val uidTilPerioderMap = mutableMapOf<UUID, MutableList<Periode>>()
        utbetalingTidslinje.segmenter().forEach { s ->
            val periodeList = uidTilPerioderMap[s.verdi.utbetalingRef]
            if (periodeList == null) {
                uidTilPerioderMap[s.verdi.utbetalingRef] = mutableListOf(s.periode)
            } else {
                uidTilPerioderMap[s.verdi.utbetalingRef] = (periodeList + s.periode).toMutableList()
            }
        }

        val meldeperiodeUtbetalingMappingRepository = MeldeperiodeUtbetalingMappingRepository(connection)

        if (!dryRun) {
            val meldeperiodeUtbetalingIdMappinger = mutableListOf<MeldeperiodeUtbetalingIdMapping>()
            uidTilPerioderMap.forEach { (uid, perioder) ->
                perioder.forEach { periode ->
                    meldeperiodeUtbetalingIdMappinger.add(MeldeperiodeUtbetalingIdMapping(periode, uid))
                }
            }
            meldeperiodeUtbetalingMappingRepository.lagreMeldeperiodeUtbetalingMapping(sakUtbetaling.id, meldeperiodeUtbetalingIdMappinger)
        }

        return meldeperiodeUtbetalingMappingRepository.hentMeldeperiodeUtbetalingMapping(sakUtbetaling.id)
    }

}