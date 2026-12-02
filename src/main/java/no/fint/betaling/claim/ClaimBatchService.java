package no.fint.betaling.claim;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import no.fint.betaling.model.Claim;
import no.fint.betaling.model.ClaimStatus;
import no.fint.betaling.model.dto.ClaimBatchStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class ClaimBatchService {

    private final ClaimDatabaseService claimDatabaseService;
    private final ClaimRestService claimRestService;
    private final int concurrency;
    private final Set<Long> activeOrderNumbers = new HashSet<>();
    private final Map<UUID, Batch> activeBatches = new ConcurrentHashMap<>();
    private final Cache<UUID, ClaimBatchStatus> completedBatches = Caffeine.newBuilder()
            .expireAfterWrite(Duration.ofHours(2))
            .build();

    public ClaimBatchService(ClaimDatabaseService claimDatabaseService, ClaimRestService claimRestService,
                             @Value("${fint.betaling.claim-send-max-concurrency:50}") int concurrency) {
        this.claimDatabaseService = claimDatabaseService;
        this.claimRestService = claimRestService;
        this.concurrency = concurrency;
    }

    public Mono<UUID> start(List<Long> orderNumbers) {
        return Mono.deferContextual(context -> Mono.fromCallable(() -> {
            UUID batchId = UUID.randomUUID();
            List<Claim> claims = reserveClaims(new HashSet<>(orderNumbers));
            Batch batch = new Batch(claims);
            activeBatches.put(batchId, batch);

            Flux.fromIterable(claims)
                    .flatMap(claim -> send(batch, claim), concurrency)
                    .doOnComplete(() -> {
                        completedBatches.put(batchId, batch.status());
                        activeBatches.remove(batchId);
                    })
                    .contextWrite(context)
                    .subscribeOn(Schedulers.boundedElastic())
                    .subscribe(ignored -> {}, error -> log.error("Failed to send claim batch {}", batchId, error));
            return batchId;
        }).subscribeOn(Schedulers.boundedElastic()));
    }

    public Mono<ClaimBatchStatus> getStatus(UUID batchId) {
        return Mono.defer(() -> {
            Batch active = activeBatches.get(batchId);
            return Mono.justOrEmpty(active == null ? completedBatches.getIfPresent(batchId) : active.status());
        });
    }

    private synchronized List<Claim> reserveClaims(Set<Long> requested) {
        if (requested.isEmpty()) return List.of();

        return claimDatabaseService.getUnsentClaims().stream()
                .filter(claim -> requested.contains(claim.getOrderNumber()))
                .filter(claim -> activeOrderNumbers.add(claim.getOrderNumber()))
                .toList();
    }

    private synchronized void releaseClaim(long orderNumber) {
        activeOrderNumbers.remove(orderNumber);
    }

    private Mono<ClaimStatus> send(Batch batch, Claim claim) {
        long orderNumber = claim.getOrderNumber();
        return Mono.defer(() -> claimRestService.sendClaim(claim, () -> batch.update(orderNumber, ClaimStatus.SENT)))
                .map(result -> result.getClaimStatus() == ClaimStatus.ACCEPTED ? ClaimStatus.ACCEPTED : ClaimStatus.SEND_ERROR)
                .defaultIfEmpty(ClaimStatus.SEND_ERROR)
                .onErrorResume(error -> {
                    log.error("Failed to send claim {}", orderNumber, error);
                    return Mono.just(ClaimStatus.SEND_ERROR);
                })
                .doOnNext(status -> {
                    batch.update(orderNumber, status);
                    releaseClaim(orderNumber);
                });
    }

    private static final class Batch {
        private final Map<Long, ClaimStatus> statuses = new HashMap<>();

        private Batch(List<Claim> claims) {
            claims.forEach(claim -> statuses.put(claim.getOrderNumber(), ClaimStatus.STORED));
        }

        private synchronized void update(long orderNumber, ClaimStatus status) {
            statuses.put(orderNumber, status);
        }

        private synchronized ClaimBatchStatus status() {
            long inProgress = 0;
            long completed = 0;
            long failed = 0;
            for (ClaimStatus status : statuses.values()) {
                switch (status) {
                    case SENT -> inProgress++;
                    case ACCEPTED -> completed++;
                    case SEND_ERROR -> failed++;
                    default -> { }
                }
            }

            int total = statuses.size();
            ClaimBatchStatus.Status status = total == completed + failed
                    ? ClaimBatchStatus.Status.COMPLETED : ClaimBatchStatus.Status.RUNNING;
            return new ClaimBatchStatus(status, total, inProgress, completed, failed);
        }
    }
}
