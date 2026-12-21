package univ.airconnect.chat.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import univ.airconnect.chat.domain.entity.ChatDeliveryEvent;
import univ.airconnect.chat.repository.ChatDeliveryEventRepository;
import univ.airconnect.global.transaction.AfterCommitExecutor;
import univ.airconnect.chat.dto.response.ChatMessageResponse;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ChatDeliveryService {
    private final ChatDeliveryEventRepository events;
    private final ChatDeliveryDispatcher dispatcher;
    private final ObjectMapper mapper;
    private final ChatDeliveryExecutor executor;

    /** Keep the wire format per message, but amortize DB work in bounded transactions. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueueReadReceipts(Long roomId, List<ChatMessageResponse> receipts) {
        List<Long> ids = new ArrayList<>();
        try {
            for (var receipt : receipts) {
                if (!"READ_RECEIPT".equals(receipt.getEventType()) || !roomId.equals(receipt.getRoomId())) {
                    throw new IllegalArgumentException("Expected read receipts for one room");
                }
                ids.add(events.save(ChatDeliveryEvent.create(ChatDeliveryEvent.Kind.MESSAGE,
                        roomId, receipt.getId(), null, mapper.writeValueAsString(receipt))).getId());
            }
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize chat read receipts", failure);
        }
        for (int from = 0; from < ids.size(); from += 100) {
            List<Long> batch = List.copyOf(ids.subList(from, Math.min(from + 100, ids.size())));
            AfterCommitExecutor.execute("chat-delivery:READ_RECEIPT", () -> executor.execute(roomId,
                    "chat-delivery:READ_RECEIPT", () -> dispatcher.deliverReadReceipts(batch)));
        }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(ChatDeliveryEvent.Kind kind, Long roomId, Long messageId, Long userId, Object payload) {
        try {
            var event = events.save(ChatDeliveryEvent.create(kind, roomId, messageId, userId,
                    mapper.writeValueAsString(payload)));
            // Fast path after commit, off the request thread: the request returns its DB connection
            // instead of holding it while the delivery borrows a second one. Failure or a full queue
            // leaves the event for the scheduled retry worker.
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                pendingInCurrentTransaction().add(roomId, kind, event.getId());
            } else {
                String operation = "chat-delivery:" + kind;
                executor.execute(roomId, operation, () -> dispatcher.deliver(event.getId()));
            }
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Cannot serialize chat delivery intent", failure);
        }
    }

    /** REQUIRES_NEW로 들어간 안쪽 트랜잭션은 바깥 트랜잭션의 동기화 목록이 보이지 않으므로 트랜잭션마다 따로 모인다. */
    private PendingDeliveries pendingInCurrentTransaction() {
        for (TransactionSynchronization synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            if (synchronization instanceof PendingDeliveries pending && pending.owner() == this) {
                return pending;
            }
        }
        var pending = new PendingDeliveries(this);
        TransactionSynchronizationManager.registerSynchronization(pending);
        return pending;
    }

    /**
     * 커밋된 이벤트를 방마다 작업 하나로 넘긴다. 본문과 방 목록은 묶어서 한 트랜잭션으로 보내고(묶음이 안 되는 상황이면 이벤트별로),
     * 알림은 수신자마다 따로 저장해야 하므로 기존처럼 이벤트별 트랜잭션으로 보낸다.
     */
    private void submit(Long roomId, List<Long> batchable, List<Long> notifications) {
        executor.execute(roomId, "chat-delivery:BATCH", () -> {
            if (!batchable.isEmpty()) {
                boolean delivered;
                try {
                    delivered = dispatcher.deliverBatch(batchable);
                } catch (RuntimeException failure) {
                    // 묶음은 롤백돼 그대로 남아 있다. 하나가 실패해도 나머지는 보내도록(예: Redis가 죽어도 방 목록은 감)
                    // 이벤트별로 다시 보낸다. 그래도 실패한 이벤트는 재시도 워커가 맡는다.
                    log.warn("Batched chat delivery failed; falling back to per-event delivery. roomId={}", roomId, failure);
                    delivered = false;
                }
                if (!delivered) {
                    for (Long id : batchable) deliverQuietly(id);
                }
            }
            for (Long id : notifications) deliverQuietly(id);
        });
    }

    private void deliverQuietly(Long id) {
        try {
            dispatcher.deliver(id);
        } catch (RuntimeException failure) {
            log.warn("Chat delivery failed; retry worker will resend. eventId={}", id, failure);
        }
    }

    private static final class PendingDeliveries implements TransactionSynchronization {
        private final ChatDeliveryService owner;
        private final Map<Long, List<Long>> batchableByRoom = new LinkedHashMap<>();
        private final Map<Long, List<Long>> notificationsByRoom = new LinkedHashMap<>();

        private PendingDeliveries(ChatDeliveryService owner) {
            this.owner = owner;
        }

        ChatDeliveryService owner() {
            return owner;
        }

        void add(Long roomId, ChatDeliveryEvent.Kind kind, Long eventId) {
            var target = kind == ChatDeliveryEvent.Kind.NOTIFICATION ? notificationsByRoom : batchableByRoom;
            target.computeIfAbsent(roomId, key -> new ArrayList<>()).add(eventId);
            batchableByRoom.computeIfAbsent(roomId, key -> new ArrayList<>());
        }

        @Override
        public void afterCommit() {
            batchableByRoom.forEach((roomId, batchable) -> {
                try {
                    owner.submit(roomId, List.copyOf(batchable),
                            List.copyOf(notificationsByRoom.getOrDefault(roomId, List.of())));
                } catch (RuntimeException failure) {
                    // DB commit은 이미 끝났다. 이벤트는 남아 있으므로 재시도 워커가 보낸다.
                    log.error("Cannot hand chat deliveries to the async executor. roomId={}", roomId, failure);
                }
            });
        }
    }
}
