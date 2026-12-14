package no.nav.dagpenger.klageinstans

import com.fasterxml.jackson.annotation.JsonInclude
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.jackson3.jackson
import io.prometheus.metrics.model.registry.PrometheusRegistry
import no.nav.dagpenger.ktor.client.metrics.PrometheusMetricsPlugin
import tools.jackson.databind.DeserializationFeature
import java.time.LocalDate
import java.time.LocalDateTime

private val logger = KotlinLogging.logger {}
private val sikkerlogg = KotlinLogging.logger("tjenestekall")

class KlageHttpKlient(
    private val klageApiUrl: String,
    private val tokenProvider: () -> String,
    private val httpClient: HttpClient = httpClient(),
) {
    suspend fun oversendKlageAnke(
        type: String = "KLAGE",
        behandlingId: String,
        opprettet: LocalDate,
        ident: String,
        fagsakId: String,
        behandlendeEnhet: String,
        hjemler: List<String>,
        kommentar: String? = null,
        tilknyttedeJournalposter: List<Journalposter> = emptyList(),
        prosessFullmektig: ProsessFullmektig? = null,
    ): Result<HttpStatusCode> {
        val body =
            KlageinstansOversendelse(
                type = type,
                sakenGjelder =
                    PersonIdent(
                        id =
                            PersonIdentId(
                                verdi = ident,
                            ),
                    ),
                fagsak =
                    Fagsak(
                        fagsakId = fagsakId,
                        fagsystem = "DAGPENGER",
                    ),
                kildeReferanse = behandlingId,
                brukersKlageMottattVedtaksinstans = opprettet.toString(),
                forrigeBehandlendeEnhet = behandlendeEnhet,
                tilknyttedeJournalposter = tilknyttedeJournalposter,
                hjemler = hjemler,
                prosessFullmektig = prosessFullmektig,
                kommentar = kommentar,
            )
        sikkerlogg.info { "KlageinstansOversendelse for klagebehandling $behandlingId: $body" }
        val result =
            opprettKlage(body).onFailure { throwable ->
                logger.error(throwable) { "Kall til kabal-api feilet for klagebehandling: $behandlingId" }
            }

        if (result.isFailure && Configuration.isDev()) {
            val exception = result.exceptionOrNull()
            if (exception is ClientRequestException &&
                exception.response
                    .bodyAsText()
                    .contains("ugyldig journalpostreferanse")
            ) {
                logger.warn { "Gjør en retry mot kabal med ingen journalpostreferanser" }
                return opprettKlage(body.copy(tilknyttedeJournalposter = emptyList()))
            }
        }

        return result
    }

    private suspend fun opprettKlage(klageinstansOversendelse: KlageinstansOversendelse): Result<HttpStatusCode> =
        runCatching {
            httpClient
                .post(urlString = "$klageApiUrl/api/oversendelse/v4/sak") {
                    header(HttpHeaders.Authorization, "Bearer ${tokenProvider.invoke()}")
                    header(HttpHeaders.ContentType, ContentType.Application.Json)
                    setBody(klageinstansOversendelse)
                }.status
        }
}

private data class KlageinstansOversendelse(
    val type: String = "KLAGE",
    val sakenGjelder: PersonIdent,
    val klager: PersonIdent? = null,
    val prosessFullmektig: ProsessFullmektig? = null,
    val fagsak: Fagsak,
    val kildeReferanse: String,
    val dvhReferanse: String? = null,
    val hjemler: List<String>,
    val forrigeBehandlendeEnhet: String,
    val tilknyttedeJournalposter: List<Journalposter>,
    val brukersKlageMottattVedtaksinstans: String,
    val frist: LocalDate? = null,
    val sakMottattKaTidspunkt: LocalDateTime? = null,
    val ytelse: String = "DAG_DAG",
    val kommentar: String? = null,
    val hindreAutomatiskSvarbrev: Boolean? = null,
    val saksbehandlerIdentForTildeling: String? = null,
)

data class Journalposter(
    val type: String,
    val journalpostId: String,
)

private data class Fagsak(
    val fagsakId: String,
    val fagsystem: String,
)

internal data class PersonIdent(
    val id: PersonIdentId,
)

data class ProsessFullmektig(
    val id: PersonIdentId? = null,
    val navn: String? = null,
    val adresse: Adresse? = null,
)

data class PersonIdentId(
    val type: String = "PERSON",
    val verdi: String,
) {
    override fun toString(): String = "$type:${verdi.take(6)}"
}

data class Adresse(
    val addresselinje1: String?,
    val addresselinje2: String?,
    val addresselinje3: String?,
    val postnummer: String?,
    val poststed: String?,
    val land: String = "NO",
)

fun httpClient(
    prometheusRegistry: PrometheusRegistry = PrometheusRegistry.defaultRegistry,
    engine: HttpClientEngine = CIO.create { },
) = HttpClient(engine) {
    expectSuccess = true

    install(ContentNegotiation) {
        jackson {
            disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            changeDefaultPropertyInclusion { it.withValueInclusion(JsonInclude.Include.NON_NULL) }
        }
    }

    install(Logging) {
        logger =
            object : Logger {
                override fun log(message: String) {
                    no.nav.dagpenger.klageinstans.logger
                        .info { message }
                }
            }
        level = LogLevel.INFO
    }

    install(PrometheusMetricsPlugin) {
        this.baseName = "dp_send_til_ka_klage_http_klient"
        this.registry = prometheusRegistry
    }
}
