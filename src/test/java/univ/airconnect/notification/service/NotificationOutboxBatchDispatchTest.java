package univ.airconnect.notification.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import univ.airconnect.auth.domain.entity.SocialProvider;
import univ.airconnect.chat.repository.ChatMessageRepository;
import univ.airconnect.chat.repository.ChatRoomMemberRepository;
import univ.airconnect.chat.repository.ChatRoomRepository;
import univ.airconnect.notification.domain.NotificationDeliveryStatus;
import univ.airconnect.notification.domain.PushPlatform;
import univ.airconnect.notification.domain.PushProvider;
import univ.airconnect.notification.domain.entity.NotificationOutbox;
import univ.airconnect.notification.domain.entity.PushDevice;
import univ.airconnect.notification.repository.NotificationOutboxRepository;
import univ.airconnect.notification.repository.PushDeviceRepository;
import univ.airconnect.user.domain.UserStatus;
import univ.airconnect.user.domain.entity.User;
import univ.airconnect.user.repository.UserRepository;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import univ.airconnect.notification.service.PushNotificationSender.PushSendResult;

/**
 * 묶음 발송: 응답을 한꺼번에 기다리는지, FCM 장애일 때 시도 횟수를 쓰지 않고 되돌리는지 확인한다.
 */
@ExtendWith(MockitoExtension.class)
class NotificationOutboxBatchDispatchTest {

    @Mock
    private NotificationOutboxRepository notificationOutboxRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private PushDeviceRepository pushDeviceRepository;
    @Mock
    private PushNotificationSender pushNotificationSender;
    @Mock
    private ChatRoomRepository chatRoomRepository;
    @Mock
    private ChatRoomMemberRepository chatRoomMemberRepository;
    @Mock
    private ChatMessageRepository chatMessageRepository;

    private NotificationOutboxDispatchService service;

    @BeforeEach
    void setUp() {
        service = new NotificationOutboxDispatchService(
                notificationOutboxRepository,
                userRepository,
                pushDeviceRepository,
                pushNotificationSender,
                chatRoomRepository,
                chatRoomMemberRepository,
                chatMessageRepository,
                new org.springframework.transaction.support.AbstractPlatformTransactionManager() {
                    protected Object doGetTransaction() { return new Object(); }
                    protected void doBegin(Object tx, org.springframework.transaction.TransactionDefinition definition) {}
                    protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                    protected void doRollback(org.springframework.transaction.support.DefaultTransactionStatus status) {}
                }
        );
    }

    @Test
    void startsEveryPushInTheBatchBeforeWaitingForAnyResponse() {
        List<NotificationOutbox> outboxes = List.of(stubbed(1), stubbed(2), stubbed(3));
        List<CompletableFuture<PushSendResult>> issued = new ArrayList<>();
        AtomicInteger maxOutstanding = new AtomicInteger();
        when(pushNotificationSender.sendAsync(any(), any())).thenAnswer(invocation -> {
            long outstanding = issued.stream().filter(f -> !f.isDone()).count() + 1;
            maxOutstanding.accumulateAndGet((int) outstanding, Math::max);
            CompletableFuture<PushSendResult> future = CompletableFuture.supplyAsync(
                    () -> PushSendResult.success("m-" + issued.size()),
                    CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS));
            issued.add(future);
            return future;
        });

        var outcome = service.dispatchAll(ids(outboxes), Duration.ofSeconds(5));

        assertThat(maxOutstanding.get()).isEqualTo(3);
        assertThat(outcome.succeeded()).isEqualTo(3);
        assertThat(outcome.providerOutage()).isFalse();
        assertThat(outboxes).allSatisfy(o -> assertThat(o.getStatus()).isEqualTo(NotificationDeliveryStatus.SENT));
    }

    @Test
    void wholeBatchFailingWithProviderOutageIsDeferredWithoutConsumingAttempts() {
        List<NotificationOutbox> outboxes = List.of(stubbed(1), stubbed(2));
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.retryableFailure("UNAVAILABLE", "fcm down")));
        LocalDateTime before = LocalDateTime.now();

        var outcome = service.dispatchAll(ids(outboxes), Duration.ofSeconds(5));

        assertThat(outcome.providerOutage()).isTrue();
        assertThat(outcome.retryAt()).isAfterOrEqualTo(before.plusSeconds(5));
        assertThat(outboxes).allSatisfy(o -> {
            assertThat(o.getStatus()).isEqualTo(NotificationDeliveryStatus.PENDING);
            assertThat(o.getAttemptCount()).isZero();
            assertThat(o.getNextAttemptAt()).isEqualTo(outcome.retryAt());
            assertThat(o.getDispatchToken()).isNull();
        });
    }

    @Test
    void outageDeferralNeverExhaustsAttemptsEvenAcrossManyOutageBatches() {
        NotificationOutbox outbox = stubbed(1);
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.retryableFailure("UNAVAILABLE", "fcm down")));

        for (int round = 0; round < 5; round++) {
            service.dispatchAll(List.of(outbox.getId()), Duration.ofSeconds(5));
            outbox.claim();
        }

        assertThat(outbox.getAttemptCount()).isZero();
        assertThat(outbox.getStatus()).isNotEqualTo(NotificationDeliveryStatus.FAILED);
    }

    @Test
    void partialFailureInABatchIsNotAnOutageAndKeepsPerItemRetryCounting() {
        NotificationOutbox ok = stubbed(1);
        NotificationOutbox failed = stubbed(2);
        when(pushNotificationSender.sendAsync(any(), any())).thenAnswer(invocation -> {
            NotificationOutbox target = invocation.getArgument(0);
            return CompletableFuture.completedFuture(target == ok
                    ? PushSendResult.success("m-1")
                    : PushSendResult.retryableFailure("UNAVAILABLE", "one failure"));
        });

        var outcome = service.dispatchAll(List.of(ok.getId(), failed.getId()), Duration.ofSeconds(5));

        assertThat(outcome.providerOutage()).isFalse();
        assertThat(ok.getStatus()).isEqualTo(NotificationDeliveryStatus.SENT);
        assertThat(failed.getStatus()).isEqualTo(NotificationDeliveryStatus.PENDING);
        assertThat(failed.getAttemptCount()).isEqualTo(1);
    }

    @Test
    void unansweredPushesAreCancelledAtTheBatchDeadlineAndDeferredAsAnOutage() {
        ReflectionTestUtils.setField(service, "waitTimeout", Duration.ofMillis(200));
        List<NotificationOutbox> outboxes = List.of(stubbed(1), stubbed(2));
        List<CompletableFuture<PushSendResult>> issued = new ArrayList<>();
        when(pushNotificationSender.sendAsync(any(), any())).thenAnswer(invocation -> {
            CompletableFuture<PushSendResult> neverAnswered = new CompletableFuture<>();
            issued.add(neverAnswered);
            return neverAnswered;
        });
        long started = System.nanoTime();

        var outcome = service.dispatchAll(ids(outboxes), Duration.ofSeconds(5));

        // 두 건을 합쳐 마감 한 번(200ms)만 기다린다. 건별로 기다렸다면 400ms 이상 걸린다.
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(390));
        assertThat(issued).allSatisfy(f -> assertThat(f.isCancelled()).isTrue());
        assertThat(outcome.providerOutage()).isTrue();
        assertThat(outboxes).allSatisfy(o -> assertThat(o.getAttemptCount()).isZero());
    }

    @Test
    void nonOutageFailuresAreNeverDeferred() {
        NotificationOutbox outbox = stubbed(1);
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.failed("INVALID_ARGUMENT", "bad payload")));

        var outcome = service.dispatchAll(List.of(outbox.getId()), Duration.ofSeconds(5));

        assertThat(outcome.providerOutage()).isFalse();
        assertThat(outbox.getStatus()).isEqualTo(NotificationDeliveryStatus.FAILED);
    }

    @Test
    void singleDispatchKeepsTheOriginalRetryAccounting() {
        NotificationOutbox outbox = stubbed(1);
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.retryableFailure("UNAVAILABLE", "fcm down")));

        service.dispatch(outbox.getId());

        assertThat(outbox.getStatus()).isEqualTo(NotificationDeliveryStatus.PENDING);
        assertThat(outbox.getAttemptCount()).isEqualTo(1);
    }

    @Test
    void wholeBatchHittingTheSendQuotaIsDeferredLikeAnOutage() {
        List<NotificationOutbox> outboxes = List.of(stubbed(1), stubbed(2));
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.retryableFailure("QUOTA_EXCEEDED", "429")));

        LocalDateTime before = LocalDateTime.now();

        var outcome = service.dispatchAll(ids(outboxes), Duration.ofSeconds(10));

        assertThat(outcome.providerOutage()).isTrue();
        // FCM 문서: 한도 초과는 Retry-After가 없으면 최소 1분 뒤에 다시 보낸다.
        assertThat(outcome.retryAt()).isAfterOrEqualTo(before.plusMinutes(1));
        assertThat(outboxes).allSatisfy(o -> {
            assertThat(o.getStatus()).isEqualTo(NotificationDeliveryStatus.PENDING);
            assertThat(o.getAttemptCount()).isZero();
        });
    }

    @Test
    void outageWaitsAtLeastAsLongAsTheRetryAfterHeaderAsks() {
        List<NotificationOutbox> outboxes = List.of(stubbed(1), stubbed(2));
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(
                PushSendResult.retryableFailure("UNAVAILABLE", "503").withRetryAfter(Duration.ofSeconds(90))));
        LocalDateTime before = LocalDateTime.now();

        var outcome = service.dispatchAll(ids(outboxes), Duration.ofSeconds(10));

        assertThat(outcome.providerOutage()).isTrue();
        assertThat(outcome.retryAt()).isAfterOrEqualTo(before.plusSeconds(90)).isBefore(before.plusSeconds(100));
    }

    @Test
    void shortRetryAfterNeverShortensTheOutagePause() {
        List<NotificationOutbox> outboxes = List.of(stubbed(1));
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(CompletableFuture.completedFuture(
                PushSendResult.retryableFailure("UNAVAILABLE", "503").withRetryAfter(Duration.ofSeconds(2))));
        LocalDateTime before = LocalDateTime.now();

        var outcome = service.dispatchAll(ids(outboxes), Duration.ofSeconds(10));

        assertThat(outcome.retryAt()).isAfterOrEqualTo(before.plusSeconds(10));
    }

    @Test
    void apnsAuthFailureIsAConfigurationProblemAndKeepsCountingAttempts() {
        NotificationOutbox outbox = stubbed(1);
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.retryableFailure("THIRD_PARTY_AUTH_ERROR", "apns cert")));

        var outcome = service.dispatchAll(List.of(outbox.getId()), Duration.ofSeconds(5));

        assertThat(outcome.providerOutage()).isFalse();
        assertThat(outbox.getAttemptCount()).isEqualTo(1);
    }

    @Test
    void oneItemFailingToBeginDoesNotStopTheRestOfTheBatch() {
        NotificationOutbox ok = stubbed(2);
        when(notificationOutboxRepository.findByIdForUpdate(100L)).thenThrow(new IllegalStateException("db hiccup"));
        when(pushNotificationSender.sendAsync(any(), any())).thenReturn(
                CompletableFuture.completedFuture(PushSendResult.success("m-2")));

        var outcome = service.dispatchAll(List.of(100L, ok.getId()), Duration.ofSeconds(5));

        assertThat(outcome.attempted()).isEqualTo(1);
        assertThat(ok.getStatus()).isEqualTo(NotificationDeliveryStatus.SENT);
        verify(pushNotificationSender).sendAsync(ok, PushPlatform.ANDROID);
    }

    private NotificationOutbox stubbed(int n) {
        long outboxId = 1000L + n;
        long userId = 10L + n;
        long deviceId = 20L + n;
        String token = "token-" + n;
        NotificationOutbox outbox = NotificationOutbox.create(
                500L + n, userId, deviceId, PushProvider.FCM, token, "제목", "본문",
                "{\"notificationType\":\"MATCH_REQUEST_RECEIVED\"}", LocalDateTime.now());
        ReflectionTestUtils.setField(outbox, "id", outboxId);
        outbox.claim();

        User user = User.create(SocialProvider.KAKAO, "social-" + userId, "u" + userId + "@test.local");
        ReflectionTestUtils.setField(user, "id", userId);
        ReflectionTestUtils.setField(user, "status", UserStatus.ACTIVE);

        PushDevice device = PushDevice.register(userId, "device-" + n, PushPlatform.ANDROID, PushProvider.FCM, token,
                null, true, "1.0.0", "15", "ko-KR", "Asia/Seoul", LocalDateTime.now());
        ReflectionTestUtils.setField(device, "id", deviceId);

        when(notificationOutboxRepository.findByIdForUpdate(outboxId)).thenReturn(Optional.of(outbox));
        when(userRepository.findByIdForUpdate(userId)).thenReturn(Optional.of(user));
        when(pushDeviceRepository.findByIdForUpdate(deviceId)).thenReturn(Optional.of(device));
        return outbox;
    }

    private List<Long> ids(List<NotificationOutbox> outboxes) {
        return outboxes.stream().map(NotificationOutbox::getId).toList();
    }
}
