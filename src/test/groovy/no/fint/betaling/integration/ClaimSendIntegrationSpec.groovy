package no.fint.betaling.integration

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import no.fint.betaling.claim.*
import no.fint.betaling.common.util.FintClient
import no.fint.betaling.common.util.RestUtil
import no.fint.betaling.model.Claim
import no.fint.betaling.model.ClaimStatus
import no.novari.fint.model.resource.okonomi.faktura.FakturagrunnlagResource
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.reactive.function.client.WebClient
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider
import spock.lang.Specification
import spock.util.concurrent.PollingConditions

import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.function.BiFunction

/**
 * Reproduces the production connection-pool failure through ClaimController's HTTP endpoint.
 *
 * This is an integration test rather than an end-to-end test: it uses the real controller,
 * ClaimRestService, RestUtil, WebClient and Reactor Netty connection pool. Persistence and invoice
 * mapping are mocked because they do not participate in connection acquisition, while the remote
 * FINT API is represented by a real HTTP server whose deliberately slow responses hold connections.
 */
class ClaimSendIntegrationSpec extends Specification {

    private static final int MAX_CONNECTIONS = 100
    private static final int CLAIMS_PER_REQUEST = 160

    MockWebServer fintServer
    ConnectionProvider connectionProvider
    List<ConnectionProvider> connectionProviders = []
    WebTestClient webTestClient
    def executor
    ListAppender poolFailureLogs

    void setup() {
        fintServer = new MockWebServer()
        fintServer.dispatcher = new Dispatcher() {
            @Override
            MockResponse dispatch(RecordedRequest request) {
                // Long enough for unconstrained fan-out to saturate the pool, but short enough
                // for a concurrency limit of 50 to finish within the test client's timeout.
                return new MockResponse()
                        .setResponseCode(201)
                        .setHeader("Location", "/invoice/status/created")
                        .setHeadersDelay(500, TimeUnit.MILLISECONDS)
            }
        }
        fintServer.start()

        connectionProvider = ConnectionProvider.builder("claim-send-reproduction")
                .maxConnections(MAX_CONNECTIONS)
                // Intentionally omit pendingAcquireMaxCount: production does the same, so Reactor
                // uses its default of 2 * maxConnections, i.e. exactly 200.
                .build()
        connectionProviders.add(connectionProvider)

        webTestClient = createWebTestClient(connectionProvider)

        poolFailureLogs = new ListAppender()
        poolFailureLogs.start()
        ((Logger) LoggerFactory.getLogger(ClaimRestService)).addAppender(poolFailureLogs)
        executor = Executors.newFixedThreadPool(2)
    }

    void cleanup() {
        executor?.shutdownNow()
        ((Logger) LoggerFactory.getLogger(ClaimRestService)).detachAppender(poolFailureLogs)
        poolFailureLogs?.stop()
        connectionProviders.each { provider ->
            provider.disposeLater().block(Duration.ofSeconds(5))
        }
        fintServer?.shutdown()
    }

    def 'concurrent POSTs to claim send complete without exhausting the connection pool'() {
        given: 'two endpoint calls which together request 320 connections from the same host'
        def firstOrderNumbers = (1L..CLAIMS_PER_REQUEST).toList()
        def secondOrderNumbers = ((CLAIMS_PER_REQUEST + 1L)..(CLAIMS_PER_REQUEST * 2L)).toList()
        def ready = new CountDownLatch(2)
        def start = new CountDownLatch(1)

        when: 'both calls start a batch at the same time'
        def first = executor.submit({ -> invokeSendEndpoint(firstOrderNumbers, ready, start) } as Callable<Map>)
        def second = executor.submit({ -> invokeSendEndpoint(secondOrderNumbers, ready, start) } as Callable<Map>)
        assert ready.await(5, TimeUnit.SECONDS)
        start.countDown()

        def outcomes = [
                first.get(20, TimeUnit.SECONDS),
                second.get(20, TimeUnit.SECONDS)
        ]
        outcomes.each { awaitBatch(webTestClient, it.batchId as String, CLAIMS_PER_REQUEST) }

        then: 'the upstream was saturated rather than failing before any HTTP connections were made'
        fintServer.requestCount >= MAX_CONNECTIONS

        and: 'no request should be rejected by the connection pool'
        def poolFailure = poolFailureLogs.list
                .collectMany { event -> throwableMessages(event.throwableProxy) }
                .find { it.contains('Pending acquire queue has reached its maximum size of 200') }

        assert !poolFailure: "Reproduced connection pool exhaustion: ${poolFailure}"

        and: 'both endpoint calls should complete successfully'
        outcomes.every { outcome ->
            outcome.error == null && outcome.status?.is2xxSuccessful()
        }
    }

    def 'claim send completes before the 45000ms pending acquire timeout'() {
        given: 'a production-sized pool whose real 45-second timer is accelerated for this test'
        ConnectionProvider timeoutProvider = ConnectionProvider.builder("claim-send-timeout-reproduction")
                .maxConnections(MAX_CONNECTIONS)
                .pendingAcquireTimeout(Duration.ofSeconds(45))
                .pendingAcquireTimer({ Runnable timeoutTask, Duration ignored ->
                    Schedulers.parallel().schedule(timeoutTask, 250, TimeUnit.MILLISECONDS)
                } as BiFunction)
                .build()
        connectionProviders.add(timeoutProvider)
        WebTestClient timeoutWebTestClient = createWebTestClient(timeoutProvider)
        def orderNumbers = (1L..CLAIMS_PER_REQUEST).toList()

        when: 'one endpoint call would leave acquisitions pending without a concurrency limit'
        def outcome = invokeSendEndpoint(timeoutWebTestClient, orderNumbers)
        awaitBatch(timeoutWebTestClient, outcome.batchId as String, CLAIMS_PER_REQUEST)

        then: 'the pool was saturated without overflowing its 200-entry pending queue'
        fintServer.requestCount >= MAX_CONNECTIONS

        and: 'no acquisition should remain pending for the configured timeout'
        def poolTimeout = poolFailureLogs.list
                .collectMany { event -> throwableMessages(event.throwableProxy) }
                .find { it == 'Pool#acquire(Duration) has been pending for more than the configured timeout of 45000ms' }

        assert !poolTimeout: "Reproduced connection pool timeout: ${poolTimeout}"

        and: 'the endpoint call should complete successfully'
        outcome.error == null && outcome.status?.is2xxSuccessful()
    }

    def 'POST and acceptance polling release HTTP connections even with a one-connection pool'() {
        given:
        def provider = ConnectionProvider.builder('single-connection-acceptance')
                .maxConnections(1).pendingAcquireTimeout(Duration.ofMillis(250)).build()
        connectionProviders.add(provider)
        def client = createWebTestClient(provider, true)

        when:
        def outcome = invokeSendEndpoint(client, [1L])

        then:
        outcome.error == null
        outcome.status?.is2xxSuccessful()
        getBatch(client, outcome.batchId as String).status == 'RUNNING'
        awaitBatch(client, outcome.batchId as String, 1)
        fintServer.requestCount == 3
    }

    def 'batch status counts queued, sent, accepted and failed claims for a single submission'() {
        given:
        def finishPolling = new CountDownLatch(1)
        fintServer.dispatcher = new Dispatcher() {
            @Override
            MockResponse dispatch(RecordedRequest request) {
                if (request.method == 'POST') {
                    return new MockResponse().setResponseCode(201).setHeader('Location', '/invoice/status/pending')
                }
                if (request.path == '/invoice/status/pending') {
                    assert finishPolling.await(10, TimeUnit.SECONDS)
                    return new MockResponse().setResponseCode(201).setHeader('Location', '/invoice/accepted')
                }
                return new MockResponse().setResponseCode(200)
            }
        }
        def client = createWebTestClient(connectionProvider, true, 1, 2L)

        when:
        def outcome = invokeSendEndpoint(client, [1L, 2L, 2L, 99_999L])

        then:
        outcome.status.value() == 201
        new PollingConditions(timeout: 5).eventually {
            assert getBatch(client, outcome.batchId as String) == [
                    status: 'RUNNING', total: 2, 'in progress': 1, completed: 0, failed: 0]
        }

        when: 'another submission overlaps with the active batch'
        def overlap = invokeSendEndpoint(client, [1L, 2L])

        then:
        overlap.batchId != outcome.batchId
        getBatch(client, overlap.batchId as String) == [
                status: 'COMPLETED', total: 0, 'in progress': 0, completed: 0, failed: 0]

        when:
        finishPolling.countDown()

        then:
        new PollingConditions(timeout: 5).eventually {
            assert getBatch(client, outcome.batchId as String) == [
                    status: 'COMPLETED', total: 2, 'in progress': 0, completed: 1, failed: 1]
        }
        client.get().uri('/claim/send/{id}/status', UUID.randomUUID()).exchange().expectStatus().isNotFound()

        cleanup:
        finishPolling.countDown()
    }

    private Map invokeSendEndpoint(List<Long> orderNumbers, CountDownLatch ready, CountDownLatch start) {
        ready.countDown()
        assert start.await(5, TimeUnit.SECONDS)

        return invokeSendEndpoint(webTestClient, orderNumbers)
    }

    private static Map invokeSendEndpoint(WebTestClient client, List<Long> orderNumbers) {

        try {
            def result = client.post()
                    .uri('/claim/send')
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(orderNumbers)
                    .exchange()
                    .expectHeader().exists('batchid')
                    .expectBody().isEmpty()
            return [status: result.status, batchId: result.responseHeaders.getFirst('batchid')]
        } catch (Throwable error) {
            return [error: error]
        }
    }

    private static boolean awaitBatch(WebTestClient client, String batchId, int expectedCompleted) {
        new PollingConditions(timeout: 15).eventually {
            assert getBatch(client, batchId) == [status: 'COMPLETED', total: expectedCompleted,
                                               'in progress': 0, completed: expectedCompleted, failed: 0]
        }
        return true
    }

    private static Map getBatch(WebTestClient client, String batchId) {
        return client.get().uri('/claim/send/{id}/status', batchId)
                .exchange().expectStatus().isOk().expectBody(Map).returnResult().responseBody
    }

    private WebTestClient createWebTestClient(ConnectionProvider provider, boolean realPolling = false,
                                              int concurrency = 50, Long failingOrderNumber = null) {
        String baseUrl = fintServer.url("/").toString()
        def webClient = WebClient.builder()
                .baseUrl(baseUrl)
                .clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create(provider).responseTimeout(Duration.ofSeconds(55))))
                .build()

        def restUtil = new RestUtil(webClient)
        restUtil.setBaseUrl(baseUrl)
        ReflectionTestUtils.setField(restUtil, "orgId", "fintlabs.no")

        ClaimDatabaseService claimDatabaseService = Mock()
        InvoiceFactory invoiceFactory = Mock()
        ClaimRepository claimRepository = Mock()
        ClaimRestStatusService claimRestStatusService = realPolling
                ? new ClaimRestStatusService(restUtil, claimRepository) : Mock(ClaimRestStatusService)
        FintClient fintClient = Mock()
        if (!realPolling) {
            claimRestStatusService.processRequest(_ as Claim) >> { Claim claim ->
                Mono.fromCallable {
                    claim.claimStatus = ClaimStatus.ACCEPTED
                    claim
                }
            }
        }

        List<Claim> claims = (1L..(CLAIMS_PER_REQUEST * 2L)).collect { orderNumber ->
            new Claim(orderNumber: orderNumber, claimStatus: ClaimStatus.STORED)
        }
        claimDatabaseService.getUnsentClaims() >> claims
        invoiceFactory.createInvoice(_ as Claim) >> { Claim claim ->
            if (claim.orderNumber == failingOrderNumber) throw new IllegalStateException('Invoice could not be created')
            new FakturagrunnlagResource()
        }

        def claimRestService = new ClaimRestService(
                restUtil,
                fintClient,
                invoiceFactory,
                claimRepository,
                claimDatabaseService,
                claimRestStatusService, concurrency, 20)
        ReflectionTestUtils.setField(claimRestService, "invoiceEndpoint", "/invoice")
        def controller = new ClaimController(
                claimDatabaseService,
                claimRestService,
                Mock(ScheduleService),
                claimRestStatusService,
                new ClaimBatchService(claimDatabaseService, claimRestService, concurrency))

        return WebTestClient.bindToController(controller)
                .configureClient()
                .responseTimeout(Duration.ofSeconds(15))
                .build()
    }

    private static List<String> throwableMessages(IThrowableProxy throwable) {
        List<String> messages = []
        IThrowableProxy current = throwable
        while (current != null) {
            messages.add(current.message ?: '')
            current = current.cause
        }
        return messages
    }
}
