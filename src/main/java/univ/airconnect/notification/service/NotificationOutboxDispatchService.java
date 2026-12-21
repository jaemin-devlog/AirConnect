package univ.airconnect.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import univ.airconnect.notification.domain.NotificationDeliveryStatus;
import univ.airconnect.notification.domain.entity.NotificationOutbox;
import univ.airconnect.notification.domain.entity.PushDevice;
import univ.airconnect.notification.repository.NotificationOutboxRepository;
import univ.airconnect.notification.repository.PushDeviceRepository;
import univ.airconnect.chat.domain.entity.ChatMessage;
import univ.airconnect.chat.domain.entity.ChatRoomMember;
import univ.airconnect.chat.repository.ChatMessageRepository;
import univ.airconnect.chat.repository.ChatRoomMemberRepository;
import univ.airconnect.chat.repository.ChatRoomRepository;
import univ.airconnect.user.domain.UserStatus;
import univ.airconnect.user.domain.entity.User;
import univ.airconnect.user.repository.UserRepository;

import java.time.LocalDateTime;
import java.util.concurrent.*;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Propagation;

/**
 * outbox 발송 직전에 현재 사용자와 푸시 디바이스 소유권을 다시 검증한다.
 *
 * Starts the asynchronous provider call while authorization locks are held, then
 * releases DB locks before awaiting the provider response. Completion is fenced per attempt.
 *
 * <p>한 묶음의 발송을 모두 시작한 뒤 응답을 한꺼번에 기다린다. 기다리는 동안 DB 연결과 락은 쥐지 않고,
 * 요청 스레드나 발송 스레드를 늘리지 않는다. 동시 요청은 Firebase SDK가 원래 갖고 있는 스레드 풀(100개)과
 * 연결 풀(FCM 주소당 최대 100개)로 나간다. 묶음 크기 100도 이 한도와 같다.</p>
 *
 * <p>묶음 전체가 FCM 쪽 오류로만 실패하면 FCM 장애로 보고, 그 시도는 시도 횟수에 넣지 않고 되돌린다.
 * 장애가 길어져도 알림이 시도 3번을 다 써서 FAILED로 끝나지 않게 하기 위함이다.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationOutboxDispatchService {

    static final String RECIPIENT_NOT_ACTIVE = "RECIPIENT_NOT_ACTIVE";
    static final String PUSH_DEVICE_NOT_FOUND = "PUSH_DEVICE_NOT_FOUND";
    static final String PUSH_DEVICE_INACTIVE = "PUSH_DEVICE_INACTIVE";
    static final String PUSH_PERMISSION_REVOKED = "PUSH_PERMISSION_REVOKED";
    static final String PUSH_DEVICE_OWNER_CHANGED = "PUSH_DEVICE_OWNER_CHANGED";
    static final String PUSH_PROVIDER_CHANGED = "PUSH_PROVIDER_CHANGED";
    static final String PUSH_TOKEN_CHANGED = "PUSH_TOKEN_CHANGED";
    static final String CHAT_ROOM_ACCESS_REVOKED = "CHAT_ROOM_ACCESS_REVOKED";
    static final String CHAT_MESSAGE_NOT_AVAILABLE = "CHAT_MESSAGE_NOT_AVAILABLE";
    static final String CHAT_PUSH_PAYLOAD_INVALID = "CHAT_PUSH_PAYLOAD_INVALID";

    private static final int MAX_ATTEMPTS = 3;
    /**
     * 이 오류들은 특정 알림이 아니라 FCM 쪽 상태(장애, 응답 없음, 전송 한도 초과)를 뜻한다.
     * 한도 초과(QUOTA_EXCEEDED, RESOURCE_EXHAUSTED)는 기기 하나에 몰린 경우에도 오지만, 묶음 전체가
     * 성공 없이 이 오류로 실패할 때만 멈추므로 기기 하나의 한도 초과로는 발송이 멈추지 않는다.
     * THIRD_PARTY_AUTH_ERROR(APNs 인증서 문제)는 기다려도 풀리지 않는 설정 문제라서 넣지 않는다.
     */
    private static final java.util.Set<String> PROVIDER_OUTAGE_CODES = java.util.Set.of(
            "UNAVAILABLE", "INTERNAL", "DEADLINE_EXCEEDED", "PROVIDER_FAILURE", "INTERRUPTED",
            "QUOTA_EXCEEDED", "RESOURCE_EXHAUSTED");
    /** FCM 문서: 한도 초과(429)는 Retry-After가 없으면 최소 1분 뒤에 다시 보낸다. */
    private static final java.util.Set<String> QUOTA_CODES = java.util.Set.of("QUOTA_EXCEEDED", "RESOURCE_EXHAUSTED");
    private static final java.time.Duration QUOTA_MIN_PAUSE = java.time.Duration.ofMinutes(1);
    /** 장애로 되돌리는 것은 생성 후 이 시간까지만. 그 뒤로는 기존처럼 시도 횟수를 센다. */
    private static final java.time.Duration MAX_OUTAGE_HOLD = java.time.Duration.ofHours(24);
    private static final String CHAT_NOTIFICATION_TYPE = "CHAT_MESSAGE_RECEIVED";
    private static final String SYSTEM_ANNOUNCEMENT_TYPE = "SYSTEM_ANNOUNCEMENT";
    private static final String ADMIN_USER_ACTION_KIND = "ADMIN_USER_ACTION";
    private static final String SUSPEND_ACTION = "SUSPEND";
    private static final ObjectMapper PAYLOAD_MAPPER = new ObjectMapper();

    private final NotificationOutboxRepository notificationOutboxRepository;
    private final UserRepository userRepository;
    private final PushDeviceRepository pushDeviceRepository;
    private final PushNotificationSender pushNotificationSender;
    private final ChatRoomRepository chatRoomRepository;
    private final ChatRoomMemberRepository chatRoomMemberRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final PlatformTransactionManager transactionManager;
    /** 한 묶음의 응답을 기다리는 최대 시간. 묶음 안의 발송은 동시에 진행되므로 건별 30초가 아니라 묶음 전체에 30초다. */
    private java.time.Duration waitTimeout = java.time.Duration.ofSeconds(30);

    private TransactionTemplate newTransaction() {
        var template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private record Attempt(Long id, String token, Long userId, Long deviceId, String targetToken,
                           CompletableFuture<PushNotificationSender.PushSendResult> future) {}


    /** 한 묶음을 보낸 결과. 워커는 providerOutage로 발송을 잠시 멈출지 정한다. */
    public record BatchOutcome(int attempted, int succeeded, boolean providerOutage, LocalDateTime retryAt) {
        static final BatchOutcome EMPTY = new BatchOutcome(0, 0, false, null);
    }

    /**
     * PROCESSING outbox 한 건을 잠근 뒤 현재 수신 자격을 검증하고 발송한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void dispatch(Long outboxId) {
        dispatchAll(java.util.List.of(outboxId), null);
    }

    /**
     * PROCESSING outbox 묶음을 한 건씩 잠가 검증하고 발송을 시작한 뒤, 응답은 한꺼번에 기다린다.
     *
     * @param outagePause FCM 장애로 판단했을 때 되돌린 알림을 다시 꺼내기까지 둘 간격(응답을 다 받은 시점부터).
     *                    FCM이 Retry-After를 줬으면 그보다 일찍 꺼내지 않고, 한도 초과(429)면 최소 1분을 둔다.
     *                    null이면 장애 판단을 하지 않는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public BatchOutcome dispatchAll(java.util.List<Long> outboxIds, java.time.Duration outagePause) {
        java.util.List<Attempt> attempts = new java.util.ArrayList<>(outboxIds.size());
        for (Long outboxId : outboxIds) {
            try {
                Attempt attempt = newTransaction().execute(status -> begin(outboxId));
                if (attempt != null) attempts.add(attempt);
            } catch (RuntimeException e) {
                log.error("Notification outbox dispatch escaped item boundary: outboxId={}", outboxId, e);
            }
        }
        if (attempts.isEmpty()) return BatchOutcome.EMPTY;

        // 모든 발송이 이미 동시에 진행 중이므로, 마감 시각 하나를 두고 차례로 받으면 한꺼번에 기다리는 것과 같다.
        long deadline = System.nanoTime() + waitTimeout.toNanos();
        java.util.List<PushNotificationSender.PushSendResult> results = new java.util.ArrayList<>(attempts.size());
        for (Attempt attempt : attempts) {
            results.add(await(attempt, deadline));
        }

        int succeeded = 0;
        int outageFailures = 0;
        for (var result : results) {
            if (result.success()) succeeded++;
            else if (isProviderOutage(result)) outageFailures++;
        }
        boolean providerOutage = outagePause != null && succeeded == 0
                && outageFailures > 0 && outageFailures * 2 >= results.size();
        LocalDateTime outageRetryAt = providerOutage ? LocalDateTime.now().plus(outagePauseFor(outagePause, results)) : null;

        for (int i = 0; i < attempts.size(); i++) {
            Attempt attempt = attempts.get(i);
            var result = results.get(i);
            try {
                newTransaction().executeWithoutResult(status -> complete(attempt, result, providerOutage, outageRetryAt));
            } catch (RuntimeException e) {
                log.error("Notification outbox completion failed: outboxId={}", attempt.id(), e);
            }
        }
        if (providerOutage) {
            log.warn("FCM outage suspected; deferred without consuming attempts: count={}, firstError={}",
                    outageFailures, results.get(0).errorCode());
        }
        return new BatchOutcome(attempts.size(), succeeded, providerOutage, outageRetryAt);
    }

    private PushNotificationSender.PushSendResult await(Attempt attempt, long deadlineNanos) {
        try {
            // No application transaction/row lock is held while waiting for FCM.
            long remaining = Math.max(0, deadlineNanos - System.nanoTime());
            return attempt.future().get(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            attempt.future().cancel(true);
            return PushNotificationSender.PushSendResult.retryableFailure("INTERRUPTED", "Push wait interrupted");
        } catch (TimeoutException timeout) {
            // 응답을 더 기다리지 않는다. SDK 요청도 함께 취소해 나중에 늦게 재시도되지 않게 한다.
            attempt.future().cancel(true);
            return PushNotificationSender.PushSendResult.retryableFailure("PROVIDER_FAILURE", timeout.toString());
        } catch (Exception failure) {
            return PushNotificationSender.PushSendResult.retryableFailure("PROVIDER_FAILURE", failure.toString());
        }
    }

    private java.time.Duration outagePauseFor(java.time.Duration pause, java.util.List<PushNotificationSender.PushSendResult> results) {
        java.time.Duration effective = pause;
        for (var result : results) {
            if (!isProviderOutage(result)) continue;
            if (QUOTA_CODES.contains(result.errorCode()) && effective.compareTo(QUOTA_MIN_PAUSE) < 0) {
                effective = QUOTA_MIN_PAUSE;
            }
            if (result.retryAfter() != null && effective.compareTo(result.retryAfter()) < 0) {
                effective = result.retryAfter();
            }
        }
        return effective;
    }

    private boolean isProviderOutage(PushNotificationSender.PushSendResult result) {
        return result.retryable() && result.errorCode() != null && PROVIDER_OUTAGE_CODES.contains(result.errorCode());
    }

    private Attempt begin(Long outboxId) {
        NotificationOutbox outbox = notificationOutboxRepository.findByIdForUpdate(outboxId).orElse(null);
        if (outbox == null) {
            log.debug("Ignoring deleted notification outbox: outboxId={}", outboxId);
            return null;
        }

        if (outbox.getStatus() != NotificationDeliveryStatus.PROCESSING) {
            log.debug("Ignoring outbox outside PROCESSING state: outboxId={}, status={}",
                    outboxId, outbox.getStatus());
            return null;
        }

        User recipient = userRepository.findByIdForUpdate(outbox.getUserId()).orElse(null);
        if (!isRecipientEligible(recipient, outbox)) {
            skip(outbox, RECIPIENT_NOT_ACTIVE, "수신 사용자가 없거나 활성 상태가 아닙니다.");
            return null;
        }

        String chatInvalidReason = validateCurrentChatDelivery(outbox);
        if (chatInvalidReason != null) {
            skip(outbox, chatInvalidReason, "현재 채팅방 또는 메시지 상태가 발송 조건을 만족하지 않습니다.");
            return null;
        }

        PushDevice device = pushDeviceRepository.findByIdForUpdate(outbox.getPushDeviceId()).orElse(null);
        String invalidReason = validateCurrentDevice(outbox, device);
        if (invalidReason != null) {
            skip(outbox, invalidReason, "현재 푸시 디바이스 상태가 outbox 생성 시점과 다릅니다.");
            return null;
        }

        String token = outbox.beginDispatch();
        if (token == null) return null;
        CompletableFuture<PushNotificationSender.PushSendResult> future;
        try {
            future = pushNotificationSender.sendAsync(outbox, device.getPlatform());
        } catch (RuntimeException failure) {
            future = CompletableFuture.failedFuture(failure);
        }
        return new Attempt(outbox.getId(), token, outbox.getUserId(), device.getId(), outbox.getTargetToken(), future);
    }

    /**
     * 일반 Push는 현재 ACTIVE 사용자에게만 발송한다. 다만 계정 정지 안내는 조치와 같은
     * 트랜잭션에서 생성되고 워커가 커밋 이후 처리하므로, 그 시점에는 수신자가 이미
     * SUSPENDED 상태다. 해당 관리자 조치 payload만 제한적으로 허용한다.
     */
    private boolean isRecipientEligible(User recipient, NotificationOutbox outbox) {
        if (recipient == null) {
            return false;
        }
        if (recipient.getStatus() == UserStatus.ACTIVE) {
            return true;
        }
        return recipient.getStatus() == UserStatus.SUSPENDED && isAccountSuspensionAnnouncement(outbox);
    }

    private boolean isAccountSuspensionAnnouncement(NotificationOutbox outbox) {
        try {
            JsonNode payload = parsePayload(outbox.getDataJson());
            return payload != null
                    && SYSTEM_ANNOUNCEMENT_TYPE.equals(payload.path("notificationType").asText())
                    && ADMIN_USER_ACTION_KIND.equals(payload.path("kind").asText())
                    && SUSPEND_ACTION.equals(payload.path("action").asText());
        } catch (Exception exception) {
            log.warn("Unable to validate suspended-recipient outbox payload: outboxId={}", outbox.getId());
            return false;
        }
    }

    private String validateCurrentChatDelivery(NotificationOutbox outbox) {
        JsonNode payload;
        try {
            payload = parsePayload(outbox.getDataJson());
        } catch (Exception exception) {
            log.warn("Unable to parse outbox payload before dispatch: outboxId={}", outbox.getId());
            return null;
        }

        if (payload == null || !CHAT_NOTIFICATION_TYPE.equals(payload.path("notificationType").asText())) {
            return null;
        }

        Long roomId = positiveLong(payload.get("chatRoomId"));
        Long messageId = positiveLong(payload.get("messageId"));
        if (roomId == null || messageId == null) {
            return CHAT_PUSH_PAYLOAD_INVALID;
        }

        if (chatRoomRepository.findByIdForUpdate(roomId).isEmpty()) {
            return CHAT_ROOM_ACCESS_REVOKED;
        }

        ChatRoomMember membership = chatRoomMemberRepository
                .findVisibleByChatRoomIdAndUserIdForUpdate(roomId, outbox.getUserId())
                .orElse(null);
        if (membership == null) {
            return CHAT_ROOM_ACCESS_REVOKED;
        }

        ChatMessage message = chatMessageRepository.findByIdForUpdate(messageId).orElse(null);
        if (message == null || message.isDeleted() || !roomId.equals(message.getRoomId())) {
            return CHAT_MESSAGE_NOT_AVAILABLE;
        }
        if (membership.getJoinedAt() != null
                && message.getCreatedAt() != null
                && message.getCreatedAt().isBefore(membership.getJoinedAt())) {
            return CHAT_ROOM_ACCESS_REVOKED;
        }
        return null;
    }

    /**
     * MySQL의 JSON 컬럼과 테스트용 H2가 String 값을 반환하는 형태가 다를 수 있어,
     * JSON 문자열로 한두 번 감싸진 payload도 실제 객체까지 제한적으로 해제한다.
     */
    private JsonNode parsePayload(String dataJson) throws Exception {
        JsonNode payload = PAYLOAD_MAPPER.readTree(dataJson);
        for (int depth = 0; depth < 3 && payload != null && payload.isTextual(); depth++) {
            String nestedJson = payload.asText();
            if (nestedJson == null || nestedJson.isBlank()) {
                break;
            }
            payload = PAYLOAD_MAPPER.readTree(nestedJson);
        }
        return payload;
    }

    private Long positiveLong(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        try {
            long value = Long.parseLong(node.asText());
            return value > 0 ? value : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private String validateCurrentDevice(NotificationOutbox outbox, PushDevice device) {
        if (device == null) {
            return PUSH_DEVICE_NOT_FOUND;
        }
        if (!Boolean.TRUE.equals(device.getActive())) {
            return PUSH_DEVICE_INACTIVE;
        }
        if (!Boolean.TRUE.equals(device.getNotificationPermissionGranted())) {
            return PUSH_PERMISSION_REVOKED;
        }
        if (!outbox.getUserId().equals(device.getUserId())) {
            return PUSH_DEVICE_OWNER_CHANGED;
        }
        if (outbox.getProvider() != device.getProvider()) {
            return PUSH_PROVIDER_CHANGED;
        }
        if (!outbox.getTargetToken().equals(device.getPushToken())) {
            return PUSH_TOKEN_CHANGED;
        }
        return null;
    }

    private void complete(Attempt attempt, PushNotificationSender.PushSendResult result,
                          boolean providerOutage, LocalDateTime outageRetryAt) {
        var outbox = notificationOutboxRepository.findByIdForUpdate(attempt.id()).orElse(null);
        if (outbox == null || outbox.getStatus() != NotificationDeliveryStatus.PROCESSING
                || !attempt.token().equals(outbox.getDispatchToken())) return;
        if (providerOutage && isProviderOutage(result) && outbox.getCreatedAt() != null
                && outbox.getCreatedAt().isAfter(LocalDateTime.now().minus(MAX_OUTAGE_HOLD))) {
            outbox.deferForProviderOutage(result.errorCode(), result.errorMessage(), outageRetryAt);
            return;
        }
        if (result.success()) {
            outbox.markSent(result.providerMessageId());
        } else if (result.invalidToken()) {
            // A late invalid-token response must not invalidate a refreshed/reassigned device.
            pushDeviceRepository.findByIdForUpdate(attempt.deviceId()).ifPresent(device -> {
                if (attempt.userId().equals(device.getUserId())
                        && attempt.targetToken().equals(device.getPushToken())) device.releaseTokenOwnership();
            });
            outbox.markSkipped(result.errorCode(), result.errorMessage());
        } else if (result.retryable() && canRetry(outbox)) {
            outbox.markRetry(result.errorCode(), result.errorMessage(), nextAttemptAt(outbox));
        } else {
            outbox.markFailed(result.errorCode(), result.errorMessage());
        }
    }

    private void skip(NotificationOutbox outbox, String errorCode, String errorMessage) {
        outbox.markSkipped(errorCode, errorMessage);
        log.info("Notification outbox skipped after recipient revalidation: outboxId={}, reason={}",
                outbox.getId(), errorCode);
    }

    private boolean canRetry(NotificationOutbox outbox) {
        return outbox.getAttemptCount() + 1 < MAX_ATTEMPTS;
    }

    private LocalDateTime nextAttemptAt(NotificationOutbox outbox) {
        int nextAttemptNumber = outbox.getAttemptCount() + 1;
        return switch (nextAttemptNumber) {
            case 1 -> LocalDateTime.now().plusMinutes(1);
            case 2 -> LocalDateTime.now().plusMinutes(5);
            default -> LocalDateTime.now().plusMinutes(30);
        };
    }
}
