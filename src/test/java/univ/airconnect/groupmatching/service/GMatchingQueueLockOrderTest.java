package univ.airconnect.groupmatching.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import univ.airconnect.analytics.service.AnalyticsService;
import univ.airconnect.chat.service.ChatService;
import univ.airconnect.global.error.BusinessException;
import univ.airconnect.global.error.ErrorCode;
import univ.airconnect.groupmatching.domain.GTeamGender;
import univ.airconnect.groupmatching.domain.GTeamSize;
import univ.airconnect.groupmatching.domain.entity.GMatchResult;
import univ.airconnect.groupmatching.domain.entity.GMatchingQueueLock;
import univ.airconnect.groupmatching.domain.entity.GTemporaryTeamRoom;
import univ.airconnect.groupmatching.repository.GFinalGroupChatRoomRepository;
import univ.airconnect.groupmatching.repository.GMatchResultRepository;
import univ.airconnect.groupmatching.repository.GMatchingQueueLockRepository;
import univ.airconnect.groupmatching.repository.GTemporaryTeamMemberRepository;
import univ.airconnect.groupmatching.repository.GTemporaryTeamRoomRepository;
import univ.airconnect.iap.repository.TicketLedgerRepository;
import univ.airconnect.moderation.service.UserBlockPolicyService;
import univ.airconnect.notification.service.NotificationService;
import univ.airconnect.user.repository.UserProfileRepository;
import univ.airconnect.user.repository.UserRepository;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 대기열을 바꾸는 모든 경로의 잠금 순서: (트랜잭션 밖) 팀 인원 조회 → (트랜잭션 안) 인원별 큐 락 → 팀 행(PK 순서).
 * 예전 코드는 시작/중지가 팀 행을 먼저 잠근 뒤 Redis 락을 1초까지 기다리고 못 잡으면 500으로 실패했고,
 * Redis 락을 쥔 쪽은 그 팀 행을 기다려 서로 엇갈렸다. 순서가 하나면 이런 엇갈림이 생기지 않는다.
 * 실제 MySQL에서의 동시성은 부하 측정(Matching_측정)으로 확인한다. 이 테스트는 호출 순서 계약만 검증한다.
 */
@ExtendWith(MockitoExtension.class)
class GMatchingQueueLockOrderTest {

    @Mock GTemporaryTeamRoomRepository rooms;
    @Mock GTemporaryTeamMemberRepository members;
    @Mock GMatchResultRepository matchResults;
    @Mock GFinalGroupChatRoomRepository finalRooms;
    @Mock UserRepository users;
    @Mock UserProfileRepository profiles;
    @Mock ChatService chat;
    @Mock GMatchingEventPublisher events;
    @Mock NotificationService notifications;
    @Mock GMatchingQueueLockRepository queueLocks;
    @Mock AnalyticsService analytics;
    @Mock TicketLedgerRepository ticketLedger;
    @Mock PlatformTransactionManager transactions;
    @Mock UserBlockPolicyService blocks;
    @Spy ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks GMatchingService service;

    @BeforeEach
    void setUp() {
        lenient().when(queueLocks.existsById(any())).thenReturn(true);
        lenient().when(queueLocks.findForUpdate(any())).thenAnswer(call ->
                Optional.of(GMatchingQueueLock.of(GTeamSize.valueOf(call.getArgument(0)))));
        lenient().when(queueLocks.findForUpdateSkipLocked(any())).thenAnswer(call ->
                Optional.of(GMatchingQueueLock.of(GTeamSize.valueOf(call.getArgument(0)))));
    }

    @Test
    void stop_readsSizeOutsideTransaction_thenQueueLock_thenTeamRow() {
        GTemporaryTeamRoom room = openRoom(100L, GTeamSize.THREE);
        when(rooms.findTeamSizeById(100L)).thenReturn(Optional.of(GTeamSize.THREE));
        when(rooms.findByIdForUpdate(100L)).thenReturn(Optional.of(room));
        when(members.existsByTeamRoomIdAndUserIdAndLeftAtIsNull(100L, 1L)).thenReturn(true);

        service.leaveMatchingQueue(100L, 1L);

        InOrder order = inOrder(rooms, transactions, queueLocks);
        order.verify(rooms).findTeamSizeById(100L);
        order.verify(transactions).getTransaction(any());
        order.verify(queueLocks).findForUpdate("THREE");
        order.verify(rooms).findByIdForUpdate(100L);
    }

    @Test
    void start_takesQueueLockBeforeOwnTeamRow_evenWhenRejected() {
        GTemporaryTeamRoom room = openRoom(100L, GTeamSize.TWO);
        when(rooms.findTeamSizeById(100L)).thenReturn(Optional.of(GTeamSize.TWO));
        when(rooms.findByIdForUpdate(100L)).thenReturn(Optional.of(room));

        assertThatThrownBy(() -> service.startMatching(100L, 999L)).isInstanceOf(BusinessException.class);

        InOrder order = inOrder(queueLocks, rooms);
        order.verify(queueLocks).findForUpdate("TWO");
        order.verify(rooms).findByIdForUpdate(100L);
        verify(transactions).rollback(any());
    }

    @Test
    void cancel_takesQueueLockBeforeOwnTeamRow() {
        when(rooms.findTeamSizeById(100L)).thenReturn(Optional.of(GTeamSize.TWO));
        when(rooms.findByIdForUpdate(100L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.cancelTeamRoom(100L, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.TEAM_ROOM_NOT_FOUND));

        InOrder order = inOrder(queueLocks, rooms);
        order.verify(queueLocks).findForUpdate("TWO");
        order.verify(rooms).findByIdForUpdate(100L);
    }

    @Test
    void missingTeam_failsBeforeAnyLockOrTransaction() {
        when(rooms.findTeamSizeById(100L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.startMatching(100L, 1L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.TEAM_ROOM_NOT_FOUND));
        verify(queueLocks, never()).findForUpdate(any());
        verify(transactions, never()).getTransaction(any());
    }

    @Test
    void queueRowsAreLockedInPrimaryKeyOrder_whileMatchingFollowsWaitingOrder() {
        GTemporaryTeamRoom third = waitingRoom(300L, GTeamGender.M);
        GTemporaryTeamRoom first = waitingRoom(100L, GTeamGender.M);
        GTemporaryTeamRoom second = waitingRoom(200L, GTeamGender.M);
        when(rooms.findQueueWaitingRoomIds(GTeamSize.TWO)).thenReturn(List.of(300L, 100L, 200L));
        when(rooms.findByIdForUpdate(100L)).thenReturn(Optional.of(first));
        when(rooms.findByIdForUpdate(200L)).thenReturn(Optional.of(second));
        when(rooms.findByIdForUpdate(300L)).thenReturn(Optional.of(third));

        assertThat(service.processQueue(GTeamSize.TWO, -1)).isNull(); // 같은 성별끼리라 짝이 없음

        InOrder order = inOrder(queueLocks, rooms);
        order.verify(queueLocks).findForUpdateSkipLocked("TWO");
        order.verify(rooms).findQueueWaitingRoomIds(GTeamSize.TWO);
        order.verify(rooms).findByIdForUpdate(100L);
        order.verify(rooms).findByIdForUpdate(200L);
        order.verify(rooms).findByIdForUpdate(300L);
    }

    @Test
    void worker_skipsWithoutWaitingWhenARequestHoldsTheQueueLock() {
        when(queueLocks.findForUpdateSkipLocked("TWO")).thenReturn(Optional.empty());

        assertThat(service.processQueueUntilStable(GTeamSize.TWO)).isZero();
        assertThat(service.reconcileQueue(GTeamSize.TWO).lockAcquired()).isFalse();

        verify(rooms, never()).findQueueWaitingRoomIds(any());
        verify(rooms, never()).findAllQueueWaitingRooms(any());
        verify(queueLocks, never()).findForUpdate(any());
    }

    @Test
    void missingLockRow_isCreatedOnceInItsOwnTransaction() {
        when(queueLocks.existsById("TWO")).thenReturn(false);

        service.processQueueUntilStable(GTeamSize.TWO);
        service.processQueueUntilStable(GTeamSize.TWO);

        verify(queueLocks, times(1)).saveAndFlush(any(GMatchingQueueLock.class));
    }

    @Test
    void finalization_takesQueueLockBeforeMatchResultAndTeamRows() {
        // 확정 워커도 대기열 경로와 같은 순서로 잠근다. 팀 행부터 잡으면, 그 팀에 들어온 중지 요청
        // (큐 락을 쥐고 팀 행을 기다림)과 엇갈리고, 그사이 풀이 큐 락 대기 요청으로 차면 30초 타임아웃까지 멈춘다.
        GMatchResult result = GMatchResult.create(100L, 200L);
        ReflectionTestUtils.setField(result, "id", 7L);
        when(matchResults.findPendingFinalizationIds(any())).thenReturn(List.of(7L));
        when(matchResults.findById(7L)).thenReturn(Optional.of(result));
        when(rooms.findTeamSizeById(100L)).thenReturn(Optional.of(GTeamSize.TWO));
        when(matchResults.findByIdForUpdate(7L)).thenReturn(Optional.empty());

        assertThat(service.finalizePendingMatches()).isZero();

        InOrder order = inOrder(rooms, transactions, queueLocks, matchResults);
        order.verify(rooms).findTeamSizeById(100L);
        order.verify(transactions).getTransaction(any());
        order.verify(queueLocks).findForUpdate("TWO");
        order.verify(matchResults).findByIdForUpdate(7L);
        verify(analytics, never()).trackServerEvent(any(), any(), any());
    }

    @Test
    void serviceNoLongerDependsOnRedis() {
        assertThat(Arrays.stream(GMatchingService.class.getDeclaredFields())
                .map(field -> field.getType().getName()))
                .noneMatch(type -> type.startsWith("org.springframework.data.redis"));
    }

    private GTemporaryTeamRoom openRoom(Long id, GTeamSize size) {
        GTemporaryTeamRoom room = GTemporaryTeamRoom.createInviteOnly(1L, GTeamGender.M, size);
        ReflectionTestUtils.setField(room, "id", id);
        return room;
    }

    private GTemporaryTeamRoom waitingRoom(Long id, GTeamGender gender) {
        GTemporaryTeamRoom room = GTemporaryTeamRoom.createInviteOnly(id, gender, GTeamSize.TWO);
        ReflectionTestUtils.setField(room, "id", id);
        while (!room.isFull()) room.addMember();
        room.startQueue(id, "queue-" + id);
        return room;
    }
}
