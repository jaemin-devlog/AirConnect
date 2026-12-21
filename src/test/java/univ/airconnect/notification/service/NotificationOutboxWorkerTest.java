package univ.airconnect.notification.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import univ.airconnect.notification.domain.PushProvider;
import univ.airconnect.notification.domain.entity.NotificationOutbox;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class NotificationOutboxWorkerTest {

    @Mock
    private NotificationOutboxService notificationOutboxService;
    @Mock
    private NotificationOutboxDispatchService notificationOutboxDispatchService;

    @Test
    void drainSendsTheWholeClaimedBatchThroughRecipientRevalidation() {
        when(notificationOutboxService.claimNextBatch(100)).thenReturn(List.of(outbox(4L), outbox(5L)));
        when(notificationOutboxDispatchService.dispatchAll(eq(List.of(4L, 5L)), eq(Duration.ofSeconds(5))))
                .thenReturn(new NotificationOutboxDispatchService.BatchOutcome(2, 2, false, null));

        worker().drain();

        verify(notificationOutboxDispatchService).dispatchAll(List.of(4L, 5L), Duration.ofSeconds(5));
    }

    @Test
    void providerOutagePausesDeliveryThenProbesWithOneItemAndResumesOnAnswer() {
        NotificationOutboxWorker worker = worker();
        LocalDateTime retryAt = LocalDateTime.now().plusSeconds(5);
        when(notificationOutboxService.claimNextBatch(100)).thenReturn(List.of(outbox(4L)));
        when(notificationOutboxDispatchService.dispatchAll(List.of(4L), Duration.ofSeconds(5)))
                .thenReturn(new NotificationOutboxDispatchService.BatchOutcome(1, 0, true, retryAt));

        worker.drain();
        worker.drain(); // 멈춘 동안에는 아무것도 꺼내지 않는다

        verify(notificationOutboxService).claimNextBatch(100);
        verify(notificationOutboxService, never()).claimNextBatch(1);

        // 멈춤이 끝나면 1건만 꺼내 확인한다. 실패하면 간격을 두 배로 늘린다.
        ReflectionTestUtils.setField(worker, "pausedUntil", LocalDateTime.now().minusSeconds(1));
        when(notificationOutboxService.claimNextBatch(1)).thenReturn(List.of(outbox(5L)));
        when(notificationOutboxDispatchService.dispatchAll(List.of(5L), Duration.ofSeconds(10)))
                .thenReturn(new NotificationOutboxDispatchService.BatchOutcome(1, 0, true, LocalDateTime.now().plusSeconds(10)));
        worker.drain();
        assertThat(ReflectionTestUtils.getField(worker, "pause")).isEqualTo(Duration.ofSeconds(10));

        // 확인 발송이 성공하면 원래 묶음 크기로 돌아간다.
        ReflectionTestUtils.setField(worker, "pausedUntil", LocalDateTime.now().minusSeconds(1));
        when(notificationOutboxService.claimNextBatch(1)).thenReturn(List.of(outbox(6L)));
        when(notificationOutboxDispatchService.dispatchAll(List.of(6L), Duration.ofSeconds(20)))
                .thenReturn(new NotificationOutboxDispatchService.BatchOutcome(1, 1, false, null));
        worker.drain();

        assertThat(ReflectionTestUtils.getField(worker, "pausedUntil")).isNull();
        assertThat(ReflectionTestUtils.getField(worker, "pause")).isEqualTo(Duration.ZERO);
    }

    @Test
    void pauseNeverGrowsBeyondOneMinute() {
        NotificationOutboxWorker worker = worker();
        ReflectionTestUtils.setField(worker, "pause", Duration.ofSeconds(40));
        ReflectionTestUtils.setField(worker, "pausedUntil", LocalDateTime.now().minusSeconds(1));
        when(notificationOutboxService.claimNextBatch(1)).thenReturn(List.of(outbox(7L)));
        when(notificationOutboxDispatchService.dispatchAll(List.of(7L), Duration.ofMinutes(1)))
                .thenReturn(new NotificationOutboxDispatchService.BatchOutcome(1, 0, true, LocalDateTime.now().plusMinutes(1)));

        worker.drain();

        assertThat(ReflectionTestUtils.getField(worker, "pause")).isEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void emptyBatchDoesNotCallDispatch() {
        when(notificationOutboxService.claimNextBatch(anyInt())).thenReturn(List.of());

        worker().drain();

        verify(notificationOutboxDispatchService, never()).dispatchAll(org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.any());
    }

    private NotificationOutboxWorker worker() {
        return new NotificationOutboxWorker(notificationOutboxService, notificationOutboxDispatchService);
    }

    private NotificationOutbox outbox(Long id) {
        NotificationOutbox outbox = NotificationOutbox.create(
                id,
                2L,
                id,
                PushProvider.FCM,
                "token-" + id,
                "title",
                "body",
                "{}",
                LocalDateTime.now()
        );
        ReflectionTestUtils.setField(outbox, "id", id);
        return outbox;
    }
}
