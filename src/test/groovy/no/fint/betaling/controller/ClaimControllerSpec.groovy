package no.fint.betaling.controller

import no.fint.betaling.claim.ClaimController
import no.fint.betaling.claim.ClaimBatchService
import no.fint.betaling.claim.ClaimDatabaseService
import no.fint.betaling.claim.ClaimRestService
import no.fint.betaling.claim.ClaimRestStatusService
import no.fint.betaling.claim.ScheduleService
import no.fint.betaling.model.Claim
import no.fint.betaling.model.ClaimStatus
import no.fint.betaling.model.Order
import no.fint.betaling.model.OrderItem
import no.fint.betaling.model.dto.ClaimDto
import no.fint.betaling.model.dto.OrderItemDto
import org.spockframework.spring.SpringBean
import org.springframework.http.HttpStatus
import reactor.core.publisher.Mono
import spock.lang.Specification

class ClaimControllerSpec extends Specification {

    private ClaimController controller

    @SpringBean
    private ClaimRestService claimRestService = Mock(ClaimRestService.class)

    @SpringBean
    private ClaimDatabaseService claimDatabaseService = Mock(ClaimDatabaseService.class)

    @SpringBean
    private ScheduleService scheduleService = Mock(ScheduleService.class)

    @SpringBean
    private ClaimRestStatusService claimRestStatusService = Mock(ClaimRestStatusService.class)

    private ClaimBatchService claimBatchService = Mock()

    void setup() {
        controller = new ClaimController(claimDatabaseService, claimRestService, scheduleService, claimRestStatusService, claimBatchService)
    }

    def "Get all payments"() {
        given:
        def claimDto = createClaim(123L)

        when:
        def response = controller.getAllClaims('', '', null).block()

        then:
        1 * claimDatabaseService.getClaimsDtoByPeriodAndOrganisationnumberAndStatus(_, _, _) >> Mono.just([claimDto])
        1 * claimRestStatusService.setStatusMessages([claimDto]);
        response.statusCode == HttpStatus.OK
        response.getBody() == [claimDto]
    }

    def "Set payment given valid payment returns status ok"() {

        when:
        def response = controller.storeClaim(new Order())

        then:
        1 * claimDatabaseService.storeClaims(_ as Order)
        response.statusCode == HttpStatus.CREATED
    }

    def "Get payment by name given lastname returns list of payments with matching lastname"() {
        given:
        def claim = createClaim(123L)

        when:
        def response = controller.getClaimsByCustomerName('Testesen')

        then:
        1 * claimDatabaseService.getClaimsByCustomerName('Testesen') >> [claim]
        response.statusCode == HttpStatus.OK
        response.getBody() == [claim]
    }

    def "Get payment by orderNumber given valid orderNumber returns list of payments with matching orderNumber"() {
        given:
        def claim = createClaim(123L)

        when:
        def response = controller.getClaimsByOrderNumber(123L).block()

        then:
        1 * claimDatabaseService.getClaimByOrderNumber(123L) >> Mono.just(claim)
        response.statusCode == HttpStatus.OK
        response.getBody() == claim
    }

    def "Send invoices given valid org id sends invoices"() {
        given:
        def batchId = UUID.randomUUID()

        when:
        def response = controller.sendClaims([123L, 654L]).block()

        then:
        1 * claimBatchService.start([123L, 654L]) >> Mono.just(batchId)
        response.statusCode == HttpStatus.CREATED
        response.headers.getFirst('batchid') == batchId.toString()
    }

    def "Get a total count of invoices based on status and on number of days since created"() {
        given:
        int amountOfClaims = 78

        when:
        def response = controller.getCountByStatus(new String[]{ClaimStatus.ERROR.toString()}, '14')

        then:
        1 * claimDatabaseService.countClaimsByStatus([ClaimStatus.ERROR] as ClaimStatus[], '14') >> amountOfClaims
        response.getStatusCode() == HttpStatus.OK
        response.getBody() == amountOfClaims
    }

    private ClaimDto createClaim(long orderNumber) {
        Claim claim = new Claim()
        claim.setOrderNumber(orderNumber)
        claim.setOrderItems(List.of(new OrderItem()))
        def claimDto = new ClaimDto(claim, "test")
        return claimDto
    }
}
