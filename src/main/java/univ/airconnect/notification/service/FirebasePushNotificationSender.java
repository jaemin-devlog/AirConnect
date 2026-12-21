package univ.airconnect.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.firebase.FirebaseException;
import com.google.firebase.messaging.AndroidConfig;
import com.google.firebase.messaging.AndroidNotification;
import com.google.firebase.messaging.ApnsConfig;
import com.google.firebase.messaging.Aps;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import univ.airconnect.notification.domain.PushPlatform;
import univ.airconnect.notification.domain.PushProvider;
import univ.airconnect.notification.domain.entity.NotificationOutbox;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Firebase Admin SDK를 사용해 실제 푸시를 발송하는 구현체이다.
 *
 * <p>Android 기기는 FCM으로 직접 전달받고,
 * iOS 기기는 FCM 토큰으로 등록한 뒤 Firebase가 APNs로 중계한다.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "notification.push.fcm", name = "enabled", havingValue = "true")
public class FirebasePushNotificationSender implements PushNotificationSender {

    private static final String NOTIFICATION_TYPE_KEY = "notificationType";
    /** Retry-After가 이보다 길면 이 값까지만 기다린다. */
    private static final java.time.Duration MAX_RETRY_AFTER = java.time.Duration.ofHours(1);
    private static final String CHAT_MESSAGE_RECEIVED_TYPE = "CHAT_MESSAGE_RECEIVED";
    private static final String TEAM_MEMBER_JOINED_TYPE = "TEAM_MEMBER_JOINED";
    private static final String TEAM_MEMBER_LEFT_TYPE = "TEAM_MEMBER_LEFT";
    private static final String TEAM_MEMBER_READY_CHANGED_TYPE = "TEAM_MEMBER_READY_CHANGED";
    private static final String TEAM_ROOM_ID_KEY = "teamRoomId";
    private static final String TEAM_ACTIVITY_COLLAPSE_KEY_PREFIX = "team-activity-";

    private static final Set<String> INVALID_TOKEN_ERROR_CODES = Set.of(
            "UNREGISTERED",
            "SENDER_ID_MISMATCH"
    );

    private static final Set<String> RETRYABLE_PLATFORM_ERROR_CODES = Set.of(
            "INTERNAL",
            "UNAVAILABLE",
            "DEADLINE_EXCEEDED",
            "RESOURCE_EXHAUSTED"
    );

    private static final Set<String> RETRYABLE_MESSAGING_ERROR_CODES = Set.of(
            "INTERNAL",
            "UNAVAILABLE",
            "QUOTA_EXCEEDED",
            "THIRD_PARTY_AUTH_ERROR"
    );

    private final FirebaseMessaging firebaseMessaging;
    private final ObjectMapper objectMapper;

    /**
     * outbox 한 건을 Firebase Cloud Messaging으로 발송한다.
     */
    @Override
    public java.util.concurrent.CompletableFuture<PushSendResult> sendAsync(NotificationOutbox outbox, PushPlatform platform) {
        if (outbox.getProvider() != PushProvider.FCM) {
            return java.util.concurrent.CompletableFuture.completedFuture(PushSendResult.failed(
                    "UNSUPPORTED_PROVIDER",
                    "현재는 FCM 전송만 구현되어 있습니다. iOS 기기도 FCM 토큰으로 등록해 주세요."
            ));
        }

        var result = new java.util.concurrent.CompletableFuture<PushSendResult>();
        try {
            var providerCall = firebaseMessaging.sendAsync(buildMessage(outbox, platform));
            // 워커가 기다리기를 포기하면(cancel) SDK 쪽 요청도 멈춘다. 그대로 두면 SDK가 뒤늦게 재시도해
            // 워커의 재발송과 겹쳐 같은 알림이 두 번 갈 수 있다.
            result.whenComplete((ignored, failure) -> {
                if (result.isCancelled()) providerCall.cancel(true);
            });
            com.google.api.core.ApiFutures.addCallback(providerCall,
                    new com.google.api.core.ApiFutureCallback<String>() {
                        public void onSuccess(String id) { result.complete(PushSendResult.success(id)); }
                        public void onFailure(Throwable failure) {
                            if (failure instanceof FirebaseMessagingException fcm) result.complete(mapFailure(outbox, fcm));
                            else result.completeExceptionally(failure);
                        }
                    }, Runnable::run);
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
        return result;
    }

    /**
     * 플랫폼별 표시 방식과 공통 data를 포함한 FCM 메시지를 구성한다.
     * Android 채팅은 앱이 직접 알림을 게시할 수 있도록 data-only로 보낸다.
     */
    private Message buildMessage(NotificationOutbox outbox, PushPlatform platform) {
        Map<String, String> data = buildDataMap(outbox.getDataJson());
        boolean androidChat = platform == PushPlatform.ANDROID && isChatMessageReceived(data);
        String displayKey = displayKey(outbox);

        ApnsConfig.Builder apns = ApnsConfig.builder().putHeader("apns-priority", "10");
        if (displayKey != null) {
            apns.putHeader("apns-collapse-id", displayKey);
        }
        Message.Builder builder = Message.builder()
                .setToken(outbox.getTargetToken())
                .setAndroidConfig(buildAndroidConfig(data, displayKey))
                .setApnsConfig(apns
                        .setAps(Aps.builder()
                                .setSound("default")
                                .build())
                        .build());

        if (!androidChat) {
            builder.setNotification(com.google.firebase.messaging.Notification.builder()
                    .setTitle(outbox.getTitle())
                    .setBody(outbox.getBody())
                    .build());
        }

        if (!data.isEmpty()) {
            builder.putAllData(data);
        }
        return builder.build();
    }

    /**
     * 같은 알림이 두 번 전달돼도 기기에는 한 번만 보이게 하는 표시 키다(Android 알림 tag, APNs collapse-id).
     * 발송은 최소 한 번(at-least-once)이라, FCM이 받았지만 응답이 끊겨 다시 보내는 경우가 남기 때문이다.
     * 알림마다 다른 값이라 서로 다른 알림이 합쳐지지는 않는다.
     */
    private static String displayKey(NotificationOutbox outbox) {
        return outbox.getNotificationId() == null ? null : "notification-" + outbox.getNotificationId();
    }

    private AndroidConfig buildAndroidConfig(Map<String, String> data, String displayKey) {
        String notificationType = data.get(NOTIFICATION_TYPE_KEY);

        if (isChatMessageReceived(data)) {
            return AndroidConfig.builder()
                    .setPriority(AndroidConfig.Priority.HIGH)
                    .build();
        }

        AndroidNotification.Builder notificationBuilder = AndroidNotification.builder();
        if (displayKey != null) {
            notificationBuilder.setTag(displayKey);
        }
        AndroidConfig.Builder androidConfigBuilder = AndroidConfig.builder();
        if (isLowValueTeamActivity(notificationType)) {
            notificationBuilder.setPriority(AndroidNotification.Priority.LOW);

            String teamRoomId = data.get(TEAM_ROOM_ID_KEY);
            if (teamRoomId != null && !teamRoomId.isBlank()) {
                androidConfigBuilder.setCollapseKey(TEAM_ACTIVITY_COLLAPSE_KEY_PREFIX + teamRoomId.trim());
            }

            androidConfigBuilder.setPriority(AndroidConfig.Priority.NORMAL);
        } else {
            notificationBuilder.setSound("default");
            androidConfigBuilder.setPriority(AndroidConfig.Priority.HIGH);
        }

        return androidConfigBuilder
                .setNotification(notificationBuilder.build())
                .build();
    }

    private boolean isChatMessageReceived(Map<String, String> data) {
        return CHAT_MESSAGE_RECEIVED_TYPE.equals(data.get(NOTIFICATION_TYPE_KEY));
    }

    private boolean isLowValueTeamActivity(String notificationType) {
        return TEAM_MEMBER_JOINED_TYPE.equals(notificationType)
                || TEAM_MEMBER_LEFT_TYPE.equals(notificationType)
                || TEAM_MEMBER_READY_CHANGED_TYPE.equals(notificationType);
    }

    /**
     * 저장된 JSON payload를 FCM data 메시지 형식의 평탄한 문자열 맵으로 변환한다.
     */
    private Map<String, String> buildDataMap(String dataJson) {
        Map<String, String> data = new LinkedHashMap<>();
        if (dataJson == null || dataJson.isBlank()) {
            return data;
        }

        try {
            JsonNode root = objectMapper.readTree(dataJson);
            if (!root.isObject()) {
                data.put("payload", dataJson);
                return data;
            }

            Iterator<Map.Entry<String, JsonNode>> fields = root.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String value = stringify(field.getValue());
                if (value != null) {
                    data.put(field.getKey(), value);
                }
            }
            return data;
        } catch (Exception e) {
            log.warn("Failed to parse notification payload JSON. errorType={}", e.getClass().getSimpleName());
            data.put("payload", dataJson);
            return data;
        }
    }

    /**
     * JSON 노드 하나를 FCM data payload에서 허용하는 문자열 형태로 변환한다.
     */
    private String stringify(JsonNode value) throws Exception {
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isTextual() || value.isNumber() || value.isBoolean()) {
            return value.asText();
        }
        return objectMapper.writeValueAsString(value);
    }

    /**
     * Firebase 예외를 워커가 처리할 재시도/무효 토큰/최종 실패 결과로 변환한다.
     */
    private PushSendResult mapFailure(NotificationOutbox outbox, FirebaseMessagingException e) {
        String platformErrorCode = enumName(e);
        String messagingErrorCode = e.getMessagingErrorCode() != null ? e.getMessagingErrorCode().name() : null;
        String errorCode = messagingErrorCode != null ? messagingErrorCode : platformErrorCode;
        // Provider messages may contain registration tokens or notification contents.
        String errorMessage = "Firebase messaging request failed (" + errorCode + ")";

        log.warn("FCM push failed: outboxId={}, errorCode={}, messagingErrorCode={}, message={}",
                outbox.getId(), platformErrorCode, messagingErrorCode, errorMessage);

        if (isInvalidTokenFailure(messagingErrorCode)) {
            return PushSendResult.invalidToken(errorCode, errorMessage);
        }
        if (isRetryableFailure(platformErrorCode, messagingErrorCode)) {
            return PushSendResult.retryableFailure(errorCode, errorMessage).withRetryAfter(retryAfter(e));
        }
        return PushSendResult.failed(errorCode, errorMessage);
    }

    /** FCM 응답의 Retry-After(초 단위)를 읽는다. 없거나 읽을 수 없으면 null. */
    static java.time.Duration retryAfter(FirebaseMessagingException e) {
        com.google.firebase.IncomingHttpResponse response = e.getHttpResponse();
        return response == null ? null : retryAfter(response.getHeaders());
    }

    static java.time.Duration retryAfter(Map<String, Object> headers) {
        if (headers == null) return null;
        Object value = null;
        for (Map.Entry<String, Object> header : headers.entrySet()) {
            if ("retry-after".equalsIgnoreCase(header.getKey())) {
                value = header.getValue();
                break;
            }
        }
        if (value instanceof java.util.List<?> values) value = values.isEmpty() ? null : values.get(0);
        if (value == null) return null;
        try {
            long seconds = Long.parseLong(value.toString().trim());
            if (seconds <= 0) return null;
            return java.time.Duration.ofSeconds(Math.min(seconds, MAX_RETRY_AFTER.toSeconds()));
        } catch (NumberFormatException httpDate) {
            return null; // FCM은 초 단위로 준다. 날짜 형식은 무시하고 기본 간격을 쓴다.
        }
    }

    static boolean isInvalidTokenFailure(String messagingErrorCode) {
        return messagingErrorCode != null && INVALID_TOKEN_ERROR_CODES.contains(messagingErrorCode);
    }

    private boolean isRetryableFailure(String platformErrorCode, String messagingErrorCode) {
        return RETRYABLE_PLATFORM_ERROR_CODES.contains(platformErrorCode)
                || (messagingErrorCode != null && RETRYABLE_MESSAGING_ERROR_CODES.contains(messagingErrorCode));
    }

    private String enumName(FirebaseException exception) {
        return exception.getErrorCode() != null ? exception.getErrorCode().name() : "FCM_ERROR";
    }
}
