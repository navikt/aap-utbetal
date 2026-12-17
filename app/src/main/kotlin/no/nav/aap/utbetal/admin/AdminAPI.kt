package no.nav.aap.utbetal.admin

import com.papsign.ktor.openapigen.route.path.normal.NormalOpenAPIRoute
import com.papsign.ktor.openapigen.route.response.respond
import com.papsign.ktor.openapigen.route.route
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import no.nav.aap.behandlingsflyt.kontrakt.sak.Saksnummer
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.json.DefaultJsonMapper
import no.nav.aap.tilgang.AuthorizationParamPathConfig
import no.nav.aap.tilgang.Drift
import no.nav.aap.tilgang.DriftLes
import no.nav.aap.tilgang.Operasjon
import no.nav.aap.tilgang.RollerConfig
import no.nav.aap.tilgang.SakPathParam
import no.nav.aap.tilgang.authorizedGet
import no.nav.aap.utbetal.httpCallCounter
import no.nav.aap.utbetal.utbetaling.UtbetalingStatusRepository
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingMedStatus
import no.nav.aap.utbetal.utbetaling.UtbetalingsmeldingRepository
import javax.sql.DataSource

private val harDriftsRolleConfig = RollerConfig(listOf(DriftLes, Drift))

fun NormalOpenAPIRoute.hentUtbetalingsmeldingStatus(dataSource: DataSource, prometheus: PrometheusMeterRegistry) =
    route("/admin/utbetalingsmelding/status").authorizedGet<Unit, UtbetalingStatusAntallDto>(harDriftsRolleConfig) {
        prometheus.httpCallCounter("/admin/utbetalingsmelding/status").increment()
        val antallUtbetalingerPerStatus = dataSource.transaction(readOnly = true) { connection ->
            UtbetalingStatusRepository(connection).antallUtbetalingerPerStatus()
        }
        respond(response = UtbetalingStatusAntallDto(antallPerStatus = antallUtbetalingerPerStatus))
    }

fun NormalOpenAPIRoute.hentUtbetalingsmeldinger(dataSource: DataSource, prometheus: PrometheusMeterRegistry) =
    route("/admin/utbetalingsmelding/{saksnummer}").authorizedGet<SaksnummerParameter, List<UtbetalingsmeldingMedStatusDto>>(
        AuthorizationParamPathConfig(
            sakPathParam = SakPathParam("saksnummer"),
            operasjon = Operasjon.DRIFT_LES,
        )
    ) { params->
        prometheus.httpCallCounter("/admin/utbetalingsmelding").increment()
        val utbetalingsmeldingerMedStatus = dataSource.transaction(readOnly = true) { connection ->
            UtbetalingsmeldingRepository(connection).hent(Saksnummer(params.saksnummer))
        }
        respond(response = utbetalingsmeldingerMedStatus.tilDto())
    }

private fun List<UtbetalingsmeldingMedStatus>.tilDto() =
    map {
        UtbetalingsmeldingMedStatusDto(
            referanse = it.utbetalingsmelding.referanse,
            utbetalingsmeldingType = it.utbetalingsmelding.utbetalingsmeldingType,
            melding = it.utbetalingsmelding.melding.prettyFormatJson(),
            opprettet = it.utbetalingsmelding.opprettet,
            status = it.status,
        )
    }

private fun String.prettyFormatJson() = DefaultJsonMapper.objectMapper().readTree(this).toPrettyString()
