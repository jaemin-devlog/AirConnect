package univ.airconnect.chat.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import univ.airconnect.chat.domain.entity.ChatDeliveryEvent;
import univ.airconnect.chat.dto.response.ChatRoomListUpdateResponse;
import univ.airconnect.chat.repository.ChatMessageRepository;
import univ.airconnect.notification.service.NotificationService;

/** Immediate delivery fake for ChatService unit tests; durable delivery is tested with real JPA separately. */
final class ChatDeliveryTestSupport {
    /**
     * Like ChatDeliveryDispatcher, a room list update recounts unread messages at delivery time
     * instead of trusting the count stored in the event payload.
     */
    static ChatDeliveryService immediate(NotificationService notifications, RedisTemplate<String, Object> redis,
                                         SimpMessageSendingOperations broker, ObjectMapper mapper,
                                         ChatMessageRepository messages) {
        return new ChatDeliveryService(null, null, mapper, ChatDeliveryExecutor.inline()) {
            @Override public void enqueueReadReceipts(Long room, java.util.List<univ.airconnect.chat.dto.response.ChatMessageResponse> receipts) {
                for (var receipt : receipts) enqueue(ChatDeliveryEvent.Kind.MESSAGE, room, receipt.getId(), null, receipt);
            }
            @Override public void enqueue(ChatDeliveryEvent.Kind kind, Long room, Long message, Long user, Object payload) {
                try {
                    switch (kind) {
                        case MESSAGE -> redis.convertAndSend(room.toString(), mapper.writeValueAsString(payload));
                        case ROOM_LIST -> broker.convertAndSend("/sub/chat/list/" + user, recount((ChatRoomListUpdateResponse) payload, messages));
                        case NOTIFICATION -> notifications.createAndEnqueue((NotificationService.CreateCommand) payload);
                    }
                } catch (Exception failure) { throw new IllegalStateException(failure); }
            }
        };
    }

    private static ChatRoomListUpdateResponse recount(ChatRoomListUpdateResponse payload, ChatMessageRepository messages) {
        var rows = messages.countUnreadByUserId(payload.getUserId());
        int unread = rows == null ? 0 : rows.stream()
                .filter(row -> row != null && row.length >= 2 && payload.getRoomId().equals(row[0]))
                .mapToInt(row -> ((Number) row[1]).intValue()).findFirst().orElse(0);
        return ChatRoomListUpdateResponse.builder()
                .eventType(payload.getEventType())
                .userId(payload.getUserId())
                .roomId(payload.getRoomId())
                .latestMessage(payload.getLatestMessage())
                .latestMessageTime(payload.getLatestMessageTime())
                .unreadCount(unread)
                .build();
    }
}
