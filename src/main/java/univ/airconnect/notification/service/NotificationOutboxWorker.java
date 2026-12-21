package univ.airconnect.notification.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import univ.airconnect.notification.domain.entity.NotificationOutbox;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * outbox를 주기적으로 가져와 외부 푸시를 발송하는 워커다.
 *
 * <p>묶음 하나의 발송을 동시에 진행하고 응답을 한꺼번에 기다린다. 묶음 전체가 FCM 장애로 실패하면
 * 발송을 잠시 멈추고(간격을 두 배씩 늘리며 최대 1분), 멈춘 뒤에는 1건만 꺼내 FCM이 돌아왔는지 확인한다.
 * 확인 발송이 성공하면 원래 묶음 크기로 돌아간다. 상태는 이 인스턴스에만 있으며, Blue-Green 전환 중
 * 두 앱이 함께 떠 있으면 각자 판단한다.</p>
 */
@Component
@RequiredArgsConstructor
@Slf4j
@ConditionalOnProperty(value = "notification.outbox.worker.enabled", havingValue = "true", matchIfMissing = false)
public class NotificationOutboxWorker {

    private static final int DEFAULT_BATCH_SIZE = 100;
    private static final int PROBE_BATCH_SIZE = 1;
    private static final Duration CLAIM_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration INITIAL_PAUSE = Duration.ofSeconds(5);
    private static final Duration MAX_PAUSE = Duration.ofMinutes(1);

    private final NotificationOutboxService notificationOutboxService;
    private final NotificationOutboxDispatchService notificationOutboxDispatchService;

    // pushDeliveryScheduler(스레드 1개)에서만 읽고 쓴다.
    private Duration pause = Duration.ZERO;
    private LocalDateTime pausedUntil = null;

    /**
     * 발송 가능한 outbox를 batch 단위로 처리한다.
     */
    @Scheduled(fixedDelayString = "${notification.outbox.worker.delay-ms:1000}", scheduler = "pushDeliveryScheduler")
    public void drain() {
        LocalDateTime now = LocalDateTime.now();
        if (pausedUntil != null && now.isBefore(pausedUntil)) {
            return;
        }
        boolean probing = pausedUntil != null;
        List<NotificationOutbox> batch = notificationOutboxService.claimNextBatch(probing ? PROBE_BATCH_SIZE : DEFAULT_BATCH_SIZE);
        if (batch.isEmpty()) {
            return;
        }

        Duration nextPause = probing ? min(pause.multipliedBy(2), MAX_PAUSE) : INITIAL_PAUSE;
        NotificationOutboxDispatchService.BatchOutcome outcome =
                notificationOutboxDispatchService.dispatchAll(batch.stream().map(NotificationOutbox::getId).toList(), nextPause);

        if (outcome.providerOutage()) {
            pause = nextPause;
            pausedUntil = outcome.retryAt();
            log.warn("Pausing push delivery until {} (pause={}s)", pausedUntil, nextPause.toSeconds());
        } else if (probing && outcome.attempted() > 0) {
            // 확인 발송에 FCM이 장애 오류가 아닌 응답(성공, 무효 토큰 등)을 줬으면 FCM은 돌아온 것이다.
            log.info("Push delivery resumed after provider outage");
            pause = Duration.ZERO;
            pausedUntil = null;
        }
    }

    /**
     * 장애나 프로세스 중단으로 고아가 된 PROCESSING 행을 복구한다.
     */
    @Scheduled(fixedDelayString = "${notification.outbox.worker.recovery-delay-ms:60000}")
    public void recoverStuckClaims() {
        notificationOutboxService.recoverTimedOutProcessing(CLAIM_TIMEOUT);
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
