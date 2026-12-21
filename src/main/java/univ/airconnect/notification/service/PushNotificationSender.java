package univ.airconnect.notification.service;

import univ.airconnect.notification.domain.PushPlatform;
import univ.airconnect.notification.domain.entity.NotificationOutbox;

/**
 * 외부 푸시 프로바이더 발송을 추상화한 인터페이스다.
 *
 * <p>현재는 로깅 기반 기본 구현을 사용하고, 이후 Firebase Admin SDK 기반 구현으로 교체한다.</p>
 */
public interface PushNotificationSender {

    /**
     * 단건 outbox를 외부 프로바이더로 발송한다.
     */
    java.util.concurrent.CompletableFuture<PushSendResult> sendAsync(NotificationOutbox outbox, PushPlatform platform);

    default PushSendResult send(NotificationOutbox outbox, PushPlatform platform) {
        return sendAsync(outbox, platform).join();
    }

    /**
     * 발송 결과를 워커가 공통 처리할 수 있도록 정규화한 결과 모델이다.
     */
    record PushSendResult(
            boolean success,
            boolean retryable,
            boolean invalidToken,
            String providerMessageId,
            String errorCode,
            String errorMessage,
            java.time.Duration retryAfter
    ) {
        public static PushSendResult success(String providerMessageId) {
            return new PushSendResult(true, false, false, providerMessageId, null, null, null);
        }

        public static PushSendResult retryableFailure(String errorCode, String errorMessage) {
            return new PushSendResult(false, true, false, null, errorCode, errorMessage, null);
        }

        public static PushSendResult invalidToken(String errorCode, String errorMessage) {
            return new PushSendResult(false, false, true, null, errorCode, errorMessage, null);
        }

        public static PushSendResult failed(String errorCode, String errorMessage) {
            return new PushSendResult(false, false, false, null, errorCode, errorMessage, null);
        }

        /** FCM이 응답 헤더 Retry-After로 알려 준 대기 시간을 붙인다. null이면 없음. */
        public PushSendResult withRetryAfter(java.time.Duration retryAfter) {
            return new PushSendResult(success, retryable, invalidToken, providerMessageId, errorCode, errorMessage, retryAfter);
        }
    }
}
