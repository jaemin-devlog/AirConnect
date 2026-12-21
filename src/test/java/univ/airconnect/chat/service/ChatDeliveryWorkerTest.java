package univ.airconnect.chat.service;

import org.junit.jupiter.api.Test;
import univ.airconnect.chat.repository.ChatDeliveryEventRepository;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ChatDeliveryWorkerTest {
    @Test void stuckHeadIsAttemptedOnlyOncePerRun() {
        var events = mock(ChatDeliveryEventRepository.class);
        var dispatcher = mock(ChatDeliveryDispatcher.class);
        when(events.findDueHeads(any(), any())).thenReturn(List.of(1L));
        doThrow(new IllegalStateException("offline")).when(dispatcher).deliver(1L);
        doThrow(new IllegalStateException("cannot defer")).when(dispatcher).defer(1L);
        new ChatDeliveryWorker(events, dispatcher).retryPending();
        verify(dispatcher, times(1)).deliver(1L);
        verify(dispatcher, times(1)).defer(1L);
    }

    @Test void leavesFreshEventsToTheFastPath() {
        var events = mock(ChatDeliveryEventRepository.class);
        var dispatcher = mock(ChatDeliveryDispatcher.class);
        var worker = new ChatDeliveryWorker(events, dispatcher);
        org.springframework.test.util.ReflectionTestUtils.setField(worker, "fastPathGraceMs", 3000L);
        var cutoff = org.mockito.ArgumentCaptor.forClass(java.time.LocalDateTime.class);
        when(events.findDueHeads(cutoff.capture(), any())).thenReturn(List.of());

        var before = java.time.LocalDateTime.now(java.time.Clock.systemUTC());
        worker.retryPending();

        org.assertj.core.api.Assertions.assertThat(cutoff.getValue())
                .isBeforeOrEqualTo(before.minusSeconds(3).plusNanos(500_000_000L))
                .isAfter(before.minusSeconds(4));
    }

    @Test void continuouslyGrowingBacklogHasBoundedWorkPerRun() {
        var events = mock(ChatDeliveryEventRepository.class);
        var dispatcher = mock(ChatDeliveryDispatcher.class);
        var next = new AtomicLong();
        when(events.findDueHeads(any(), any())).thenAnswer(call -> List.of(next.incrementAndGet()));
        new ChatDeliveryWorker(events, dispatcher).retryPending();
        verify(dispatcher, times(1000)).deliver(anyLong());
    }
}
