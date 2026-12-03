package no.fint.betaling.claim;

import lombok.extern.slf4j.Slf4j;
import no.fint.betaling.model.Claim;
import no.fint.betaling.model.ClaimStatus;
import no.fint.betaling.model.ClaimsDatePeriod;
import no.fint.betaling.model.Order;
import no.fint.betaling.model.dto.ClaimBatchStatus;
import no.fint.betaling.model.dto.ClaimDto;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import reactor.core.publisher.Mono;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping(value = "/claim")
public class ClaimController {

    private final ClaimDatabaseService claimDatabaseService;

    private final ClaimRestService claimRestService;

    private final ScheduleService scheduleService;

    private final ClaimRestStatusService claimRestStatusService;
    private final ClaimBatchService claimBatchService;

    public ClaimController(ClaimDatabaseService claimDatabaseService, ClaimRestService claimRestService, ScheduleService scheduleService,
                           ClaimRestStatusService claimRestStatusService, ClaimBatchService claimBatchService) {
        this.claimDatabaseService = claimDatabaseService;
        this.claimRestService = claimRestService;
        this.scheduleService = scheduleService;
        this.claimRestStatusService = claimRestStatusService;
        this.claimBatchService = claimBatchService;
    }

    @PostMapping
    public ResponseEntity<List<Claim>> storeClaim(@RequestBody Order order) {
        log.info("Received order: {}", order);
        return ResponseEntity.status(HttpStatus.CREATED).body(claimDatabaseService.storeClaims(order));
    }

    @PostMapping("/send")
    public Mono<ResponseEntity<Void>> sendClaims(@RequestBody List<Long> orderNumbers) {
        log.info("Send claims for order number: {}", orderNumbers);
        return claimBatchService.start(orderNumbers)
                .map(batchId -> ResponseEntity.status(HttpStatus.CREATED)
                        .header("batchid", batchId.toString())
                        .build());
    }

    @GetMapping("/send/{batchId}/status")
    public Mono<ResponseEntity<ClaimBatchStatus>> getSendStatus(@PathVariable UUID batchId) {
        return claimBatchService.getStatus(batchId)
                .map(status -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status))
                .defaultIfEmpty(ResponseEntity.notFound().build());
    }

    @GetMapping
    public Mono<ResponseEntity<List<ClaimDto>>> getAllClaims(@RequestParam(required = false) String periodSelection,
                                                             @RequestParam(required = false) String schoolSelection,
                                                             @RequestParam(required = false) String[] status) {

        return claimDatabaseService.getClaimsDtoByPeriodAndOrganisationnumberAndStatus(
                        toDatePeriod(periodSelection), schoolSelection, toClaimStatus(status))
                .map(claims -> {
                    claimRestStatusService.setStatusMessages(claims);
                    return ResponseEntity.ok(claims);
                });
    }

    @GetMapping("/name/{name}")
    public ResponseEntity<List<Claim>> getClaimsByCustomerName(@PathVariable String name) {
        return ResponseEntity.ok(claimDatabaseService.getClaimsByCustomerName(name));
    }

    @GetMapping("/order-number/{order-number}")
    public Mono<ResponseEntity<ClaimDto>> getClaimsByOrderNumber(@PathVariable(value = "order-number") long orderNumber) {
        return claimDatabaseService.getClaimByOrderNumber(orderNumber)
                .map(ResponseEntity::ok);
    }

    @GetMapping("/status/{status}")
    public ResponseEntity<List<Claim>> getClaimsByStatus(@PathVariable String[] status) {
        return ResponseEntity.ok(claimDatabaseService.getClaimsByStatus(toClaimStatus(status)));
    }

    @GetMapping("/count/status/{status}")
    public ResponseEntity<Integer> getCountByStatus(@PathVariable String[] status,
                                                    @RequestParam(required = false) String days) {
        return ResponseEntity.ok(claimDatabaseService.countClaimsByStatus(toClaimStatus(status), days));
    }

    /**
     * @deprecated <p>This endpoint is being replaced by /count/status/{status}</p>
     */
    @Deprecated
    @GetMapping("/count/by-status/{status}")
    public ResponseEntity<Integer> getCountByStatusOld(@PathVariable String[] status,
                                                       @RequestParam(required = false) String days) {
        return ResponseEntity.ok(claimDatabaseService.countClaimsByStatus(toClaimStatus(status), days));
    }

    @DeleteMapping("/order-number/{order-number}")
    public ResponseEntity cancelClaimsByID(@PathVariable("order-number") long orderNumber) {
        claimDatabaseService.cancelClaim(orderNumber);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/update/all")
    public void updateAll() {
//        scheduleService.updateAcceptedClaims();
//        scheduleService.updateIssuedClaims();
//        scheduleService.updateUpdateErrorClaims();
    }

    @PostMapping(("update/status"))
    public Mono<ResponseEntity<Void>> updateClaimsStatus(@RequestParam(required = false) String periodSelection,
                                                         @RequestParam(required = false) String schoolSelection,
                                                         @RequestParam(required = false) String[] status) {

        return claimRestService
                .updateClaimsForPeriodAndOrganisation(toDatePeriod(periodSelection), schoolSelection, toClaimStatus(status))
                .then(Mono.just(new ResponseEntity<Void>(HttpStatus.OK)));
    }

    private ClaimStatus[] toClaimStatus(String[] status) {
        if (status != null && status.length > 0) {
            return Arrays.stream(status).map(ClaimStatus::valueOf).toArray(ClaimStatus[]::new);
        } else {
            return null;
        }
    }

    private ClaimsDatePeriod toDatePeriod(String periodSelection) {
        if (StringUtils.isBlank(periodSelection)) periodSelection = ClaimsDatePeriod.ALL.name();
        return ClaimsDatePeriod.valueOf(periodSelection);
    }
}
