package univ.airconnect.admin;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import univ.airconnect.groupmatching.domain.GTeamSize;
import univ.airconnect.groupmatching.repository.GTemporaryTeamRoomRepository;

import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMostOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 대기열은 MySQL QUEUE_WAITING 행뿐이다. 관찰은 대기 순서 ID 조회 한 번만 하고 아무것도 고치지 않는다. */
class AdminGroupQueueObserverTest {
    private static final Long TEAM_ID = 42L;
    private GTemporaryTeamRoomRepository rooms;
    private AdminGroupQueueObserver observer;
    private boolean emptyBatch;

    @BeforeEach
    void setUp() {
        emptyBatch = false;
        rooms = mock(GTemporaryTeamRoomRepository.class);
        observer = new AdminGroupQueueObserver(rooms);
    }

    @AfterEach
    void onlyTheWaitingIdQueryWasUsed() {
        if (emptyBatch) {
            verifyNoInteractions(rooms);
            return;
        }
        verify(rooms, atMostOnce()).findQueueWaitingRoomIds(any());
        verifyNoMoreInteractions(rooms);
    }

    @ParameterizedTest
    @EnumSource(GTeamSize.class)
    void observesTheRequestedSizeOnly_andFindsOneBasedPosition(GTeamSize size) {
        when(rooms.findQueueWaitingRoomIds(size)).thenReturn(List.of(700L, TEAM_ID, 701L));
        Instant before = Instant.now();

        var result = observer.observe(size, TEAM_ID);

        assertThat(result.presence()).isEqualTo("FOUND");
        assertThat(result.length()).isEqualTo(3);
        assertThat(result.sampledCount()).isEqualTo(3);
        assertThat(result.firstPosition()).isEqualTo(2);
        assertThat(result.occurrences()).isEqualTo(1);
        assertThat(result.invalidCount()).isZero();
        assertThat(result.truncated()).isFalse();
        assertThat(result.observedAt()).isBetween(before, Instant.now());
        verify(rooms).findQueueWaitingRoomIds(size);
    }

    @Test
    void teamNotWaiting_isNotObserved() {
        when(rooms.findQueueWaitingRoomIds(GTeamSize.TWO)).thenReturn(List.of(700L, 701L));

        var result = observer.observe(GTeamSize.TWO, TEAM_ID);

        assertThat(result.presence()).isEqualTo("NOT_OBSERVED");
        assertThat(result.length()).isEqualTo(2);
        assertThat(result.firstPosition()).isNull();
        assertThat(result.occurrences()).isZero();
    }

    @Test
    void emptyQueue_isObservedEmptyRatherThanUnavailable() {
        when(rooms.findQueueWaitingRoomIds(GTeamSize.TWO)).thenReturn(List.of());

        var result = observer.observe(GTeamSize.TWO, TEAM_ID);

        assertThat(result.presence()).isEqualTo("NOT_OBSERVED");
        assertThat(result.length()).isZero();
        assertThat(result.sampledCount()).isZero();
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void exactlyOneThousandEntries_isCompleteAndIncludesTheLastPosition() {
        List<Long> ids = LongStream.rangeClosed(1, AdminGroupQueueObserver.SAMPLE_LIMIT).boxed().toList();
        when(rooms.findQueueWaitingRoomIds(GTeamSize.TWO)).thenReturn(ids);

        var result = observer.observe(GTeamSize.TWO, (long) AdminGroupQueueObserver.SAMPLE_LIMIT);

        assertThat(result.presence()).isEqualTo("FOUND");
        assertThat(result.firstPosition()).isEqualTo(AdminGroupQueueObserver.SAMPLE_LIMIT);
        assertThat(result.truncated()).isFalse();
    }

    @Test
    void teamBeyondSample_isOutsideSampleNotAbsent() {
        List<Long> ids = LongStream.rangeClosed(1, AdminGroupQueueObserver.SAMPLE_LIMIT + 1L).boxed().toList();
        when(rooms.findQueueWaitingRoomIds(GTeamSize.TWO)).thenReturn(ids);

        var beyond = observer.observe(GTeamSize.TWO, AdminGroupQueueObserver.SAMPLE_LIMIT + 1L);

        assertThat(beyond.presence()).isEqualTo("OUTSIDE_SAMPLE");
        assertThat(beyond.length()).isEqualTo(AdminGroupQueueObserver.SAMPLE_LIMIT + 1L);
        assertThat(beyond.sampledCount()).isEqualTo(AdminGroupQueueObserver.SAMPLE_LIMIT);
        assertThat(beyond.truncated()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(GTeamSize.class)
    void batchSharesOneReadAndObservationTime(GTeamSize size) {
        when(rooms.findQueueWaitingRoomIds(size)).thenReturn(List.of(5L, 6L, 7L));

        var result = observer.observeMany(size, List.of(7L, 5L, 99L));

        assertThat(result.get(5L).firstPosition()).isEqualTo(1);
        assertThat(result.get(7L).firstPosition()).isEqualTo(3);
        assertThat(result.get(99L).presence()).isEqualTo("NOT_OBSERVED");
        assertThat(result.get(5L).observedAt()).isEqualTo(result.get(7L).observedAt());
        verify(rooms).findQueueWaitingRoomIds(size);
    }

    @Test
    void emptyBatchNeverReadsTheDatabase() {
        emptyBatch = true;

        assertThat(observer.observeMany(GTeamSize.TWO, List.of())).isEmpty();
    }

    @Test
    void readFailure_marksEveryRequestedTeamUnavailableWithoutDetails() {
        when(rooms.findQueueWaitingRoomIds(GTeamSize.TWO)).thenThrow(new IllegalStateException("db://secret-host"));

        var result = observer.observeMany(GTeamSize.TWO, List.of(1L, 2L));

        assertThat(result).hasSize(2);
        result.values().forEach(queue -> {
            assertThat(queue.presence()).isEqualTo("UNAVAILABLE");
            assertThat(queue.length()).isNull();
            assertThat(queue.sampledCount()).isZero();
            assertThat(queue.firstPosition()).isNull();
            assertThat(queue.toString()).doesNotContain("secret-host");
        });
    }
}
