package no.nav.aap.utbetal.server

import com.papsign.ktor.openapigen.model.info.InfoModel
import com.papsign.ktor.openapigen.route.apiRouting
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.prometheusmetrics.PrometheusConfig
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import no.nav.aap.komponenter.config.configForKey
import no.nav.aap.komponenter.dbconnect.transaction
import no.nav.aap.komponenter.dbmigrering.Migrering
import no.nav.aap.komponenter.miljo.Miljø
import no.nav.aap.komponenter.server.auth.IdentityProvider
import no.nav.aap.komponenter.server.commonKtorModule
import no.nav.aap.motor.Motor
import no.nav.aap.motor.api.motorApi
import no.nav.aap.motor.retry.RetryService
import no.nav.aap.tilgang.AuthorizationMachineToMachineConfig
import no.nav.aap.tilgang.AuthorizationRouteConfig
import no.nav.aap.tilgang.TeamAap
import no.nav.aap.utbetal.admin.hentMigreringStatus
import no.nav.aap.utbetal.admin.hentStatus
import no.nav.aap.utbetal.admin.hentUtbetalingsmeldingStatus
import no.nav.aap.utbetal.admin.hentUtbetalingsmeldinger
import no.nav.aap.utbetal.admin.hentUtbetalingtidslinjeForSaksnummer
import no.nav.aap.utbetal.hendelse.kafka.KafkaKonsumentKonfig
import no.nav.aap.utbetal.hendelse.kafka.KafkaKonsument
import no.nav.aap.utbetal.hendelse.konsument.UTBETALING_STATUS_TOPIC
import no.nav.aap.utbetal.hendelse.konsument.UtbetalingStatusKonsument
import no.nav.aap.utbetal.migrering.erSakMigrert
import no.nav.aap.utbetal.migrering.migrerSak
import no.nav.aap.utbetal.migrering.migrering
import no.nav.aap.utbetal.server.prosessering.ProsesseringsJobber
import no.nav.aap.utbetal.server.prosessering.nytt_grensesnitt.SendUtbetalingsmeldingUtfører
import no.nav.aap.utbetal.simulering.simulering
import no.nav.aap.utbetal.simulering.simuleringV2
import no.nav.aap.utbetal.tilkjentytelse.tilkjentYtelse
import no.nav.aap.utbetal.trekk.hentTrekkListe
import no.nav.aap.utbetal.trekk.hentTrekkListeAlle
import no.nav.aap.utbetal.utbetaling.hent
import org.slf4j.LoggerFactory
import java.util.*
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

private const val ANTALL_WORKERS = 4

class App

val prometheus = PrometheusMeterRegistry(PrometheusConfig.DEFAULT)

fun PrometheusMeterRegistry.uhåndtertExceptionTeller(type: String): Counter =
    this.counter("behandlingsflyt_uhaandtert_exception_total", listOf(Tag.of("type", type)))


fun main() {
    Thread.currentThread().setUncaughtExceptionHandler { _, e ->
        LoggerFactory.getLogger(App::class.java).error("Uhåndtert feil av type ${e.javaClass}.", e)
        prometheus.uhåndtertExceptionTeller(e::class.java.name).increment()
    }

    val authConfig = AuthorizationMachineToMachineConfig(
        authorizedAzps = listOfNotNull(
            configForKey("BEHANDLINGSFLYT_AZP")?.let(UUID::fromString)
        )
    )

    embeddedServer(Netty, 8080) { server(DbConfig(), authConfig, true) }.start(wait = true)
}

internal fun Application.server(dbConfig: DbConfig, authConfig: AuthorizationRouteConfig, startStatusKonsument: Boolean) {
    commonKtorModule(
        prometheus, InfoModel(
            title = "AAP - Utbetal",
            description = """
                For å teste API i dev, besøk
                <a href="https://azure-token-generator.intern.dev.nav.no/api/m2m?aud=dev-gcp:aap:utbetal">Token Generator</a> for å få token.
                
                For å test lokalt:
                <pre>curl -s -XPOST http://localhost:8081/token  | jq -r '.access_token' | pbcopy</pre>
                """.trimIndent()
        ), IdentityProvider.ENTRA_ID
    )

    install(StatusPages) {
        exception<Throwable> { call, cause ->
            LoggerFactory.getLogger(App::class.java)
                .warn("Ukjent feil ved kall til '{}'", call.request.local.uri, cause)
            call.respond(status = HttpStatusCode.InternalServerError, message = ErrorRespons(cause.message))
        }
    }

    val dataSource = initDatasource(dbConfig)
    Migrering.migrate(dataSource)

    val motor = motor(dataSource, prometheus)

    if (startStatusKonsument) {
        startUtbetalingStatusEventKonsument(dataSource)
    }

    val påkrevdeRollerMotor = if (Miljø.erProd()) listOf(TeamAap.id) else emptyList()
    
    routing {
        authenticate(IdentityProvider.ENTRA_ID.value) {
            apiRouting {
                tilkjentYtelse(dataSource, prometheus, authConfig)
                hent(dataSource, prometheus, authConfig)
                simulering(dataSource, prometheus, authConfig)
                motorApi(dataSource, påkrevdeRollerMotor)
                hentTrekkListe(dataSource, prometheus, authConfig)
                hentTrekkListeAlle(dataSource, prometheus, authConfig)
                hentStatus(dataSource, prometheus)
                hentMigreringStatus(dataSource, prometheus)
                hentUtbetalingtidslinjeForSaksnummer(dataSource, prometheus)
                simuleringV2(dataSource, prometheus, authConfig)
                migrering(dataSource, prometheus)
                migrerSak(dataSource, prometheus)
                erSakMigrert(dataSource, prometheus, authConfig)
                hentUtbetalingsmeldingStatus(dataSource, prometheus)
                hentUtbetalingsmeldinger(dataSource, prometheus)
            }
        }
        actuator(prometheus, motor)
    }
}


fun Application.motor(dataSource: DataSource, prometheus: MeterRegistry): Motor {
    val motor = Motor(
        dataSource = dataSource,
        antallKammer = ANTALL_WORKERS,
        prometheus = prometheus,
        jobber = ProsesseringsJobber.alle(),
        enableV2 = {true},
    )

    dataSource.transaction { dbConnection ->
        RetryService(dbConnection).enable()
    }

    monitor.subscribe(ApplicationStarted) {
        motor.start()
    }

    monitor.subscribe(ApplicationStopped) { application ->
        application.environment.log.info("Server har stoppet")
        motor.stop()
        SendUtbetalingsmeldingUtfører.lukkProdusent()
        // Release resources and unsubscribe from events
        application.monitor.unsubscribe(ApplicationStarted) {}
        application.monitor.unsubscribe(ApplicationStopped) {}
    }

    return motor
}


class DbConfig(
    val jdbcUrl: String = System.getenv("NAIS_DATABASE_UTBETAL_UTBETAL_JDBC_URL"),
    val database: String = System.getenv("NAIS_DATABASE_UTBETAL_UTBETAL_DATABASE"),
    val username: String = System.getenv("NAIS_DATABASE_UTBETAL_UTBETAL_USERNAME"),
    val password: String = System.getenv("NAIS_DATABASE_UTBETAL_UTBETAL_PASSWORD")
)

fun initDatasource(dbConfig: DbConfig) = HikariDataSource(HikariConfig().apply {
    jdbcUrl = dbConfig.jdbcUrl
    username = dbConfig.username
    password = dbConfig.password
    maximumPoolSize = 10 + (ANTALL_WORKERS * 2)
    minimumIdle = 1
    driverClassName = "org.postgresql.Driver"
    connectionTestQuery = "SELECT 1"
    metricRegistry = prometheus
})

internal data class ErrorRespons(val message: String?)

private fun Routing.actuator(prometheus: PrometheusMeterRegistry, motor: Motor) {
    route("/actuator") {
        get("/metrics") {
            call.respond(prometheus.scrape())
        }

        get("/live") {
            val status = HttpStatusCode.OK
            call.respond(status, "Oppe!")
        }

        get("/ready") {
            if (motor.kjører()) {
                val status = HttpStatusCode.OK
                call.respond(status, "Oppe!")
            } else {
                call.respond(HttpStatusCode.ServiceUnavailable, "Kjører ikke")
            }
        }
    }
}

fun Application.startUtbetalingStatusEventKonsument(dataSource: DataSource): KafkaKonsument<String, String> {
    val konsument = UtbetalingStatusKonsument(
        config = KafkaKonsumentKonfig(),
        dataSource = dataSource,
        closeTimeout = AppConfig.stansArbeidTimeout
    )
    monitor.subscribe(ApplicationStarted) {
        val t = Thread {
            konsument.konsumer()
        }
        t.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, e ->
            log.error("Konsumering av $UTBETALING_STATUS_TOPIC ble lukket pga uhåndtert feil", e)
        }
        t.start()
    }
    monitor.subscribe(ApplicationStopping) { env ->
        // ktor sine eventer kjøres synkront, så vi må kjøre dette asynkront for ikke å blokkere nedstengings-sekvensen
        env.launch(Dispatchers.IO) {
            konsument.lukk()
        }
    }

    return konsument
}

private object AppConfig {
    // Matcher terminationGracePeriodSeconds for podden i Kubernetes-manifestet ("nais.yaml")
    private val kubernetesTimeout = 30.seconds

    // Tid før ktor avslutter uansett. Må være litt mindre enn `kubernetesTimeout`.
    private val shutdownTimeout = kubernetesTimeout - 2.seconds

    // Tid appen får til å fullføre påbegynte requests, jobber etc. Må være mindre enn `endeligShutdownTimeout`.
    private val shutdownGracePeriod = shutdownTimeout - 3.seconds

    // Tid appen får til å avslutte Motor, Kafka, etc
    val stansArbeidTimeout = shutdownGracePeriod - 1.seconds

}

