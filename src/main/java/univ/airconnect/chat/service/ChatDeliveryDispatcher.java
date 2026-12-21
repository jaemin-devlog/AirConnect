package univ.airconnect.chat.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.messaging.simp.SimpMessageSendingOperations;
import univ.airconnect.chat.domain.entity.ChatDeliveryEvent;
import univ.airconnect.chat.dto.response.ChatMessageResponse;
import univ.airconnect.chat.dto.response.ChatRoomListUpdateResponse;
import univ.airconnect.chat.repository.*;
import univ.airconnect.notification.service.NotificationService;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ChatDeliveryDispatcher {
    private final ChatDeliveryEventRepository events;
    private final ChatMessageRepository messages;
    private final ChatRoomMemberRepository members;
    private final ChatRoomRepository rooms;
    private final NotificationService notifications;
    private final ObjectMapper mapper;
    private final RedisTemplate<String, Object> redis;
    private final SimpMessageSendingOperations broker;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deliverReadReceipts(List<Long> ids) {
        if (ids.isEmpty()) return;
        if (ids.size() > 100) throw new IllegalArgumentException("Read receipt batch exceeds 100");
        var batch = events.findBatchForUpdate(ids);
        if (batch.isEmpty()) return;
        var first = batch.get(0);
        // Never overtake a chat message or an earlier reader's receipt in this lane.
        if (events.existsByLaneAndIdLessThan(first.getLane(), first.getId())) return;
        var now = LocalDateTime.now(Clock.systemUTC());
        boolean contiguous = batch.stream().allMatch(e -> e.getKind() == ChatDeliveryEvent.Kind.MESSAGE
                && first.getLane().equals(e.getLane()) && !e.getNextAttemptAt().isAfter(now))
                && events.countByLaneAndIdBetween(first.getLane(), first.getId(), batch.get(batch.size() - 1).getId()) == batch.size();
        if (!contiguous) {
            // Conservative path if a caller supplied a non-contiguous set or a deferred event.
            for (var event : batch) deliver(event.getId());
            return;
        }
        try {
            var payloads = new java.util.ArrayList<ChatMessageResponse>();
            for (var event : batch) {
                var payload = mapper.readValue(event.getPayloadJson(), ChatMessageResponse.class);
                if (!"READ_RECEIPT".equals(payload.getEventType())) {
                    for (var item : batch) deliver(item.getId());
                    return;
                }
                payloads.add(payload);
            }
            if (rooms.existsById(first.getRoomId())) {
                var existing = messages.findAllById(batch.stream().map(ChatDeliveryEvent::getMessageId).toList())
                        .stream().map(m -> m.getId()).collect(Collectors.toSet());
                for (int i = 0; i < batch.size(); i++) {
                    if (existing.contains(batch.get(i).getMessageId())) {
                        redis.convertAndSend(first.getRoomId().toString(), mapper.writeValueAsString(payloads.get(i)));
                    }
                }
            }
            // On failure the entire batch stays durable. Retries may repeat receipts, as before.
            events.deleteAllInBatch(batch);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored chat read receipt", failure);
        }
    }

    /**
     * 한 트랜잭션이 남긴 본문(MESSAGE)과 방 목록(ROOM_LIST) 이벤트를 트랜잭션 하나로 보낸다.
     * 6인 방 메시지 1건이면 예전에는 이벤트 7개가 각자 트랜잭션을 열고 앞선 이벤트 확인, 방 조회, 멤버 확인,
     * 안 읽은 수 집계, 커밋을 따로 했는데, 여기서는 트랜잭션 1개 안에서 앞선 이벤트 확인, 방 조회, 멤버 목록,
     * 방 전체 안 읽은 수 집계를 한 번씩만 한다.
     * 같은 레인에 이 묶음 밖의 앞선 이벤트가 있거나, 이미 다른 스레드가 처리했거나, 재시도 대기 중인 이벤트가 섞여 있으면
     * 아무것도 하지 않고 false를 돌려준다. 호출한 쪽은 그때 이벤트별 {@link #deliver(Long)}로 보낸다.
     * 보내는 중 실패하면 묶음 전체가 롤백돼 남고 재시도 워커가 다시 보낸다(이미 나간 일부는 다시 나갈 수 있다. 기존과 같다).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean deliverBatch(List<Long> ids) {
        if (ids.isEmpty()) return true;
        // 행마다 PK로 잠그고 지운다. IN 목록으로 한 번에 잠그거나 지우면 표가 작을 때 MySQL이 전체를 훑으며
        // 다른 방 묶음의 행까지 잠가 묶음끼리 교착했다(초당 30건 측정에서 8건).
        var batch = new ArrayList<ChatDeliveryEvent>(ids.size());
        for (Long id : ids.stream().sorted().toList()) {
            var event = events.findByIdForUpdate(id).orElse(null);
            if (event == null) return false;
            batch.add(event);
        }
        var first = batch.get(0);
        var now = LocalDateTime.now(Clock.systemUTC());
        for (var event : batch) {
            if (event.getKind() == ChatDeliveryEvent.Kind.NOTIFICATION || !first.getRoomId().equals(event.getRoomId())
                    || event.getNextAttemptAt().isAfter(now)) {
                return false;
            }
        }
        var batchIds = batch.stream().map(ChatDeliveryEvent::getId).collect(Collectors.toSet());
        var lanes = batch.stream().map(ChatDeliveryEvent::getLane).distinct().toList();
        // Never overtake an older event of the same lane that is not part of this batch.
        if (events.findIdsInLanesBelow(lanes, batch.get(batch.size() - 1).getId()).stream()
                .anyMatch(id -> !batchIds.contains(id))) {
            return false;
        }
        try {
            var room = rooms.findById(first.getRoomId()).orElse(null);
            java.util.Set<Long> visibleMembers = null;
            java.util.Map<Long, Integer> unreadByUser = null;
            for (var event : batch) {
                if (event.getKind() == ChatDeliveryEvent.Kind.MESSAGE) {
                    if (room != null) publishMessageInExistingRoom(event);
                    continue;
                }
                if (room == null) continue;
                if (visibleMembers == null) {
                    visibleMembers = new java.util.HashSet<>(members.findVisibleUserIdsByChatRoomId(room.getId()));
                    unreadByUser = messages.countUnreadByRoomIdGroupByUser(room.getId()).stream()
                            .collect(Collectors.toMap(row -> ((Number) row[0]).longValue(),
                                    row -> ((Number) row[1]).intValue()));
                }
                if (visibleMembers.contains(event.getUserId())) {
                    broker.convertAndSend("/sub/chat/list/" + event.getUserId(), ChatRoomListUpdateResponse.of(
                            event.getUserId(), room.getId(), room.getLastMessage(), room.getLastMessageAt(),
                            unreadByUser.getOrDefault(event.getUserId(), 0)));
                }
            }
            events.deleteAll(batch);
            return true;
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored chat delivery event", failure);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void deliver(Long id) {
        var event = events.findByIdForUpdate(id).orElse(null);
        if (event == null || event.getNextAttemptAt().isAfter(LocalDateTime.now(Clock.systemUTC()))
                || events.existsByLaneAndIdLessThan(event.getLane(), id)) return;
        try {
            switch (event.getKind()) {
                case MESSAGE -> publishMessage(event);
                case ROOM_LIST -> {
                    if (members.existsByChatRoomIdAndUserIdAndHiddenAtIsNull(event.getRoomId(), event.getUserId())) {
                        var room = rooms.findById(event.getRoomId()).orElse(null);
                        if (room != null) {
                            int unread = messages.countUnreadByUserId(event.getUserId()).stream()
                                    .filter(row -> event.getRoomId().equals(row[0]))
                                    .mapToInt(row -> ((Number) row[1]).intValue()).findFirst().orElse(0);
                            broker.convertAndSend("/sub/chat/list/" + event.getUserId(), ChatRoomListUpdateResponse.of(
                                    event.getUserId(), room.getId(), room.getLastMessage(), room.getLastMessageAt(), unread));
                        }
                    }
                }
                case NOTIFICATION -> {
                    var message = messages.findById(event.getMessageId()).orElse(null);
                    var member = members.findByChatRoomIdAndUserIdAndHiddenAtIsNull(event.getRoomId(), event.getUserId()).orElse(null);
                    if (message != null && !message.isDeleted() && member != null
                            && member.getUser().getStatus() == univ.airconnect.user.domain.UserStatus.ACTIVE
                            && !message.getCreatedAt().isBefore(member.getJoinedAt())) {
                        notifications.createAndEnqueue(mapper.readValue(event.getPayloadJson(), NotificationService.CreateCommand.class));
                    }
                }
            }
            events.delete(event);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Invalid stored chat delivery event", failure);
        }
    }

    private void publishMessage(ChatDeliveryEvent event) throws JsonProcessingException {
        if (!rooms.existsById(event.getRoomId())) return;
        publishMessageInExistingRoom(event);
    }

    private void publishMessageInExistingRoom(ChatDeliveryEvent event) throws JsonProcessingException {
        var current = messages.findById(event.getMessageId()).orElse(null);
        if (current == null) return;
        var response = mapper.readValue(event.getPayloadJson(), ChatMessageResponse.class);
        // A delayed original MESSAGE must never reveal content deleted while Redis was down.
        if ("MESSAGE".equals(response.getEventType()) && current.isDeleted()) {
            response = ChatMessageResponse.from(
                    current,
                    response.getSenderProfileImage(),
                    response.isSenderEmailVerified(),
                    response.getUnreadCount()
            );
        }
        redis.convertAndSend(event.getRoomId().toString(), mapper.writeValueAsString(response));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void defer(Long id) {
        events.findByIdForUpdate(id).ifPresent(ChatDeliveryEvent::defer);
    }
}
