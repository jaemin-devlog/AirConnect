package univ.airconnect.chat.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import univ.airconnect.chat.repository.ChatDeliveryEventRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class ChatDeliveryWorker {
    private final ChatDeliveryEventRepository events;
    private final ChatDeliveryDispatcher dispatcher;

    /**
     * 방금 커밋된 이벤트는 빠른 경로(ChatDeliveryExecutor)가 보내므로 재시도 워커는 이만큼 지난 이벤트만 잡는다.
     * 이 유예가 없으면 부하가 걸려 빠른 경로 큐가 밀릴 때 워커가 같은 이벤트를 동시에 FOR UPDATE로 잡으려 해,
     * 행 잠금 대기와 헛도는 조회만 늘었다(초당 30건 측정: 이벤트 17,112건에 잠금 조회 24,884번).
     */
    @Value("${chat.delivery.fast-path-grace-ms:3000}")
    private long fastPathGraceMs;

    @Scheduled(fixedDelayString = "${chat.delivery.retry-delay-ms:1000}", scheduler = "chatDeliveryScheduler")
    public void retryPending() {
        Set<Long> attempted = new HashSet<>();
        // Re-query heads after each round so a recovered room drains without 1s per event.
        // Cap work and avoid spinning on a failed/deferred/concurrently locked head.
        while (attempted.size() < 1000) {
            var heads = events.findDueHeads(LocalDateTime.now(Clock.systemUTC()).minusNanos(fastPathGraceMs * 1_000_000L),
                    PageRequest.of(0, Math.min(100, 1000 - attempted.size())));
            boolean progressed = false;
            for (Long id : heads) {
                if (!attempted.add(id)) continue;
                progressed = true;
                try { dispatcher.deliver(id); }
                catch (RuntimeException failure) {
                    log.warn("Chat delivery retained for retry. eventId={}", id, failure);
                    try { dispatcher.defer(id); }
                    catch (RuntimeException deferFailure) { log.error("Cannot defer chat delivery {}", id, deferFailure); }
                }
            }
            if (!progressed) break;
        }
    }
}
